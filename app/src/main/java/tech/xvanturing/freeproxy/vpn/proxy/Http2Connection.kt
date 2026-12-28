package tech.xvanturing.freeproxy.vpn.proxy

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.min

/** 整条 HTTP/2 连接不可用（而不是某个目标连不上），换一条新连接重试才有意义。 */
internal class Http2ConnectionException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * 一条到代理的 HTTP/2 连接，每个 CONNECT 隧道是其中的一个流（RFC 9113 §8.5）。
 *
 * 线程模型：一个读线程分发收到的帧；一个写线程发送控制帧（含 HEADERS）；
 * DATA 帧由各会话自己的线程直接写。读线程和 close() 只往队列里放控制帧，从不等待网络，
 * 否则双方都忙着写、都不读时会互相卡死。
 */
internal class Http2Connection(private val transport: ProxyConnection) : AutoCloseable {

    private val input = BufferedInputStream(transport.inputStream, IO_BUFFER)
    private val output = BufferedOutputStream(transport.outputStream, IO_BUFFER)
    private val writeLock = Any()
    private val controlFrames = LinkedBlockingQueue<ByteArray>(MAX_PENDING_CONTROL)

    /** 保护以下全部可变状态；等待发送窗口的线程也挂在它上面。 */
    private val lock = Object()
    private val streams = HashMap<Int, Http2Stream>()
    private var activeStreams = 0
    private var nextStreamId = 1
    private var maxStreams = DEFAULT_MAX_STREAMS
    private var sendWindow = DEFAULT_WINDOW.toLong()
    private var peerInitialWindow = DEFAULT_WINDOW
    private var goingAway = false
    private var failure: IOException? = null

    /** 只在读线程上使用。 */
    private var unacknowledged = 0

    @Volatile
    private var lastReadAt = System.nanoTime()

    private var writer: Thread? = null

    /** 交换 SETTINGS 并启动收发线程。调用前应设好 transport 的读超时。 */
    @Throws(IOException::class)
    fun start() {
        val settings = ByteArrayOutputStream().apply {
            writeSetting(SETTINGS_HEADER_TABLE_SIZE, 0)
            writeSetting(SETTINGS_ENABLE_PUSH, 0)
            writeSetting(SETTINGS_INITIAL_WINDOW_SIZE, STREAM_WINDOW)
        }.toByteArray()
        output.write(PREFACE)
        output.write(frame(TYPE_SETTINGS, 0, 0, settings))
        output.write(windowUpdate(0, CONNECTION_WINDOW - DEFAULT_WINDOW))
        output.flush()

        val first = readFrame()
        if (first.type != TYPE_SETTINGS || first.flags and FLAG_ACK != 0) {
            throw IOException("代理的 HTTP/2 握手不正确")
        }
        handle(first)
        transport.soTimeout = 0

        writer = thread(isDaemon = true, name = "freeproxy-h2-write") { writeLoop() }
        thread(isDaemon = true, name = "freeproxy-h2-read") { readLoop() }
    }

    /** 占一个流的名额；连接已不可用或并发已满时返回 false。 */
    fun tryReserve(): Boolean = synchronized(lock) {
        val available = failure == null && !goingAway && activeStreams < maxStreams &&
            nextStreamId < MAX_STREAM_ID
        if (available) activeStreams++
        available
    }

    val isUsable: Boolean get() = synchronized(lock) { failure == null && !goingAway }

    /** 打开一条 CONNECT 隧道。调用方必须先 [tryReserve] 成功。 */
    @Throws(IOException::class)
    fun connect(authority: String, proxyAuthorization: String?, timeoutMs: Long): ProxyConnection {
        val block = Hpack.encodeConnect(authority, proxyAuthorization)
        val stream = Http2Stream(this)
        synchronized(lock) {
            checkAlive()
            if (goingAway) throw Http2ConnectionException("代理正在关闭连接")
            if (block.size > MAX_FRAME) {
                activeStreams--
                throw IOException("用户名或密码过长")
            }
            stream.id = nextStreamId
            stream.sendWindow = peerInitialWindow.toLong()
            nextStreamId += 2
            streams[stream.id] = stream
            // 在锁内入队，保证流编号按递增顺序发出
            enqueue(frame(TYPE_HEADERS, FLAG_END_HEADERS, stream.id, block))
        }
        try {
            val status = awaitStatus(stream, timeoutMs)
            if (status !in 200..299) throw IOException(connectFailureMessage(status))
            return stream
        } catch (t: Throwable) {
            stream.close()
            throw t
        }
    }

    /**
     * 等待 CONNECT 的应答，同时用 PING 判断连接是否还活着。
     *
     * 手机切换网络后旧 TCP 连接不会立刻报错；所有会话又共用这一条连接，
     * 不主动探测的话，每个新连接都要白等到超时。
     */
    private fun awaitStatus(stream: Http2Stream, timeoutMs: Long): Int {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var pingAt = if (System.nanoTime() - lastReadAt > LIVENESS_NANOS) sendPing() else null
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw SocketTimeoutException("等待代理响应超时")
            stream.awaitStatus(min(remaining, LIVENESS_NANOS))?.let { return it }

            val sentAt = pingAt
            if (sentAt == null || lastReadAt - sentAt >= 0) {
                pingAt = sendPing()
            } else if (System.nanoTime() - sentAt >= LIVENESS_NANOS) {
                fail(IOException("代理连接已失去响应"))
            }
        }
    }

    private fun sendPing(): Long {
        val now = System.nanoTime()
        enqueue(frame(TYPE_PING, 0, 0, ByteArray(8)))
        return now
    }

    override fun close() = fail(IOException("代理连接已关闭"))

    /** 整条连接作废：唤醒并终止其中所有的流。 */
    private fun fail(cause: IOException) {
        val orphans = synchronized(lock) {
            if (failure != null) return
            failure = cause
            lock.notifyAll()
            streams.values.toList().also { streams.clear() }
        }
        val error = Http2ConnectionException(cause.message ?: "代理连接已断开", cause)
        orphans.forEach { it.onAborted(error) }
        writer?.interrupt()
        runCatching { transport.close() }
    }

    // ------------------------------------------------------------- 发送

    private fun writeLoop() {
        try {
            while (true) {
                val first = controlFrames.take()
                synchronized(writeLock) {
                    output.write(first)
                    // 把已经排队的一并写出，减少 TLS 记录数
                    while (true) output.write(controlFrames.poll() ?: break)
                    output.flush()
                }
            }
        } catch (_: InterruptedException) {
            // fail() 要求退出
        } catch (e: IOException) {
            fail(e)
        }
    }

    private fun enqueue(frame: ByteArray) {
        // 队列满说明对端长时间不收数据，这条连接已经没有意义。
        // 不能在这里直接 fail：调用方可能正持有锁。
        if (!controlFrames.offer(frame)) {
            thread(isDaemon = true) { fail(IOException("代理长时间不接收数据")) }
        }
    }

    /** 按流和连接两级窗口发送数据；窗口用尽时阻塞。 */
    @Throws(IOException::class)
    internal fun sendData(stream: Http2Stream, data: ByteArray, offset: Int, length: Int) {
        var sent = 0
        while (sent < length) {
            val chunk = synchronized(lock) {
                checkWritable(stream)
                while (min(sendWindow, stream.sendWindow) <= 0) {
                    lock.wait()
                    checkWritable(stream)
                }
                val allowed = minOf(
                    (length - sent).toLong(), MAX_FRAME.toLong(), sendWindow, stream.sendWindow,
                ).toInt()
                sendWindow -= allowed
                stream.sendWindow -= allowed
                allowed
            }
            writeData(stream.id, 0, data, offset + sent, chunk)
            sent += chunk
        }
    }

    /** 调用方必须持有 [lock]。 */
    private fun checkWritable(stream: Http2Stream) {
        checkAlive()
        stream.checkWritable()
    }

    /** 调用方必须持有 [lock]。 */
    private fun checkAlive() {
        failure?.let { throw Http2ConnectionException(it.message ?: "代理连接已断开", it) }
    }

    internal fun sendEndOfStream(stream: Http2Stream) = writeData(stream.id, FLAG_END_STREAM, EMPTY, 0, 0)

    private fun writeData(id: Int, flags: Int, data: ByteArray, offset: Int, length: Int) {
        try {
            synchronized(writeLock) {
                output.write(frameHeader(TYPE_DATA, flags, id, length))
                output.write(data, offset, length)
                output.flush()
            }
        } catch (e: IOException) {
            fail(e)
            throw e
        }
    }

    internal fun acknowledge(stream: Http2Stream, bytes: Int) = enqueue(windowUpdate(stream.id, bytes))

    /** 唤醒正在等待发送窗口的线程，让它们看到流的新状态。 */
    internal fun wakeWriters() = synchronized(lock) { lock.notifyAll() }

    /** 流已结束，归还名额；[reset] 表示需要通知对端提前终止。 */
    internal fun release(stream: Http2Stream, reset: Boolean) {
        val known = synchronized(lock) {
            lock.notifyAll()
            (streams.remove(stream.id) != null).also { if (it) activeStreams-- }
        }
        if (known && reset) enqueue(resetFrame(stream.id, ERROR_CANCEL))
        closeIfDrained()
    }

    /** 对端已要求关闭、现有的流也都跑完了，就不必再留着这条连接。 */
    private fun closeIfDrained() {
        if (synchronized(lock) { goingAway && streams.isEmpty() }) close()
    }

    // ------------------------------------------------------------- 接收

    private class Frame(val type: Int, val flags: Int, val streamId: Int, val payload: ByteArray)

    private fun readLoop() {
        try {
            while (true) handle(readFrame())
        } catch (e: IOException) {
            fail(e)
        } catch (e: RuntimeException) {
            fail(IOException("代理发来的 HTTP/2 数据无效", e))
        }
    }

    private fun readFrame(): Frame {
        val header = input.readExactly(FRAME_HEADER)
        val length = (header.u8(0) shl 16) or (header.u8(1) shl 8) or header.u8(2)
        if (length > MAX_FRAME) throw IOException("代理发来的 HTTP/2 帧过大")
        val payload = input.readExactly(length)
        lastReadAt = System.nanoTime()
        return Frame(header.u8(3), header.u8(4), header.int32(5) and Int.MAX_VALUE, payload)
    }

    private fun handle(frame: Frame) {
        when (frame.type) {
            TYPE_DATA -> onData(frame)
            TYPE_HEADERS -> onHeaders(frame)
            TYPE_RST_STREAM -> {
                val stream = synchronized(lock) { streams[frame.streamId] } ?: return
                release(stream, reset = false)
                stream.onAborted(IOException("代理中止了该连接（${frame.payload.int32(0)}）"))
            }

            TYPE_SETTINGS -> if (frame.flags and FLAG_ACK == 0) onSettings(frame.payload)
            TYPE_PING -> if (frame.flags and FLAG_ACK == 0) {
                enqueue(frame(TYPE_PING, FLAG_ACK, 0, frame.payload))
            }

            TYPE_GOAWAY -> onGoAway(frame.payload.int32(0) and Int.MAX_VALUE)
            TYPE_WINDOW_UPDATE -> synchronized(lock) {
                val increment = frame.payload.int32(0) and Int.MAX_VALUE
                if (frame.streamId == 0) sendWindow += increment
                else streams[frame.streamId]?.let { it.sendWindow += increment }
                lock.notifyAll()
            }

            TYPE_PUSH_PROMISE, TYPE_CONTINUATION -> throw IOException("代理发来了意外的 HTTP/2 帧")
            else -> Unit // 规范要求忽略未知类型
        }
    }

    private fun onData(frame: Frame) {
        // 连接级窗口收到就归还，避免一个读得慢的流拖住其他流；内存占用由流级窗口约束
        unacknowledged += frame.payload.size
        if (unacknowledged >= CONNECTION_WINDOW / 4) {
            enqueue(windowUpdate(0, unacknowledged))
            unacknowledged = 0
        }
        val stream = synchronized(lock) { streams[frame.streamId] } ?: return
        val (start, end) = unpad(frame, 0)
        val data = if (start == 0 && end == frame.payload.size) {
            frame.payload
        } else {
            frame.payload.copyOfRange(start, end)
        }
        if (!stream.onData(data, padding = frame.payload.size - data.size)) {
            release(stream, reset = true)
            stream.onAborted(IOException("代理发送的数据超出了流量控制窗口"))
            return
        }
        if (frame.flags and FLAG_END_STREAM != 0) stream.onRemoteEnd()
    }

    private fun onHeaders(frame: Frame) {
        val (start, end) = unpad(frame, if (frame.flags and FLAG_PRIORITY != 0) 5 else 0)
        val block = ByteArrayOutputStream()
        block.write(frame.payload, start, end - start)
        var flags = frame.flags
        while (flags and FLAG_END_HEADERS == 0) {
            val next = readFrame()
            if (next.type != TYPE_CONTINUATION || next.streamId != frame.streamId) {
                throw IOException("代理发来的 HTTP/2 响应头不完整")
            }
            block.write(next.payload)
            if (block.size() > MAX_HEADER_BLOCK) throw IOException("代理响应头过长")
            flags = next.flags
        }
        val status = Hpack.decodeStatus(block.toByteArray())
        val stream = synchronized(lock) { streams[frame.streamId] } ?: return
        // 1xx 是临时应答，后面还会有正式的
        if (status != null && status >= 200) stream.onStatus(status)
        if (frame.flags and FLAG_END_STREAM != 0) stream.onRemoteEnd()
    }

    /** 去掉填充与优先级字段，返回有效内容的起止下标。 */
    private fun unpad(frame: Frame, extra: Int): Pair<Int, Int> {
        val padded = frame.flags and FLAG_PADDED != 0
        val start = extra + if (padded) 1 else 0
        val end = frame.payload.size - if (padded) frame.payload.u8(0) else 0
        if (start > end) throw IOException("代理发来的 HTTP/2 帧填充无效")
        return start to end
    }

    private fun onSettings(payload: ByteArray) {
        synchronized(lock) {
            for (offset in 0..payload.size - 6 step 6) {
                val value = payload.int32(offset + 2)
                when ((payload.u8(offset) shl 8) or payload.u8(offset + 1)) {
                    SETTINGS_MAX_CONCURRENT_STREAMS ->
                        maxStreams = if (value < 0) Int.MAX_VALUE else value

                    SETTINGS_INITIAL_WINDOW_SIZE -> {
                        if (value < 0) throw IOException("代理的 HTTP/2 窗口设置无效")
                        val delta = value - peerInitialWindow
                        peerInitialWindow = value
                        streams.values.forEach { it.sendWindow += delta }
                    }
                }
            }
            lock.notifyAll()
        }
        enqueue(frame(TYPE_SETTINGS, FLAG_ACK, 0, EMPTY))
    }

    /** 对端准备关闭：不再开新流，编号更大的流没有被处理，其余的继续跑完。 */
    private fun onGoAway(lastStreamId: Int) {
        val refused = synchronized(lock) {
            goingAway = true
            streams.values.filter { it.id > lastStreamId }
        }
        refused.forEach {
            release(it, reset = false)
            it.onAborted(Http2ConnectionException("代理正在关闭连接"))
        }
        closeIfDrained()
    }

    companion object {
        private val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII)
        private val EMPTY = ByteArray(0)

        internal const val TYPE_DATA = 0x0
        internal const val TYPE_HEADERS = 0x1
        internal const val TYPE_RST_STREAM = 0x3
        internal const val TYPE_SETTINGS = 0x4
        internal const val TYPE_PUSH_PROMISE = 0x5
        internal const val TYPE_PING = 0x6
        internal const val TYPE_GOAWAY = 0x7
        internal const val TYPE_WINDOW_UPDATE = 0x8
        internal const val TYPE_CONTINUATION = 0x9

        internal const val FLAG_ACK = 0x1
        internal const val FLAG_END_STREAM = 0x1
        internal const val FLAG_END_HEADERS = 0x4
        private const val FLAG_PADDED = 0x8
        private const val FLAG_PRIORITY = 0x20

        private const val SETTINGS_HEADER_TABLE_SIZE = 0x1
        private const val SETTINGS_ENABLE_PUSH = 0x2
        internal const val SETTINGS_MAX_CONCURRENT_STREAMS = 0x3
        private const val SETTINGS_INITIAL_WINDOW_SIZE = 0x4

        private const val ERROR_CANCEL = 0x8

        private const val FRAME_HEADER = 9
        internal const val MAX_FRAME = 16_384
        private const val MAX_HEADER_BLOCK = 64 * 1024
        private const val DEFAULT_WINDOW = 65_535
        internal const val STREAM_WINDOW = 512 * 1024
        private const val CONNECTION_WINDOW = 8 * 1024 * 1024
        private const val DEFAULT_MAX_STREAMS = 100
        private const val MAX_STREAM_ID = Int.MAX_VALUE - 2
        private const val MAX_PENDING_CONTROL = 4096
        private const val IO_BUFFER = 32 * 1024
        private val LIVENESS_NANOS = TimeUnit.SECONDS.toNanos(5)

        internal fun frameHeader(type: Int, flags: Int, streamId: Int, length: Int) = byteArrayOf(
            (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte(),
            type.toByte(), flags.toByte(),
            (streamId ushr 24).toByte(), (streamId ushr 16).toByte(),
            (streamId ushr 8).toByte(), streamId.toByte(),
        )

        internal fun frame(type: Int, flags: Int, streamId: Int, payload: ByteArray): ByteArray =
            frameHeader(type, flags, streamId, payload.size) + payload

        private fun windowUpdate(streamId: Int, increment: Int) =
            frame(TYPE_WINDOW_UPDATE, 0, streamId, increment.toBytes())

        private fun resetFrame(streamId: Int, error: Int) =
            frame(TYPE_RST_STREAM, 0, streamId, error.toBytes())

        private fun Int.toBytes() = byteArrayOf(
            (this ushr 24).toByte(), (this ushr 16).toByte(), (this ushr 8).toByte(), toByte(),
        )

        private fun ByteArrayOutputStream.writeSetting(id: Int, value: Int) {
            write(id ushr 8)
            write(id)
            write(value.toBytes())
        }

        private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

        private fun ByteArray.int32(index: Int): Int =
            (u8(index) shl 24) or (u8(index + 1) shl 16) or (u8(index + 2) shl 8) or u8(index + 3)
    }
}

/** HTTP/2 连接里的一个流，对外表现得和一条独占连接一样。 */
internal class Http2Stream(private val connection: Http2Connection) : ProxyConnection {

    /** 这两个字段由 [Http2Connection] 的锁保护。 */
    var id = 0
    var sendWindow = 0L

    private val lock = Object()
    private val chunks = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var buffered = 0
    private var consumed = 0
    private var status: Int? = null
    private var remoteEnded = false

    @Volatile
    private var localEnded = false

    @Volatile
    private var error: IOException? = null

    @Volatile
    override var soTimeout = 0

    override val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            val single = ByteArray(1)
            return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (len == 0) 0 else this@Http2Stream.read(b, off, len)
    }

    override val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) =
            connection.sendData(this@Http2Stream, b, off, len)
    }

    fun checkWritable() {
        error?.let { throw it }
        if (localEnded) throw IOException("上行已关闭")
    }

    /** 最多等 [nanos]；超时返回 null。 */
    fun awaitStatus(nanos: Long): Int? = synchronized(lock) {
        val deadline = System.nanoTime() + nanos
        while (status == null) {
            error?.let { throw it }
            if (remoteEnded) throw IOException("代理提前关闭了连接")
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) break
            lock.wait(remaining)
        }
        error?.let { throw it }
        status
    }

    private fun read(target: ByteArray, offset: Int, length: Int): Int {
        var acknowledge = 0
        val count = synchronized(lock) {
            val timeout = soTimeout
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.toLong())
            while (chunks.isEmpty()) {
                error?.let { throw it }
                if (remoteEnded) return -1
                if (timeout == 0) {
                    lock.wait()
                } else {
                    val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (remaining <= 0) throw SocketTimeoutException("读取超时")
                    lock.wait(remaining)
                }
            }
            val head = chunks.first()
            val size = min(length, head.size - headOffset)
            head.copyInto(target, offset, headOffset, headOffset + size)
            headOffset += size
            if (headOffset == head.size) {
                chunks.removeFirst()
                headOffset = 0
            }
            buffered -= size
            consumed += size
            if (!remoteEnded && consumed >= Http2Connection.STREAM_WINDOW / 2) {
                acknowledge = consumed
                consumed = 0
            }
            size
        }
        if (acknowledge > 0) connection.acknowledge(this, acknowledge)
        return count
    }

    // -------------------------------------------- 由连接的读线程调用

    fun onStatus(value: Int) = synchronized(lock) {
        if (status == null) status = value
        lock.notifyAll()
    }

    /** @return false 表示对端超出了我们给的窗口。 */
    fun onData(data: ByteArray, padding: Int): Boolean = synchronized(lock) {
        if (error != null) return true
        if (buffered + data.size > Http2Connection.STREAM_WINDOW) return false
        // 填充也占窗口，但不会经过 read()，直接计入待归还
        consumed += padding
        if (data.isNotEmpty()) {
            chunks.addLast(data)
            buffered += data.size
        }
        lock.notifyAll()
        true
    }

    fun onRemoteEnd() {
        synchronized(lock) {
            remoteEnded = true
            lock.notifyAll()
        }
        if (localEnded) connection.release(this, reset = false)
    }

    fun onAborted(cause: IOException) {
        synchronized(lock) {
            if (error == null) error = cause
            chunks.clear()
            buffered = 0
            lock.notifyAll()
        }
        connection.wakeWriters()
    }

    // ------------------------------------------------------------ 关闭

    override fun shutdownOutput(): Boolean {
        synchronized(lock) {
            if (localEnded || error != null) return true
            localEnded = true
        }
        connection.sendEndOfStream(this)
        if (synchronized(lock) { remoteEnded }) connection.release(this, reset = false)
        return true
    }

    override fun close() {
        onAborted(IOException("连接已关闭"))
        // 双方都已正常结束的流此前已经归还，这里不会重复通知对端
        connection.release(this, reset = true)
    }
}
