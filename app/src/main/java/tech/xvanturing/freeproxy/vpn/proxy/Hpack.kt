package tech.xvanturing.freeproxy.vpn.proxy

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 只够 CONNECT 使用的 HPACK（RFC 7541）。
 *
 * 编码一律用不进动态表的字面量；解码只关心 :status，其余字段按长度跳过。
 * 我们在 SETTINGS 里把动态表大小设为 0，因此应答里不会出现动态表引用。
 */
internal object Hpack {

    private const val INDEX_AUTHORITY = 1
    private const val INDEX_METHOD = 2
    private const val INDEX_PROXY_AUTHORIZATION = 49
    private const val STATIC_TABLE_SIZE = 61

    /** 静态表下标 8～14 都是 :status，对应这些取值。 */
    private val STATIC_STATUS = 8..14
    private val STATIC_STATUS_VALUES = intArrayOf(200, 204, 206, 304, 400, 404, 500)

    fun encodeConnect(authority: String, proxyAuthorization: String?): ByteArray =
        ByteArrayOutputStream().apply {
            writeLiteral(0x00, INDEX_METHOD, "CONNECT")
            writeLiteral(0x00, INDEX_AUTHORITY, authority)
            // 0x10：never indexed，要求中间节点也不要把凭据放进压缩表
            proxyAuthorization?.let { writeLiteral(0x10, INDEX_PROXY_AUTHORIZATION, it) }
        }.toByteArray()

    /** 从一个完整的头块里取出 :status；没有（例如 trailers）时返回 null。 */
    @Throws(IOException::class)
    fun decodeStatus(block: ByteArray): Int? = try {
        Decoder(block).status()
    } catch (e: IndexOutOfBoundsException) {
        throw IOException("HTTP/2 响应头不完整", e)
    }

    private fun ByteArrayOutputStream.writeLiteral(pattern: Int, nameIndex: Int, value: String) {
        writeInteger(pattern, 4, nameIndex)
        val bytes = value.toByteArray(Charsets.ISO_8859_1)
        writeInteger(0x00, 7, bytes.size)
        write(bytes)
    }

    private fun ByteArrayOutputStream.writeInteger(pattern: Int, prefixBits: Int, value: Int) {
        val limit = (1 shl prefixBits) - 1
        if (value < limit) {
            write(pattern or value)
            return
        }
        write(pattern or limit)
        var rest = value - limit
        while (rest >= 0x80) {
            write((rest and 0x7F) or 0x80)
            rest = rest ushr 7
        }
        write(rest)
    }

    private class Decoder(private val block: ByteArray) {
        private var position = 0

        fun status(): Int? {
            var status: Int? = null
            while (position < block.size) {
                val first = block[position].toInt() and 0xFF
                when {
                    first and 0x80 != 0 -> {
                        val index = checkIndex(readInteger(7))
                        if (index in STATIC_STATUS) {
                            status = STATIC_STATUS_VALUES[index - STATIC_STATUS.first]
                        }
                    }

                    first and 0xE0 == 0x20 -> readInteger(5) // 动态表大小更新
                    else -> {
                        val nameIndex = readInteger(if (first and 0x40 != 0) 6 else 4)
                        if (nameIndex == 0) skipString() else checkIndex(nameIndex)
                        if (nameIndex in STATIC_STATUS) status = readStatusValue() else skipString()
                    }
                }
            }
            return status
        }

        private fun checkIndex(index: Int): Int {
            if (index !in 1..STATIC_TABLE_SIZE) throw IOException("HTTP/2 响应头引用了无效的下标")
            return index
        }

        private fun readInteger(prefixBits: Int): Int {
            val limit = (1 shl prefixBits) - 1
            var value = block[position++].toInt() and limit
            if (value < limit) return value
            var shift = 0
            while (true) {
                val b = block[position++].toInt() and 0xFF
                if (shift > 21) throw IOException("HTTP/2 响应头中的整数过大")
                value += (b and 0x7F) shl shift
                if (b and 0x80 == 0) return value
                shift += 7
            }
        }

        private fun skipString() {
            val length = readInteger(7)
            if (length > block.size - position) throw IOException("HTTP/2 响应头不完整")
            position += length
        }

        private fun readStatusValue(): Int {
            val huffman = block[position].toInt() and 0x80 != 0
            val start = position
            skipString()
            val end = position
            position = start
            val length = readInteger(7)
            val begin = position
            position = end
            return if (huffman) huffmanDigits(begin) else {
                String(block, begin, length, Charsets.ISO_8859_1).toIntOrNull()
                    ?: throw IOException("HTTP/2 状态码无效")
            }
        }

        /** 状态码只有数字，因此只需要霍夫曼表里数字那一段：0～2 占 5 位，3～9 占 6 位。 */
        private fun huffmanDigits(begin: Int): Int {
            var bit = begin * 8
            fun next(): Int {
                val value = (block[bit / 8].toInt() shr (7 - bit % 8)) and 1
                bit++
                return value
            }

            var status = 0
            repeat(3) {
                var code = 0
                repeat(5) { code = (code shl 1) or next() }
                val digit = if (code <= 2) code else ((code shl 1) or next()) - 25 + 3
                if (digit !in 0..9) throw IOException("HTTP/2 状态码无效")
                status = status * 10 + digit
            }
            return status
        }
    }
}
