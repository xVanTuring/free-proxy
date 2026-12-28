package tech.xvanturing.freeproxy.vpn.proxy

import java.io.InputStream
import java.io.OutputStream

/** 经上游代理打通的一条双向字节流：可能独占一个 socket，也可能只是 HTTP/2 连接里的一个流。 */
interface ProxyConnection : AutoCloseable {
    val inputStream: InputStream
    val outputStream: OutputStream

    /** 读超时（毫秒），0 表示一直等待。 */
    var soTimeout: Int

    /**
     * 告诉对端上行已结束，下行仍可继续读。
     *
     * @return false 表示这种连接无法只关闭一个方向，对端并不知情；
     *   调用方应继续读完下行，并在 [HALF_CLOSED_IDLE_MS] 没有数据后自行关闭。
     */
    fun shutdownOutput(): Boolean

    /** 任意线程可调用且不会阻塞；阻塞中的读写会立即以异常返回。 */
    override fun close()

    companion object {
        const val HALF_CLOSED_IDLE_MS = 60_000L
    }
}
