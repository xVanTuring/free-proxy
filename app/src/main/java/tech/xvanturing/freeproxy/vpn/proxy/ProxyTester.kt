package tech.xvanturing.freeproxy.vpn.proxy

import tech.xvanturing.freeproxy.data.model.ProxyProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

sealed interface ProxyTestResult {
    data class Success(val elapsedMillis: Long) : ProxyTestResult
    data class Failure(val reason: String) : ProxyTestResult
}

/**
 * 拿真实握手验证一条配置是否可用。
 *
 * 走的是和隧道完全相同的代码路径（解析地址 → 握手 → CONNECT），
 * 因此地址写错、认证失败、代理拒绝目标这些问题都能在连接之前暴露出来。
 */
object ProxyTester {

    private const val TIMEOUT_MS = 12_000L

    /** 批量测试用更短的超时：响应这么慢的代理即使能连上也没有使用价值。 */
    private const val BATCH_TIMEOUT_MS = 5_000L
    private const val BATCH_CONCURRENCY = 32

    /** 一个稳定可达、只用来验证隧道能否打通的目标，不会真正传输数据。 */
    private const val PROBE_HOST = "1.1.1.1"
    private const val PROBE_PORT = 443

    /**
     * 握手全程是阻塞调用，单独划出一组线程，不与应用其余部分争用。
     * 线程数多于并发数：超时后域名解析无法中断，仍会占用线程一段时间。
     */
    private val executor = Dispatchers.IO.limitedParallelism(BATCH_CONCURRENCY * 2).asExecutor()

    suspend fun test(
        profile: ProxyProfile,
        timeoutMillis: Long = TIMEOUT_MS,
    ): ProxyTestResult {
        if (profile.host.isBlank()) return ProxyTestResult.Failure("请先填写服务器地址")
        if (profile.port !in 1..65535) return ProxyTestResult.Failure("端口不合法")

        return try {
            withTimeout(timeoutMillis) { ProxyTestResult.Success(measureHandshake(profile)) }
        } catch (_: TimeoutCancellationException) {
            ProxyTestResult.Failure("连接超时，请检查地址与网络")
        } catch (e: CancellationException) {
            throw e
        } catch (_: UnknownHostException) {
            ProxyTestResult.Failure("无法解析服务器地址：${profile.host}")
        } catch (e: Exception) {
            ProxyTestResult.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    /** 并发测试多条配置，每完成一条就在调用方的上下文里回调一次；取消后不再回调。 */
    suspend fun testAll(
        profiles: List<ProxyProfile>,
        timeoutMillis: Long = BATCH_TIMEOUT_MS,
        onResult: (ProxyProfile, ProxyTestResult) -> Unit,
    ) = coroutineScope {
        val permits = Semaphore(BATCH_CONCURRENCY)
        profiles.forEach { profile ->
            launch {
                val result = permits.withPermit { test(profile, timeoutMillis) }
                ensureActive()
                onResult(profile, result)
            }
        }
    }

    /**
     * 返回握手耗时（毫秒）。
     *
     * 阻塞的 socket 不响应协程取消，因此取消时直接关掉 socket，并且不等工作线程退出就返回。
     */
    private suspend fun measureHandshake(profile: ProxyProfile): Long =
        suspendCancellableCoroutine { continuation ->
            val sockets = AbortableSockets()
            continuation.invokeOnCancellation { sockets.abort() }
            executor.execute {
                continuation.resumeWith(
                    runCatching {
                        val startedAt = System.nanoTime()
                        val address = InetSocketAddress(
                            InetAddress.getByName(profile.host),
                            profile.port,
                        )
                        ProxyClient(profile, address, sockets).use { client ->
                            client.connectTcp(InetAddress.getByName(PROBE_HOST), PROBE_PORT).close()
                        }
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                    },
                )
            }
        }

    /**
     * 记下测试期间创建的 socket，以便中途关闭。
     *
     * 测试期间隧道通常没有启动，即使启动了本应用也已被排除在隧道之外，
     * 因此这里不需要真正的 protect。
     */
    private class AbortableSockets : SocketProtector {
        private val opened = mutableListOf<Socket>()
        private var aborted = false

        @Synchronized
        override fun protect(socket: Socket): Boolean {
            if (!aborted) opened += socket
            return !aborted
        }

        override fun protect(socket: DatagramSocket): Boolean = true

        @Synchronized
        fun abort() {
            aborted = true
            opened.forEach { runCatching { it.close() } }
        }
    }
}
