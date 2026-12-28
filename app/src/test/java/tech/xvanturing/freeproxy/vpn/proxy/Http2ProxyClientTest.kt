package tech.xvanturing.freeproxy.vpn.proxy

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.data.model.ProxyType
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.random.Random

/** 用一个最小的 HTTP/2 回显代理验证多路复用、流量控制、关闭与重连。 */
class Http2ProxyClientTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val server = EchoServer()
    private val client = ProxyClient(
        profile = ProxyProfile(
            id = "test", name = "test", type = ProxyType.HTTP2,
            host = "localhost", port = server.port,
        ),
        proxyAddress = InetSocketAddress("127.0.0.1", server.port),
        protector = NoProtector,
        tls = TlsConfig(TestTls.context.socketFactory),
    )

    @After
    fun tearDown() {
        client.close()
        server.close()
    }

    private fun connect(host: String = "ok.test") =
        client.connectTcp(InetSocketAddress.createUnresolved(host, 443))

    @Test
    fun `多条隧道共用一条连接且互不串流`() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..8).map { seed ->
                pool.submit<Boolean> {
                    // 远大于初始窗口（64KB）和流窗口（512KB），两个方向都会用到窗口更新
                    val sent = Random(seed).nextBytes(1_500_000)
                    connect().use { connection ->
                        val writer = thread {
                            connection.outputStream.write(sent)
                            connection.shutdownOutput()
                        }
                        val received = connection.inputStream.readBytes()
                        writer.join()
                        received.contentEquals(sent)
                    }
                }
            }
            results.forEach { assertTrue(it.get(30, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, server.connections.get())
    }

    @Test
    fun `代理拒绝时报出状态码且连接仍可用`() {
        val error = assertThrows(IOException::class.java) { connect("denied.test") }
        assertTrue(error.message!!.contains("403"))
        connect().close()
        assertEquals(1, server.connections.get())
    }

    @Test
    fun `不读数据的流不影响其他流`() {
        val stalled = connect()
        val writer = thread(isDaemon = true) {
            runCatching { while (true) stalled.outputStream.write(ByteArray(16_384)) }
        }
        writer.join(500)
        assertTrue("应因窗口用尽而阻塞", writer.isAlive)

        connect().use { connection ->
            connection.outputStream.write("ping".toByteArray())
            assertArrayEquals("ping".toByteArray(), connection.inputStream.readExactly(4))
        }

        stalled.close()
        writer.join(2_000)
        assertTrue("close 应唤醒写线程", !writer.isAlive)
        assertTrue("应通知代理终止该流", server.awaitReset())
    }

    @Test
    fun `读超时与关闭`() {
        val connection = connect()
        connection.soTimeout = 100
        assertThrows(SocketTimeoutException::class.java) { connection.inputStream.read() }
        connection.soTimeout = 0

        val outcome = CopyOnWriteArrayList<Throwable>()
        val reader = thread { runCatching { connection.inputStream.read() }.onFailure { outcome += it } }
        Thread.sleep(100)
        connection.close()
        reader.join(2_000)
        assertTrue(outcome.single() is IOException)
    }

    @Test
    fun `连接断开后自动换新连接`() {
        val old = connect()
        server.dropConnections()
        assertThrows(IOException::class.java) { old.inputStream.read() }
        connect().close()
        assertEquals(2, server.connections.get())
    }

    @Test
    fun `收到 GOAWAY 后新隧道走新连接，旧隧道跑完`() {
        val old = connect()
        server.goAway()
        // GOAWAY 是异步到达的，用一次往返确认客户端已经处理过它
        old.outputStream.write("a".toByteArray())
        assertEquals('a'.code, old.inputStream.read())

        connect().close()
        assertEquals(2, server.connections.get())

        old.outputStream.write("b".toByteArray())
        assertEquals('b'.code, old.inputStream.read())
        old.close()
    }

    @Test
    fun `超过并发上限时另开连接`() {
        val held = (1..EchoServer.MAX_STREAMS).map { connect() }
        connect().close()
        assertEquals(2, server.connections.get())
        held.forEach { it.close() }
    }

    @Test
    fun `不支持 HTTP2 的代理给出明确提示`() {
        server.alpn = "http/1.1"
        val error = assertThrows(IOException::class.java) { connect() }
        assertTrue(error.message, error.message!!.contains("HTTP/2") || error.message!!.contains("TLS"))
    }
}

/** 每个流原样回显；authority 为 denied.test 时回 403。严格遵守客户端给出的窗口。 */
private class EchoServer : AutoCloseable {
    private val listener = TestTls.context.serverSocketFactory
        .createServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
    private val sessions = CopyOnWriteArrayList<Session>()
    private val resets = AtomicInteger()
    val connections = AtomicInteger()

    @Volatile
    var alpn = "h2"
    val port: Int get() = listener.localPort

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { listener.accept() as SSLSocket }.getOrNull() ?: break
                socket.sslParameters = socket.sslParameters.apply { applicationProtocols = arrayOf(alpn) }
                connections.incrementAndGet()
                val session = Session(socket)
                sessions += session
                thread(isDaemon = true) { runCatching { session.run() } }
            }
        }
    }

    fun awaitReset(): Boolean {
        repeat(40) { if (resets.get() > 0) return true else Thread.sleep(50) }
        return false
    }

    fun dropConnections() = sessions.forEach { it.socket.close() }
    fun goAway() = sessions.first().goAway()

    override fun close() {
        listener.close()
        dropConnections()
    }

    private inner class Session(val socket: SSLSocket) {
        private val lock = Object()
        private var connectionWindow = 65_535
        private var initialWindow = 65_535
        private var lastStream = 0
        private val streamWindows = ConcurrentHashMap<Int, Int>()
        private val queues = ConcurrentHashMap<Int, java.util.concurrent.LinkedBlockingQueue<ByteArray>>()

        fun send(type: Int, flags: Int, id: Int, payload: ByteArray = ByteArray(0)) =
            synchronized(this) {
                socket.outputStream.write(Http2Connection.frame(type, flags, id, payload))
                socket.outputStream.flush()
            }

        fun goAway() = send(Http2Connection.TYPE_GOAWAY, 0, 0, int(lastStream) + int(0))

        fun run() {
            val input = DataInputStream(socket.inputStream.buffered())
            input.readFully(ByteArray(24)) // 连接前言
            send(
                Http2Connection.TYPE_SETTINGS, 0, 0,
                byteArrayOf(0, Http2Connection.SETTINGS_MAX_CONCURRENT_STREAMS.toByte()) + int(MAX_STREAMS),
            )
            while (true) {
                val length = (input.readUnsignedByte() shl 16) or input.readUnsignedShort()
                val type = input.readUnsignedByte()
                val flags = input.readUnsignedByte()
                val id = input.readInt()
                val payload = ByteArray(length).also(input::readFully)
                when (type) {
                    Http2Connection.TYPE_SETTINGS -> if (flags and 1 == 0) {
                        for (o in payload.indices step 6) {
                            if (payload[o + 1].toInt() == 4) initialWindow = int(payload, o + 2)
                        }
                        send(type, 1, 0)
                    }

                    Http2Connection.TYPE_PING -> if (flags and 1 == 0) send(type, 1, 0, payload)
                    Http2Connection.TYPE_WINDOW_UPDATE -> synchronized(lock) {
                        if (id == 0) connectionWindow += int(payload, 0)
                        else streamWindows.computeIfPresent(id) { _, v -> v + int(payload, 0) }
                        lock.notifyAll()
                    }

                    Http2Connection.TYPE_HEADERS -> onHeaders(id, String(payload, Charsets.ISO_8859_1))
                    Http2Connection.TYPE_RST_STREAM -> {
                        resets.incrementAndGet()
                        synchronized(lock) { streamWindows.remove(id); lock.notifyAll() }
                        queues.remove(id)?.put(END)
                    }

                    Http2Connection.TYPE_DATA -> {
                        // 连接窗口收到就归还，避免一个停滞的流拖住整条连接
                        if (payload.isNotEmpty()) {
                            send(Http2Connection.TYPE_WINDOW_UPDATE, 0, 0, int(payload.size))
                        }
                        queues[id]?.let {
                            if (payload.isNotEmpty()) it.put(payload)
                            if (flags and 1 != 0) it.put(END)
                        }
                    }
                }
            }
        }

        private fun onHeaders(id: Int, block: String) {
            lastStream = id
            if ("denied.test" in block) {
                // 403：静态表名字下标 8 + 明文值，同时结束流
                send(Http2Connection.TYPE_HEADERS, 5, id, byteArrayOf(8, 3) + "403".toByteArray())
                return
            }
            val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
            queues[id] = queue
            streamWindows[id] = initialWindow
            send(Http2Connection.TYPE_HEADERS, 4, id, byteArrayOf(0x88.toByte()))
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val data = queue.take()
                        if (data === END) break
                        echo(id, data)
                    }
                    send(Http2Connection.TYPE_DATA, 1, id)
                }
            }
        }

        private fun echo(id: Int, data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                val size = synchronized(lock) {
                    while (true) {
                        val window = streamWindows[id] ?: throw IOException("流已终止")
                        if (minOf(window, connectionWindow) > 0) break
                        lock.wait()
                    }
                    val n = minOf(data.size - offset, streamWindows.getValue(id), connectionWindow)
                    connectionWindow -= n
                    streamWindows[id] = streamWindows.getValue(id) - n
                    n
                }
                send(Http2Connection.TYPE_DATA, 0, id, data.copyOfRange(offset, offset + size))
                offset += size
            }
            // 回显完才归还流窗口，客户端不读时该流的上行也会停下来
            send(Http2Connection.TYPE_WINDOW_UPDATE, 0, id, int(data.size))
        }
    }

    private fun int(value: Int) = java.nio.ByteBuffer.allocate(4).putInt(value).array()
    private fun int(bytes: ByteArray, offset: Int) = java.nio.ByteBuffer.wrap(bytes, offset, 4).int

    companion object {
        const val MAX_STREAMS = 20
        private val END = ByteArray(0)
    }
}
