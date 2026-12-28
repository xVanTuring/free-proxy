package tech.xvanturing.freeproxy.vpn.share

import tech.xvanturing.freeproxy.vpn.proxy.ProxyClient
import tech.xvanturing.freeproxy.vpn.proxy.ProxyConnection
import tech.xvanturing.freeproxy.vpn.proxy.basicCredentials
import tech.xvanturing.freeproxy.vpn.proxy.readExactly
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class LanShareConfig(
    val port: Int,
    val username: String = "",
    val password: String = "",
) {
    val requiresAuth: Boolean get() = username.isNotEmpty()
}

/**
 * 供局域网内其他设备使用的代理入口，收到的连接经当前上游代理转发。
 *
 * 同一个端口同时支持 HTTP 代理和 SOCKS5：SOCKS5 的首字节固定是 0x05，不会与 HTTP 混淆。
 * 只处理 TCP；目标域名原样交给上游解析，不在本机查询。
 */
class LanProxyServer(
    private val config: LanShareConfig,
    private val connect: (InetSocketAddress) -> ProxyConnection,
    private val events: Events,
    private val isAllowed: (Socket) -> Boolean = LanAddresses::isDirectlyConnected,
) : AutoCloseable {

    interface Events {
        fun onUpload(bytes: Int)
        fun onDownload(bytes: Int)

        /** [error] 为 null 表示连接成功。 */
        fun onConnect(target: InetSocketAddress, error: String?)
    }

    private val server = ServerSocket()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "freeproxy-share").apply { isDaemon = true }
    }

    val port: Int get() = server.localPort

    /** 开始监听；端口被占用等情况会抛异常。 */
    @Throws(IOException::class)
    fun start() {
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(config.port), BACKLOG)
        } catch (e: IOException) {
            close()
            throw e
        }
        executor.execute(::acceptLoop)
    }

    override fun close() {
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
        executor.shutdownNow()
    }

    private fun acceptLoop() {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                if (server.isClosed) return
                // 例如文件描述符暂时用尽：稍等再试，避免空转
                try {
                    Thread.sleep(ACCEPT_RETRY_MS)
                } catch (_: InterruptedException) {
                    return
                }
                continue
            }
            if (clients.size >= MAX_CLIENTS || !isAllowed(client)) {
                runCatching { client.close() }
                continue
            }
            clients += client
            try {
                executor.execute { serve(client) }
            } catch (_: RuntimeException) {
                // close() 已经关掉线程池
                release(client)
            }
        }
    }

    private fun release(client: Socket) {
        clients -= client
        runCatching { client.close() }
    }

    private fun serve(client: Socket) {
        try {
            // close() 可能在登记之后、执行之前发生
            if (server.isClosed) return
            client.tcpNoDelay = true
            client.keepAlive = true
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream(), BUFFER_SIZE)
            input.mark(1)
            val first = input.read()
            if (first < 0) return
            if (first == ProxyClient.SOCKS_VERSION) {
                serveSocks5(client, input)
            } else {
                input.reset()
                serveHttp(client, input)
            }
        } catch (_: Exception) {
            // 客户端断开、数据无效，或 close() 中断了等待。
            // 必须全部接住：线程池里未捕获的异常会让整个应用崩溃
        } finally {
            release(client)
        }
    }

    // ------------------------------------------------------------- SOCKS5

    private fun serveSocks5(client: Socket, input: InputStream) {
        val output = client.getOutputStream()
        val methods = input.readExactly(input.readExactly(1).u8(0))
        val method = if (config.requiresAuth) METHOD_USER_PASS else METHOD_NONE
        if (method.toByte() !in methods) {
            output.write(byteArrayOf(5, 0xFF.toByte()))
            return
        }
        output.write(byteArrayOf(5, method.toByte()))
        if (config.requiresAuth) {
            input.readExactly(1) // 子协商版本
            val username = input.readExactly(input.readExactly(1).u8(0))
            val password = input.readExactly(input.readExactly(1).u8(0))
            // 两项都比较完再判断，不暴露是哪一项错了
            val accepted = MessageDigest.isEqual(username, config.username.toByteArray()) and
                MessageDigest.isEqual(password, config.password.toByteArray())
            output.write(byteArrayOf(1, if (accepted) 0 else 1))
            if (!accepted) return
        }

        val request = input.readExactly(4)
        val host = when (request.u8(3)) {
            ProxyClient.ATYP_IPV4 -> InetAddress.getByAddress(input.readExactly(4)).hostAddress
            ProxyClient.ATYP_IPV6 -> InetAddress.getByAddress(input.readExactly(16)).hostAddress
            ProxyClient.ATYP_DOMAIN -> String(input.readExactly(input.readExactly(1).u8(0)))
            else -> null
        }
        if (host.isNullOrEmpty()) return output.writeSocksReply(SOCKS_BAD_ADDRESS)
        val port = input.readExactly(2).let { (it.u8(0) shl 8) or it.u8(1) }
        if (request.u8(1) != ProxyClient.CMD_CONNECT) return output.writeSocksReply(SOCKS_BAD_COMMAND)

        val upstream = open(host, port) ?: return output.writeSocksReply(SOCKS_FAILURE)
        upstream.use {
            output.writeSocksReply(0)
            relay(client, input, it)
        }
    }

    private fun OutputStream.writeSocksReply(code: Int) =
        write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))

    // --------------------------------------------------------------- HTTP

    private fun serveHttp(client: Socket, input: InputStream) {
        val output = client.getOutputStream()
        val lines = readHead(input)
        val parts = lines.first().split(' ')
        if (parts.size != 3) return output.writeError("400 Bad Request")
        val (method, target, version) = parts

        if (config.requiresAuth && !isAuthorized(lines)) {
            return output.writeError(
                "407 Proxy Authentication Required",
                "Proxy-Authenticate: Basic realm=\"FreeProxy\"\r\n",
            )
        }

        if (method == "CONNECT") {
            val (host, port) = parseAuthority(target, defaultPort = null)
                ?: return output.writeError("400 Bad Request")
            val upstream = open(host, port) ?: return output.writeError("502 Bad Gateway")
            upstream.use {
                output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                relay(client, input, it)
            }
            return
        }

        // 明文 HTTP：请求行里是完整网址，转给源站时要改写成路径形式
        val uri = runCatching { URI(target) }.getOrNull()
        val authority = uri?.takeIf { it.scheme.equals("http", ignoreCase = true) }?.rawAuthority
            ?.let { parseAuthority(it.substringAfterLast('@'), defaultPort = 80) }
            ?: return output.writeError("400 Bad Request")
        val upstream = open(authority.first, authority.second)
            ?: return output.writeError("502 Bad Gateway")
        upstream.use {
            val path = buildString {
                append(uri.rawPath.orEmpty().ifEmpty { "/" })
                uri.rawQuery?.let { query -> append('?').append(query) }
            }
            val head = buildString {
                append("$method $path $version\r\n")
                lines.drop(1).filterNot(::isHopByHop).forEach { line -> append(line).append("\r\n") }
                // 之后只做透明转发，因此一条连接只承载一个请求
                append("Connection: close\r\n\r\n")
            }
            it.outputStream.write(head.toByteArray(Charsets.ISO_8859_1))
            it.outputStream.flush()
            relay(client, input, it)
        }
    }

    private fun readHead(input: InputStream): List<String> {
        val lines = mutableListOf<String>()
        val line = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("请求不完整")
            if (++total > MAX_HEAD) throw IOException("请求头过长")
            if (b != '\n'.code) {
                line.write(b)
                continue
            }
            val text = line.toByteArray().toString(Charsets.ISO_8859_1).removeSuffix("\r")
            line.reset()
            if (text.isNotEmpty()) lines += text else if (lines.isNotEmpty()) return lines
        }
    }

    private fun isAuthorized(lines: List<String>): Boolean {
        val value = lines.drop(1)
            .firstOrNull { it.substringBefore(':').equals("Proxy-Authorization", ignoreCase = true) }
            ?.substringAfter(':')?.trim() ?: return false
        if (!value.substringBefore(' ').equals("Basic", ignoreCase = true)) return false
        val expected = basicCredentials(config.username, config.password).substringAfter(' ')
        return MessageDigest.isEqual(
            value.substringAfter(' ').trim().toByteArray(),
            expected.toByteArray(),
        )
    }

    /** 这些头只对客户端到本代理这一跳有意义，不能转给源站（尤其是代理凭据）。 */
    private fun isHopByHop(line: String): Boolean =
        line.substringBefore(':').trim().lowercase() in HOP_BY_HOP

    private fun parseAuthority(value: String, defaultPort: Int?): Pair<String, Int>? {
        val portStart = value.lastIndexOf(':').takeIf { it > value.lastIndexOf(']') }
        val host = value.substring(0, portStart ?: value.length).removeSurrounding("[", "]")
        val port = if (portStart == null) defaultPort else value.substring(portStart + 1).toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) return null
        return host to port
    }

    private fun OutputStream.writeError(status: String, headers: String = "") {
        write("HTTP/1.1 $status\r\n${headers}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
    }

    // --------------------------------------------------------------- 转发

    private fun open(host: String, port: Int): ProxyConnection? {
        val target = LanAddresses.toTarget(host, port)
        return try {
            connect(target).also { events.onConnect(target, null) }
        } catch (e: IOException) {
            events.onConnect(target, e.message ?: "失败")
            null
        }
    }

    /** 双向转发，两个方向都结束后返回。[input] 可能已缓冲了部分数据，必须沿用同一个。 */
    private fun relay(client: Socket, input: InputStream, upstream: ProxyConnection) {
        var lastActivity = System.nanoTime()
        val lock = Any()
        fun touch() = synchronized(lock) { lastActivity = System.nanoTime() }
        fun isIdle(timeoutMs: Long) = synchronized(lock) {
            System.nanoTime() - lastActivity > TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        }
        val downloaded = CountDownLatch(1)

        client.soTimeout = IDLE_POLL_MS
        val upload = executor.submit {
            try {
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val count = try {
                        input.read(buffer)
                    } catch (e: SocketTimeoutException) {
                        // 单纯下载时上行本来就没有数据，两个方向都空闲才算超时
                        if (isIdle(IDLE_TIMEOUT_MS)) throw e else continue
                    }
                    if (count < 0) break
                    upstream.outputStream.write(buffer, 0, count)
                    upstream.outputStream.flush()
                    events.onUpload(count)
                    touch()
                }
                if (!upstream.shutdownOutput()) {
                    // 代理不知道上行已结束，可能一直不关连接，由这里负责超时回收
                    while (!downloaded.await(HALF_CLOSED_POLL_S, TimeUnit.SECONDS)) {
                        if (isIdle(ProxyConnection.HALF_CLOSED_IDLE_MS)) throw IOException("连接空闲")
                    }
                }
            } catch (_: IOException) {
                upstream.close()
                runCatching { client.close() }
            }
        }
        try {
            val output = client.getOutputStream()
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = upstream.inputStream.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                events.onDownload(count)
                touch()
            }
            client.shutdownOutput()
            downloaded.countDown()
            upload.get()
        } finally {
            // 让仍阻塞着的上行方向立即退出
            downloaded.countDown()
            upstream.close()
            runCatching { client.close() }
        }
    }

    private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

    private companion object {
        const val BACKLOG = 64
        const val MAX_CLIENTS = 256
        const val BUFFER_SIZE = 16 * 1024
        const val MAX_HEAD = 64 * 1024
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val IDLE_POLL_MS = 30_000
        const val IDLE_TIMEOUT_MS = 300_000L
        const val HALF_CLOSED_POLL_S = 5L
        const val ACCEPT_RETRY_MS = 200L

        const val METHOD_NONE = 0
        const val METHOD_USER_PASS = 2
        const val SOCKS_FAILURE = 1
        const val SOCKS_BAD_COMMAND = 7
        const val SOCKS_BAD_ADDRESS = 8

        val HOP_BY_HOP = setOf(
            "connection", "proxy-connection", "proxy-authorization", "keep-alive",
        )
    }
}
