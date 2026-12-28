package tech.xvanturing.freeproxy.vpn.proxy

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

/**
 * 独占一个 socket 的代理连接：底层 TCP，外面可选包一层 TLS。
 *
 * 不直接把 [SSLSocket] 当普通 Socket 交出去，是因为它的 close() 会先尝试发送 close_notify：
 * 对端不收数据时这一步会阻塞，而会话可能正是在 TUN 读线程上被关闭的，一卡就是整条隧道。
 */
internal class SocketConnection(private val transport: Socket) : ProxyConnection {

    @Volatile
    private var tls: SSLSocket? = null

    override val inputStream: InputStream get() = (tls ?: transport).getInputStream()
    override val outputStream: OutputStream get() = (tls ?: transport).getOutputStream()

    /** 只作用于底层 socket，TLS 层的读取同样受它约束。 */
    override var soTimeout: Int
        get() = transport.soTimeout
        set(value) {
            transport.soTimeout = value
        }

    /**
     * 在已建立的 TCP 连接上完成 TLS 握手，默认校验证书链与主机名。
     *
     * @param host 用户填写的代理地址，用于 SNI 和证书主机名校验；不能用解析后的 IP。
     * @param alpn 要求协商出的应用层协议；对端不支持时抛异常。
     */
    @Throws(IOException::class)
    fun startTls(config: TlsConfig, host: String, port: Int, alpn: String? = null) {
        val socket = config.socketFactory.createSocket(transport, host, port, true) as SSLSocket
        tls = socket
        if (config.verifyHostname) {
            // SSLSocket 默认只校验证书链，不核对主机名，必须显式打开
            socket.sslParameters = socket.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
            }
        }
        if (alpn != null) Alpn.offer(socket, alpn)
        try {
            socket.startHandshake()
        } catch (e: SSLException) {
            throw IOException(
                if (e.isCertificateProblem()) {
                    "代理证书不受信任，或与服务器地址不符"
                } else {
                    "TLS 握手失败，请确认代理协议与端口"
                },
                e,
            )
        }
        if (alpn != null && Alpn.selected(socket) != alpn) {
            throw IOException("代理不支持 HTTP/2")
        }
    }

    /**
     * TLS 下不能直接关掉底层 TCP 的写方向：代理会当成连接异常中断，丢弃还没发完的响应。
     * 系统的 SSLSocket 又没有只发 close_notify 的办法，因此这种情况只能不通知对端。
     */
    override fun shutdownOutput(): Boolean {
        if (tls != null) return false
        transport.shutdownOutput()
        return true
    }

    override fun close() {
        tls?.let { socket ->
            // 先关掉底层读写：阻塞中的读写立即返回，随后的 close_notify 也只会快速失败
            runCatching { transport.shutdownOutput() }
            runCatching { transport.shutdownInput() }
            runCatching { socket.close() }
        }
        transport.close()
    }

    private fun SSLException.isCertificateProblem(): Boolean =
        this is SSLPeerUnverifiedException ||
            generateSequence<Throwable>(this) { it.cause }
                .take(MAX_CAUSE_DEPTH)
                .any { it is CertificateException || it is CertPathValidatorException }

    private companion object {
        const val MAX_CAUSE_DEPTH = 10
    }
}
