package tech.xvanturing.freeproxy.vpn.proxy

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 复用到同一代理的 HTTP/2 连接。
 *
 * 正常情况下只有一条；并发流达到代理的上限时再开新的，失效的随用随清。
 */
internal class Http2Pool(private val open: () -> Http2Connection) : AutoCloseable {

    private val connections = CopyOnWriteArrayList<Http2Connection>()
    private val openLock = Any()
    private val failures = AtomicInteger()

    @Volatile
    private var lastFailure: IOException? = null

    @Volatile
    private var closed = false

    @Throws(IOException::class)
    fun connect(authority: String, proxyAuthorization: String?, timeoutMs: Long): ProxyConnection {
        reuse()?.let { existing ->
            try {
                return existing.connect(authority, proxyAuthorization, timeoutMs)
            } catch (_: Http2ConnectionException) {
                // 旧连接已经失效（切换网络、代理重启等），换一条再试一次
            }
        }
        return reuseOrOpen().connect(authority, proxyAuthorization, timeoutMs)
    }

    private fun reuse(): Http2Connection? {
        connections.removeAll { !it.isUsable }
        return connections.firstOrNull { it.tryReserve() }
    }

    private fun reuseOrOpen(): Http2Connection {
        val seenFailures = failures.get()
        synchronized(openLock) {
            reuse()?.let { return it }
            // 排队期间别人刚试过并失败了：直接沿用结果，否则大量会话会逐个等到超时
            if (failures.get() != seenFailures) {
                throw IOException(lastFailure?.message ?: "无法连接代理", lastFailure)
            }
            if (closed) throw IOException("隧道已关闭")
            val connection = try {
                open()
            } catch (e: IOException) {
                lastFailure = e
                failures.incrementAndGet()
                throw e
            }
            val reserved = connection.tryReserve()
            connections += connection
            // close() 不等 openLock，可能刚好在建连期间执行过
            if (closed) connection.close()
            if (!reserved) throw IOException("代理不接受新的 HTTP/2 流")
            return connection
        }
    }

    override fun close() {
        closed = true
        connections.forEach { it.close() }
    }
}
