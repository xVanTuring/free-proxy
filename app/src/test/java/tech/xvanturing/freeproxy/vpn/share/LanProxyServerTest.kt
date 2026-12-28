package tech.xvanturing.freeproxy.vpn.share

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.freeproxy.vpn.proxy.ProxyConnection
import tech.xvanturing.freeproxy.vpn.proxy.SocketConnection
import tech.xvanturing.freeproxy.vpn.proxy.readExactly
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class LanProxyServerTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val loopback = InetAddress.getByName("127.0.0.1")

    /** 充当目标网站：记下收到的全部内容，等对方结束后回一句话。 */
    private val origin = ServerSocket(0, 5, loopback)
    private val received = CopyOnWriteArrayList<String>()
    private val targets = CopyOnWriteArrayList<InetSocketAddress>()
    private var server: LanProxyServer? = null

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { origin.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            received += String(it.getInputStream().readBytes())
                            it.getOutputStream().write("bye".toByteArray())
                        }
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        server?.close()
        origin.close()
    }

    private fun start(
        username: String = "",
        allowed: Boolean = true,
        connect: (InetSocketAddress) -> ProxyConnection = {
            targets += it
            SocketConnection(Socket(loopback, origin.localPort))
        },
    ): Socket {
        val started = LanProxyServer(
            config = LanShareConfig(port = 0, username = username, password = "pass"),
            connect = connect,
            events = object : LanProxyServer.Events {
                override fun onUpload(bytes: Int) = Unit
                override fun onDownload(bytes: Int) = Unit
                override fun onConnect(target: InetSocketAddress, error: String?) = Unit
            },
            isAllowed = { allowed },
        )
        started.start()
        server = started
        return Socket(loopback, started.port).apply { soTimeout = 5_000 }
    }

    private fun Socket.exchange(request: String): String {
        getOutputStream().write(request.toByteArray())
        shutdownOutput()
        return String(getInputStream().readBytes())
    }

    @Test
    fun `HTTP CONNECT 不丢紧跟在请求后面的数据`() {
        val reply = start().exchange("CONNECT example.com:443 HTTP/1.1\r\nHost: x\r\n\r\nhello")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\nbye", reply)
        assertEquals("hello", received.single())
        // 域名不能在本机解析
        assertTrue(targets.single().isUnresolved)
        assertEquals("example.com", targets.single().hostString)
    }

    @Test
    fun `明文 HTTP 改写请求行并去掉代理专用头`() {
        val reply = start(username = "user").exchange(
            "GET http://example.com:8080/a?b=1 HTTP/1.1\r\nHost: example.com:8080\r\n" +
                "Proxy-Authorization: Basic dXNlcjpwYXNz\r\nProxy-Connection: keep-alive\r\n\r\n",
        )
        assertEquals("bye", reply)
        assertEquals(
            "GET /a?b=1 HTTP/1.1\r\nHost: example.com:8080\r\nConnection: close\r\n\r\n",
            received.single(),
        )
        assertEquals(8080, targets.single().port)
    }

    @Test
    fun `HTTP 缺少或填错密码时返回 407`() {
        val reply = start(username = "user").exchange("CONNECT a:1 HTTP/1.1\r\n\r\n")
        assertTrue(reply.startsWith("HTTP/1.1 407"))
        val wrong = Socket(loopback, server!!.port)
            .exchange("CONNECT a:1 HTTP/1.1\r\nProxy-Authorization: Basic dXNlcjp4\r\n\r\n")
        assertTrue(wrong.startsWith("HTTP/1.1 407"))
        assertTrue(targets.isEmpty())
    }

    @Test
    fun `SOCKS5 域名与密码认证`() {
        val socket = start(username = "user")
        val output = socket.getOutputStream()
        val input = socket.getInputStream()
        output.write(byteArrayOf(5, 2, 0, 2))
        assertArrayEquals(byteArrayOf(5, 2), input.readExactly(2))
        output.write(byteArrayOf(1, 4) + "user".toByteArray() + byteArrayOf(4) + "pass".toByteArray())
        assertArrayEquals(byteArrayOf(1, 0), input.readExactly(2))
        output.write(
            byteArrayOf(5, 1, 0, 3, 11) + "example.com".toByteArray() + byteArrayOf(1, 0xBB.toByte()),
        )
        assertEquals(0, input.readExactly(10)[1].toInt())
        assertEquals("bye", socket.exchange("hi"))
        assertEquals("hi", received.single())
        assertEquals(443, targets.single().port)
    }

    @Test
    fun `SOCKS5 不提供密码时被拒绝`() {
        val socket = start(username = "user")
        socket.getOutputStream().write(byteArrayOf(5, 1, 0))
        assertArrayEquals(byteArrayOf(5, -1), socket.getInputStream().readExactly(2))
        assertEquals(-1, socket.getInputStream().read())
    }

    @Test
    fun `上游失败时返回 502`() {
        val reply = start(connect = { throw IOException("x") }).exchange("CONNECT a:1 HTTP/1.1\r\n\r\n")
        assertTrue(reply.startsWith("HTTP/1.1 502"))
    }

    @Test
    fun `不在同一子网的客户端直接断开`() {
        val socket = start(allowed = false)
        assertTrue(runCatching { socket.getInputStream().read() }.getOrDefault(-1) == -1)
        assertTrue(targets.isEmpty())
    }

    @Test
    fun `关闭后端口释放且现有连接断开`() {
        val socket = start()
        socket.getOutputStream().write("CONNECT a:1 HTTP/1.1\r\n\r\n".toByteArray())
        socket.getInputStream().readExactly(39)
        val port = server!!.port
        server!!.close()
        assertTrue(runCatching { socket.getInputStream().read() }.getOrDefault(-1) == -1)
        ServerSocket(port).close()
    }

    @Test
    fun `子网判断`() {
        fun same(a: String, b: String, prefix: Int) = LanAddresses.sharesPrefix(
            InetAddress.getByName(a).address, InetAddress.getByName(b).address, prefix,
        )
        assertTrue(same("192.168.1.5", "192.168.1.200", 24))
        assertFalse(same("192.168.1.5", "192.168.2.5", 24))
        assertTrue(same("10.0.0.1", "10.0.3.255", 22))
        assertFalse(same("10.0.0.1", "10.0.4.0", 22))
        assertFalse(same("10.0.0.1", "fe80::1", 8))
        assertFalse(same("10.0.0.1", "10.0.0.1", 0))
    }

    @Test
    fun `IP 字面量已解析，域名不解析`() {
        assertFalse(LanAddresses.toTarget("1.2.3.4", 80).isUnresolved)
        assertFalse(LanAddresses.toTarget("::1", 80).isUnresolved)
        assertTrue(LanAddresses.toTarget("example.com", 80).isUnresolved)
        assertTrue(LanAddresses.toTarget("999.1.1.1", 80).isUnresolved)
    }
}
