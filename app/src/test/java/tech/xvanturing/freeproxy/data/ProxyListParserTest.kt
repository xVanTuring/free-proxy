package tech.xvanturing.freeproxy.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import tech.xvanturing.freeproxy.data.model.ProxyNode
import tech.xvanturing.freeproxy.data.model.ProxyType

class ProxyListParserTest {

    private fun parse(vararg lines: String, type: ProxyType = ProxyType.SOCKS5) =
        parseProxyList(lines.joinToString("\n"), type)

    @Test
    fun `没有写明协议时使用默认协议`() {
        assertEquals(
            listOf(ProxyNode(ProxyType.HTTP, "1.2.3.4", 8080)),
            parse("1.2.3.4:8080", type = ProxyType.HTTP).nodes,
        )
    }

    @Test
    fun `按协议前缀识别且 https 按 HTTP 代理处理`() {
        val nodes = parse(
            "socks5://1.1.1.1:1", "SOCKS5H://1.1.1.1:2", "http://1.1.1.1:3/", "https://1.1.1.1:4",
        ).nodes
        assertEquals(
            listOf(ProxyType.SOCKS5, ProxyType.SOCKS5, ProxyType.HTTP, ProxyType.HTTP),
            nodes.map { it.type },
        )
        assertEquals(listOf(1, 2, 3, 4), nodes.map { it.port })
    }

    @Test
    fun `解析用户名密码并还原转义`() {
        assertEquals(
            listOf(
                ProxyNode(ProxyType.SOCKS5, "proxy.example.com", 1080, "user", "p@ss+1"),
                ProxyNode(ProxyType.SOCKS5, "1.2.3.4", 1080, "only-user"),
            ),
            parse("socks5://user:p%40ss+1@Proxy.Example.com:1080", "only-user@1.2.3.4:1080").nodes,
        )
    }

    @Test
    fun `端口后的说明作为标签`() {
        assertEquals(
            listOf("United States", "", ""),
            parse("1.2.3.4:80:United States", "1.2.3.5:80 US-N -", "socks5://1.2.3.6:80#HK").nodes
                .map { it.label },
        )
    }

    @Test
    fun `IPv6 地址去掉方括号`() {
        assertEquals("2001:db8::1", parse("socks5://[2001:DB8::1]:1080").nodes.single().host)
    }

    @Test
    fun `跳过不支持的协议与无法识别的行`() {
        val parsed = parse(
            "\uFEFF# 注释", "", "// 注释", "1.2.3.4:80",
            "socks4://1.2.3.4:80", "vmess://abcdef", "<html>", "Updated: 2026-12-31 08:30",
            "1.2.3.4", "1.2.3.256:80", "1.2.3:80", "1.2.3.4:0", "1.2.3.4:70000", "localhost:80",
            "1.2.3.4:80:user:pass",
        )
        assertEquals(1, parsed.nodes.size)
        assertEquals(11, parsed.skipped)
    }

    @Test
    fun `重复节点只保留第一条且不计入跳过`() {
        val parsed = parse("1.2.3.4:80:US", "1.2.3.4:80:JP", "socks5://1.2.3.4:80", "http://1.2.3.4:80")
        assertEquals(listOf("US", ""), parsed.nodes.map { it.label })
        assertEquals(0, parsed.skipped)
    }

    @Test
    fun `节点转成配置时关闭 UDP 转发`() {
        assertFalse(ProxyNode(ProxyType.SOCKS5, "1.2.3.4", 80).toProfile().udpOverSocks)
    }
}
