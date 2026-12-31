package tech.xvanturing.freeproxy.vpn.proxy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.data.model.ProxyType
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

/** 用本机上的 CONNECT 代理验证测试器：结果、超时、取消与并发上限。 */
class ProxyTesterTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val server = ServerSocket(0, 100, InetAddress.getByName("127.0.0.1"))

    @After
    fun tearDown() = server.close()

    @Test
    fun `握手成功时给出耗时`() = runBlocking {
        serve { it.reply("HTTP/1.1 200 OK") }
        assertTrue(ProxyTester.test(profile()) is ProxyTestResult.Success)
    }

    @Test
    fun `代理拒绝时给出原因`() = runBlocking {
        serve { it.reply("HTTP/1.1 407 Proxy Authentication Required") }
        val result = ProxyTester.test(profile()) as ProxyTestResult.Failure
        assertTrue(result.reason.contains("407"))
    }

    @Test
    fun `代理不响应时按时超时并断开连接`() = runBlocking {
        val disconnected = CountDownLatch(1)
        serve { it.drain(); disconnected.countDown() }

        val elapsed = measureTimeMillis {
            assertTrue(ProxyTester.test(profile(), 300) is ProxyTestResult.Failure)
        }
        assertTrue("耗时 $elapsed ms", elapsed < 3_000)
        assertTrue("连接没有断开", disconnected.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun `取消后立即断开且不再回调`() = runBlocking {
        val connected = CountDownLatch(3)
        val disconnected = CountDownLatch(3)
        serve { connected.countDown(); it.drain(); disconnected.countDown() }

        val results = AtomicInteger()
        val job = launch(Dispatchers.Default) {
            ProxyTester.testAll(List(3) { profile("$it") }, 20_000) { _, _ -> results.incrementAndGet() }
        }
        assertTrue(connected.await(5, TimeUnit.SECONDS))
        val elapsed = measureTimeMillis { job.cancelAndJoin() }

        assertTrue("耗时 $elapsed ms", elapsed < 3_000)
        assertTrue("连接没有断开", disconnected.await(3, TimeUnit.SECONDS))
        assertEquals(0, results.get())
    }

    @Test
    fun `批量测试逐条回调并限制并发`() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        serve {
            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            Thread.sleep(50)
            active.decrementAndGet()
            it.reply("HTTP/1.1 200 OK")
        }

        val profiles = List(80) { profile("$it") } + profile("bad").copy(port = 0)
        val results = mutableMapOf<String, ProxyTestResult>()
        ProxyTester.testAll(profiles) { profile, result -> results[profile.id] = result }

        assertEquals(profiles.map { it.id }.toSet(), results.keys)
        assertEquals(setOf("bad"), results.filterValues { it is ProxyTestResult.Failure }.keys)
        assertTrue("并发峰值 ${peak.get()}", peak.get() in 2..32)
    }

    private fun profile(id: String = "test") = ProxyProfile(
        id = id, name = id, type = ProxyType.HTTP, host = "127.0.0.1", port = server.localPort,
    )

    private fun serve(handle: (Socket) -> Unit) {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val socket = server.accept()
                    thread(isDaemon = true) { runCatching { socket.use(handle) } }
                }
            }
        }
    }

    private fun Socket.reply(statusLine: String) {
        val reader = getInputStream().bufferedReader()
        while (!reader.readLine().isNullOrEmpty()) Unit
        getOutputStream().write("$statusLine\r\n\r\n".toByteArray())
    }

    /** 只收不回，直到对端断开。 */
    private fun Socket.drain() {
        runCatching { while (getInputStream().read() >= 0) Unit }
    }
}
