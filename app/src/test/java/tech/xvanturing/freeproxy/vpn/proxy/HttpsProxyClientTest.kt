package tech.xvanturing.freeproxy.vpn.proxy

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.data.model.ProxyType
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/** 用本机上的一个 TLS CONNECT 代理验证 HTTPS 上游：加密链路、证书校验、关闭行为。 */
class HttpsProxyClientTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    private val server = TestTls.context.serverSocketFactory
        .createServerSocket(0, 5, loopback) as SSLServerSocket
    private val requestLines = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() = server.close()

    @Test
    fun `CONNECT 与后续数据都经 TLS 往返`() {
        serve("HTTP/1.1 200 Connection established")

        client().connectTcp(TARGET, 443).use { connection ->
            connection.outputStream.apply {
                write("ping".toByteArray())
                flush()
            }
            assertEquals("ping", String(connection.inputStream.readExactly(4)))
        }
        assertEquals("CONNECT 93.184.216.34:443 HTTP/1.1", requestLines.first())
    }

    @Test
    fun `域名目标原样交给代理并带上凭据`() {
        serve("HTTP/1.1 200 OK")
        client(username = "user")
            .connectTcp(InetSocketAddress.createUnresolved("example.com", 80)).close()
        assertEquals("CONNECT example.com:80 HTTP/1.1", requestLines.first())
        assertTrue("Proxy-Authorization: Basic dXNlcjpwYXNz" in requestLines)
    }

    @Test
    fun `允许不受信任的证书时可以连接`() {
        serve("HTTP/1.1 200 OK")
        val insecure = ProxyClient(
            ProxyProfile(
                id = "test", name = "test", type = ProxyType.HTTPS,
                host = "proxy.example", port = server.localPort, allowInsecureTls = true,
            ),
            InetSocketAddress(loopback, server.localPort),
            NoProtector,
        )
        insecure.connectTcp(TARGET, 443).close()
    }

    @Test
    fun `上行结束后仍能收完响应`() {
        serve("HTTP/1.1 200 OK")
        client().connectTcp(TARGET, 443).use { connection ->
            connection.outputStream.write("ping".toByteArray())
            assertFalse("TLS 连接无法半关闭", connection.shutdownOutput())
            assertEquals("ping", String(connection.inputStream.readExactly(4)))
        }
    }

    @Test
    fun `代理拒绝时报出状态码`() {
        serve("HTTP/1.1 407 Proxy Authentication Required")
        val error = assertThrows(IOException::class.java) { client().connectTcp(TARGET, 443) }
        assertTrue(error.message!!.contains("407"))
    }

    @Test
    fun `证书与服务器地址不符时拒绝连接`() {
        serve("HTTP/1.1 200 OK")
        // 证书只签给 localhost
        val error = assertThrows(IOException::class.java) {
            client(host = "proxy.example").connectTcp(TARGET, 443)
        }
        assertTrue(error.message!!.contains("证书"))
        assertTrue("CONNECT 不应发出", requestLines.isEmpty())
    }

    @Test
    fun `不受信任的证书被拒绝`() {
        serve("HTTP/1.1 200 OK")
        val systemTrust = SSLSocketFactory.getDefault() as SSLSocketFactory
        val error = assertThrows(IOException::class.java) {
            client(factory = systemTrust).connectTcp(TARGET, 443)
        }
        assertTrue(error.message!!.contains("证书"))
        assertTrue("CONNECT 不应发出", requestLines.isEmpty())
    }

    @Test
    fun `对端不收数据时 close 仍能立即返回`() {
        serve("HTTP/1.1 200 OK", echo = false)
        val connection = client().connectTcp(TARGET, 443)
        // 对端从不读取，写满缓冲区后写线程会一直阻塞
        val writer = thread(isDaemon = true) {
            runCatching { while (true) connection.outputStream.write(ByteArray(64 * 1024)) }
        }
        writer.join(1_000)
        assertTrue("写线程应处于阻塞状态", writer.isAlive)

        val closer = thread(isDaemon = true) { connection.close() }
        closer.join(TimeUnit.SECONDS.toMillis(3))
        assertTrue("close 被阻塞", !closer.isAlive)
        writer.join(TimeUnit.SECONDS.toMillis(3))
        assertTrue("写线程没有被唤醒", !writer.isAlive)
    }

    private fun client(
        host: String = "localhost",
        factory: SSLSocketFactory = TestTls.context.socketFactory,
        username: String = "",
    ) = ProxyClient(
        profile = ProxyProfile(
            id = "test",
            name = "test",
            type = ProxyType.HTTPS,
            host = host,
            port = server.localPort,
            username = username,
            password = "pass",
        ),
        proxyAddress = InetSocketAddress(loopback, server.localPort),
        protector = NoProtector,
        tls = TlsConfig(factory),
    )

    /** 应答一次 CONNECT；[echo] 为 false 时之后不再读取任何数据。 */
    private fun serve(status: String, echo: Boolean = true) {
        thread(isDaemon = true) {
            runCatching {
                val socket = server.accept()
                val input = socket.getInputStream()
                val header = StringBuilder()
                while (!header.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b < 0) return@runCatching
                    header.append(b.toChar())
                }
                requestLines += header.lines()
                val output = socket.getOutputStream()
                output.write("$status\r\n\r\n".toByteArray())
                output.flush()
                if (echo) input.copyTo(output) else Thread.sleep(30_000)
            }
        }
    }

    private companion object {
        val TARGET: InetAddress = InetAddress.getByName("93.184.216.34")
    }
}
