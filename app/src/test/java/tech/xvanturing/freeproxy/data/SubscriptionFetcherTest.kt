package tech.xvanturing.freeproxy.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.xvanturing.freeproxy.data.model.ProxyType
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class SubscriptionFetcherTest {

    @Test
    fun `返回完整内容且请求不带机型信息`() {
        val headers = mutableListOf<String>()
        assertEquals("1.2.3.4:80\n", fetch("200 OK", "1.2.3.4:80\n", headers = headers))
        assertTrue("User-Agent: FreeProxy" in headers)
    }

    @Test
    fun `错误状态码与超出大小分别报告`() {
        assertEquals(SubscriptionError.BAD_STATUS, errorOf { fetch("404 Not Found", "") })
        assertEquals(SubscriptionError.TOO_LARGE, errorOf { fetch("200 OK", "x".repeat(101), 100) })
        assertEquals(100, fetch("200 OK", "x".repeat(100), 100).length)
    }

    @Test
    fun `无法连接时报告网络错误`() {
        val port = ServerSocket(0).use { it.localPort }
        assertEquals(
            SubscriptionError.NETWORK,
            errorOf { fetchSubscription("http://127.0.0.1:$port/") },
        )
    }

    @Test
    fun `只接受 https 地址`() {
        assertEquals("https://a.com/x.txt", normalizeSubscriptionUrl("  https://a.com/x.txt "))
        listOf("http://a.com/x.txt", "a.com/x.txt", "https://", "https://a b", "").forEach {
            assertNull(it, normalizeSubscriptionUrl(it))
        }
    }

    @Test
    fun `由地址推断名称与默认协议`() {
        val raw = "https://raw.githubusercontent.com/owner/repo/main/http.txt"
        assertEquals("owner/repo · http.txt", defaultSubscriptionName(raw))
        assertEquals("a.com", defaultSubscriptionName("https://a.com/list"))
        assertEquals(ProxyType.HTTP, guessDefaultType(raw))
        assertEquals(ProxyType.SOCKS5, guessDefaultType("https://a.com/socks5.txt"))
        assertEquals(ProxyType.SOCKS5, guessDefaultType("https://http.example.com/all.txt"))
    }

    private fun errorOf(block: () -> Unit): SubscriptionError =
        assertThrows(SubscriptionException::class.java) { block() }.error

    private fun fetch(
        status: String,
        body: String,
        maxBytes: Int = 1_000,
        headers: MutableList<String> = mutableListOf(),
    ): String = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                while (true) headers += reader.readLine().orEmpty().ifEmpty { break }
                socket.getOutputStream().write(
                    ("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\n" +
                        "Connection: close\r\n\r\n$body").toByteArray(),
                )
            }
        }
        fetchSubscription("http://127.0.0.1:${server.localPort}/list.txt", maxBytes)
            .also { worker.join(1_000) }
    }
}
