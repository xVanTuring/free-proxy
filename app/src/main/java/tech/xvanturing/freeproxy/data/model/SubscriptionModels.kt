package tech.xvanturing.freeproxy.data.model

import kotlinx.serialization.Serializable

/** 一个节点列表订阅。节点数量可能上万，单独存成文件，不放在这里。 */
@Serializable
data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    /** 列表里没有写明协议的行按此处理。 */
    val defaultType: ProxyType = ProxyType.SOCKS5,
    /** 上次成功更新的时间（毫秒时间戳），0 表示从未成功。 */
    val updatedAt: Long = 0,
    val nodeCount: Int = 0,
    /** 上次更新时因协议不支持或格式无法识别而跳过的行数。 */
    val skippedCount: Int = 0,
)

/** 订阅里的一个节点。 */
@Serializable
data class ProxyNode(
    val type: ProxyType,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = "",
    /** 列表附带的说明，通常是国家或地区。 */
    val label: String = "",
) {
    /** 由连接参数决定，更新订阅后同一个节点保持不变。 */
    val key: String get() = "$type|$host|$port|$username|$password"

    /**
     * 转成可以测试和使用的配置。
     *
     * 公开代理大多不支持 UDP 转发，而转发失败时 DNS 不会自动改走 TCP，因此默认关闭。
     */
    fun toProfile() = ProxyProfile(
        id = key,
        name = label,
        type = type,
        host = host,
        port = port,
        username = username,
        password = password,
        udpOverSocks = false,
    )
}
