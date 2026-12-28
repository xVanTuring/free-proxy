package tech.xvanturing.freeproxy.vpn.share

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** 局域网共享用到的地址判断。 */
object LanAddresses {

    /** 移动数据网卡的常见名字；那一侧连着运营商网络，不算局域网。 */
    private val CELLULAR_PREFIXES = listOf("rmnet", "ccmni", "pdp", "wwan", "seth")

    private val IPV4_LITERAL = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    /**
     * 只放行与本机处在同一子网的客户端（以及本机自己）。
     *
     * 监听的是所有网卡，没有这层检查的话，端口在移动数据网络上也可能被外部访问到。
     */
    fun isDirectlyConnected(client: Socket): Boolean = runCatching {
        val network = NetworkInterface.getByInetAddress(client.localAddress) ?: return false
        if (network.isLoopback) return true
        if (!network.isLan()) return false
        val prefix = network.interfaceAddresses
            .firstOrNull { it.address == client.localAddress }
            ?.networkPrefixLength?.toInt() ?: return false
        sharesPrefix(client.localAddress.address, client.inetAddress.address, prefix)
    }.getOrDefault(false)

    /** 其他设备可以填写的本机地址。 */
    fun shareable(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback && it.isLan() }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .toList()
    }.getOrDefault(emptyList())

    /** IP 字面量转成已解析地址，域名保持未解析，留给上游代理处理。 */
    fun toTarget(host: String, port: Int): InetSocketAddress =
        if (IPV4_LITERAL.matches(host) || host.contains(':')) {
            // 对字面量 getByName 不会触发 DNS 查询；写法无效时当作域名交给上游
            runCatching { InetSocketAddress(InetAddress.getByName(host), port) }
                .getOrElse { InetSocketAddress.createUnresolved(host, port) }
        } else {
            InetSocketAddress.createUnresolved(host, port)
        }

    internal fun sharesPrefix(a: ByteArray, b: ByteArray, prefixLength: Int): Boolean {
        if (a.size != b.size || prefixLength <= 0) return false
        return (0 until prefixLength.coerceAtMost(a.size * 8)).all { bit ->
            val mask = 0x80 shr (bit % 8)
            (a[bit / 8].toInt() xor b[bit / 8].toInt()) and mask == 0
        }
    }

    private fun NetworkInterface.isLan(): Boolean =
        !isPointToPoint && CELLULAR_PREFIXES.none { name.startsWith(it) }
}
