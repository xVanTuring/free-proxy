package tech.xvanturing.freeproxy.vpn.share

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.freeproxy.vpn.proxy.readExactly
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class DirectConnectorTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val origin = ServerSocket(0, 5, loopback)
    private var proxyServer: LanProxyServer? = null

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { origin.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            val data = it.getInputStream().readBytes()
                            it.getOutputStream().write("echo:".toByteArray() + data)
                        }
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        proxyServer?.close()
        origin.close()
    }

    @Test
    fun `默认拒绝连接本机回环和未指定地址`() {
        val connector = DirectConnector(
            resolveAll = { arrayOf(InetAddress.getByName("127.0.0.1")) },
        )
        listOf(
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), origin.localPort),
            InetSocketAddress(InetAddress.getByName("::1"), origin.localPort),
            InetSocketAddress(InetAddress.getByName("0.0.0.0"), origin.localPort),
            InetSocketAddress.createUnresolved("localhost", origin.localPort),
        ).forEach { target ->
            try {
                connector.connect(target).close()
                fail("应拒绝目标：$target")
            } catch (_: IOException) {
                // 预期抛出
            }
        }
    }

    @Test
    fun `首个解析地址失败时回退到后续地址`() {
        // 先放一个必然被拒绝或连不上的回环地址 + 可达的 origin 地址（允许回环仅用于本测试）
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        // 用自定义解析器模拟多记录：先返回 ::1（origin 只监听 127.0.0.1，所以 IPv6 连接会立即失败），再返回 127.0.0.1
        val connector = DirectConnector(
            allowLoopback = true,
            resolveAll = {
                arrayOf(
                    InetAddress.getByName("::1"),
                    InetAddress.getByName("127.0.0.1"),
                )
            },
        )
        connector.connect(InetSocketAddress.createUnresolved("dual.test", origin.localPort)).use { conn ->
            conn.outputStream.write("ok".toByteArray())
            conn.outputStream.flush()
            conn.shutdownOutput()
            assertEquals("echo:ok", String(conn.inputStream.readBytes()))
        }

        // 所有地址都不可达时抛出 IOException
        try {
            connector.connect(InetSocketAddress(loopback, closedPort)).close()
            fail("不可达端口应抛异常")
        } catch (_: IOException) {
            // 预期
        }
    }

    @Test
    fun `搭配 LanProxyServer 完成 HTTP CONNECT 与 SOCKS5 直连转发`() {
        val connector = DirectConnector(
            allowLoopback = true,
            resolveAll = { arrayOf(loopback) },
        )
        val server = LanProxyServer(
            config = LanShareConfig(port = 0),
            connect = connector::connect,
            events = object : LanProxyServer.Events {
                override fun onUpload(bytes: Int) = Unit
                override fun onDownload(bytes: Int) = Unit
                override fun onConnect(target: InetSocketAddress, error: String?) = Unit
            },
            isAllowed = { true },
        )
        server.start()
        proxyServer = server

        // HTTP CONNECT 经由未解析域名转发
        Socket(loopback, server.port).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write(
                "CONNECT example.test:${origin.localPort} HTTP/1.1\r\nHost: example.test\r\n\r\nhello".toByteArray(),
            )
            client.shutdownOutput()
            val reply = String(client.getInputStream().readBytes())
            assertEquals("HTTP/1.1 200 Connection established\r\n\r\necho:hello", reply)
        }

        // SOCKS5 经由未解析域名转发
        Socket(loopback, server.port).use { client ->
            client.soTimeout = 5_000
            val out = client.getOutputStream()
            val inp = client.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0), inp.readExactly(2))
            val host = "example.test".toByteArray()
            val port = origin.localPort
            out.write(
                byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host +
                    byteArrayOf((port ushr 8).toByte(), (port and 0xFF).toByte()),
            )
            assertEquals(0, inp.readExactly(10)[1].toInt())
            out.write("world".toByteArray())
            client.shutdownOutput()
            assertEquals("echo:world", String(inp.readBytes()))
        }

        // 默认策略下回环目标会被 DirectConnector 拒绝并返回 502
        val strictServer = LanProxyServer(
            config = LanShareConfig(port = 0),
            connect = DirectConnector()::connect,
            events = object : LanProxyServer.Events {
                override fun onUpload(bytes: Int) = Unit
                override fun onDownload(bytes: Int) = Unit
                override fun onConnect(target: InetSocketAddress, error: String?) = Unit
            },
            isAllowed = { true },
        )
        strictServer.start()
        try {
            Socket(loopback, strictServer.port).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write(
                    "CONNECT 127.0.0.1:${origin.localPort} HTTP/1.1\r\n\r\n".toByteArray(),
                )
                client.shutdownOutput()
                val reply = String(client.getInputStream().readBytes())
                assertTrue(reply.startsWith("HTTP/1.1 502"))
            }
        } finally {
            strictServer.close()
        }
    }
}
