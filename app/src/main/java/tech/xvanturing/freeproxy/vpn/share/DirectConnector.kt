package tech.xvanturing.freeproxy.vpn.share

import tech.xvanturing.freeproxy.vpn.proxy.ProxyConnection
import tech.xvanturing.freeproxy.vpn.proxy.SocketConnection
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 直接走系统默认网络发起 TCP 连接（不调用 VpnService.protect）。
 *
 * 独立局域网共享服务使用它：当手机上运行着其他 VPN 应用时，
 * 普通应用发出的未保护 Socket 会由系统自动路由进该 VPN 隧道，从而转发其流量。
 */
internal class DirectConnector(
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val allowLoopback: Boolean = false,
    private val resolveAll: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {

    @Throws(IOException::class)
    fun connect(target: InetSocketAddress): ProxyConnection {
        val candidates = if (target.isUnresolved) {
            resolveAll(target.hostString)
        } else {
            arrayOf(target.address)
        }
        val reachable = candidates.filter { addr ->
            allowLoopback || (!addr.isLoopbackAddress && !addr.isAnyLocalAddress)
        }
        if (reachable.isEmpty()) {
            throw IOException("不允许连接回环或未指定地址：${target.hostString}")
        }

        // 多地址回退：例如 DNS 返回了不可达的 IPv6 地址时，顺延尝试后续的 IPv4 地址
        var lastError: IOException? = null
        val perAttemptTimeout = (connectTimeoutMs / reachable.size.coerceAtMost(3)).coerceAtLeast(MIN_ATTEMPT_TIMEOUT_MS)
        for (address in reachable) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(address, target.port), perAttemptTimeout)
                return SocketConnection(socket)
            } catch (e: IOException) {
                runCatching { socket.close() }
                lastError = e
            }
        }
        throw lastError ?: IOException("无法连接到 ${target.hostString}:${target.port}")
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val MIN_ATTEMPT_TIMEOUT_MS = 3_000
    }
}
