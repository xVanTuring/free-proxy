package tech.xvanturing.freeproxy.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class UpdateCheckerTest {

    @Test
    fun `按数字而不是按字符串比较版本号`() {
        assertTrue(isNewerVersion("1.0.10", "1.0.9"))
        assertTrue(isNewerVersion("1.1", "1.0.3"))
        assertTrue(isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(isNewerVersion("1.0.3", "1.0.3"))
        assertFalse(isNewerVersion("1.0", "1.0.0"))
        assertFalse(isNewerVersion("1.0.2", "1.0.3"))
    }

    @Test
    fun `无法识别的版本号不提示更新`() {
        assertFalse(isNewerVersion("nightly", "1.0.3"))
        assertFalse(isNewerVersion("2.0.0-beta1", "1.0.3"))
        assertFalse(isNewerVersion("2.0.0", ""))
    }

    @Test
    fun `发现新版本时返回不带前缀的版本号`() {
        assertEquals("1.0.4", check("200 OK", """{"tag_name":"v1.0.4","draft":false}"""))
    }

    @Test
    fun `已是最新版本时返回空`() {
        assertNull(check("200 OK", """{"tag_name":"v1.0.3"}"""))
    }

    @Test
    fun `错误状态码与无效内容都按失败处理`() {
        assertThrows(IOException::class.java) { check("403 Forbidden", """{"message":"rate limit"}""") }
        assertThrows(IOException::class.java) { check("200 OK", """{"message":"no tag"}""") }
        assertThrows(IOException::class.java) { check("200 OK", "<html>login</html>") }
    }

    private fun check(status: String, body: String): String? =
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().write(
                        ("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n$body").toByteArray(),
                    )
                }
            }
            runBlocking {
                UpdateChecker("1.0.3", "http://127.0.0.1:${server.localPort}/").findNewerVersion()
            }
        }
}
