package tech.xvanturing.freeproxy.vpn.proxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class HpackTest {

    @Test
    fun `静态表里的状态码`() {
        assertEquals(200, Hpack.decodeStatus(hex("88")))
        assertEquals(404, Hpack.decodeStatus(hex("8d")))
    }

    @Test
    fun `RFC 7541 附录 C6 的霍夫曼编码应答`() {
        // :status 302，后面跟着 cache-control、date、location，应当按长度跳过
        val block = hex(
            "488264025885aec3771a4b6196d07abe941054d444a8200595040b8166e082a62d1bff" +
                "6e919d29ad171863c78f0b97c8e9ae82ae43d3",
        )
        assertEquals(302, Hpack.decodeStatus(block))
        assertEquals(307, Hpack.decodeStatus(hex("4883640eff")))
    }

    @Test
    fun `明文状态码与动态表大小更新`() {
        assertEquals(407, Hpack.decodeStatus(hex("20") + hex("0803") + "407".toByteArray()))
    }

    @Test
    fun `没有状态码的头块返回 null`() {
        assertNull(Hpack.decodeStatus(hex("0001610162")))
    }

    @Test
    fun `截断和越界引用都报错`() {
        assertThrows(IOException::class.java) { Hpack.decodeStatus(hex("4882")) }
        assertThrows(IOException::class.java) { Hpack.decodeStatus(hex("00")) }
        assertThrows(IOException::class.java) { Hpack.decodeStatus(hex("be")) }
        assertThrows(IOException::class.java) { Hpack.decodeStatus(hex("48ffffffffffff7f")) }
    }

    @Test
    fun `CONNECT 请求头`() {
        val expected = hex("0207") + "CONNECT".toByteArray() +
            hex("0105") + "a:443".toByteArray() +
            hex("1f2207") + "Basic x".toByteArray()
        assertArrayEquals(expected, Hpack.encodeConnect("a:443", "Basic x"))
    }

    @Test
    fun `超过 126 字节的值用多字节长度`() {
        val block = Hpack.encodeConnect("h".repeat(300), null)
        // 9 字节 :method，随后 01 7f (300-127=173 → ad 01)
        assertArrayEquals(hex("017fad01"), block.copyOfRange(9, 13))
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
