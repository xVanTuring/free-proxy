package tech.xvanturing.freeproxy.data

import tech.xvanturing.freeproxy.data.model.ProxyNode
import tech.xvanturing.freeproxy.data.model.ProxyType
import java.net.URLDecoder

/** [skipped] 是协议不支持或格式无法识别的行数，不含空行、注释和重复项。 */
data class ParsedProxyList(val nodes: List<ProxyNode>, val skipped: Int)

/**
 * 解析纯文本代理列表，一行一个，支持：
 * `ip:port`、`协议://[用户:密码@]ip:port`、`ip:port:国家`，IPv6 地址需带方括号。
 */
fun parseProxyList(text: String, defaultType: ProxyType): ParsedProxyList {
    val nodes = LinkedHashMap<String, ProxyNode>()
    var skipped = 0
    text.removePrefix("\uFEFF").lineSequence().map { it.trim() }.forEach { line ->
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) return@forEach
        val node = parseLine(line, defaultType)
        if (node == null) skipped++ else nodes.putIfAbsent(node.key, node)
    }
    return ParsedProxyList(nodes.values.toList(), skipped)
}

// 协议、用户信息、主机、端口、端口后以冒号分隔的说明；空白之后的内容忽略
private val LINE = Regex(
    """(?:([A-Za-z][A-Za-z0-9+.-]*)://)?(?:(\S*)@)?(\[[0-9A-Fa-f:.]+]|[^:/@\s\[\]]+):(\d{1,5})(?:[/?#]\S*)?(?::([^:]*)|\s.*)?""",
)
private val DOMAIN = Regex("""[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)+""")

private fun parseLine(line: String, defaultType: ProxyType): ProxyNode? {
    val (scheme, userInfo, rawHost, rawPort, label) = LINE.matchEntire(line)?.destructured ?: return null
    val type = when (scheme.lowercase()) {
        "" -> defaultType
        "socks5", "socks5h" -> ProxyType.SOCKS5
        // 公开列表里的 https 通常指“支持 CONNECT 的 HTTP 代理”，而不是到代理的连接走 TLS
        "http", "https" -> ProxyType.HTTP
        else -> return null
    }
    val host = rawHost.removeSurrounding("[", "]").lowercase()
    if (!isValidHost(host, bracketed = rawHost.startsWith("["))) return null
    val port = rawPort.toInt()
    if (port !in 1..65535) return null
    return ProxyNode(
        type = type,
        host = host,
        port = port,
        username = userInfo.substringBefore(':').percentDecoded(),
        password = userInfo.substringAfter(':', "").percentDecoded(),
        label = label.trim(),
    )
}

private fun isValidHost(host: String, bracketed: Boolean): Boolean = when {
    bracketed -> host.count { it == ':' } >= 2
    host.all { it.isDigit() || it == '.' } -> {
        val parts = host.split('.')
        parts.size == 4 && parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
    }

    else -> DOMAIN.matches(host)
}

/** URLDecoder 会把加号当成空格，这里不是表单数据，要保留加号；格式有误时原样返回。 */
private fun String.percentDecoded(): String =
    if ('%' !in this) this
    else runCatching { URLDecoder.decode(replace("+", "%2B"), "UTF-8") }.getOrDefault(this)
