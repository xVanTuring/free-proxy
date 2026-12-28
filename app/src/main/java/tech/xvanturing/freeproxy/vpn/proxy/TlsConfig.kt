package tech.xvanturing.freeproxy.vpn.proxy

import android.annotation.SuppressLint
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/** 到代理这一跳的 TLS 校验策略。 */
internal class TlsConfig(
    val socketFactory: SSLSocketFactory,
    val verifyHostname: Boolean = true,
) {
    companion object {
        /** 系统信任的证书 + 主机名校验。 */
        fun strict() = TlsConfig(SSLSocketFactory.getDefault() as SSLSocketFactory)

        /**
         * 接受任何证书。流量仍然加密，但无法防范中间人冒充代理，
         * 只在用户为某条配置明确打开开关时使用（自签名证书的自建代理）。
         */
        fun insecure(): TlsConfig {
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(AcceptAllTrustManager), null)
            return TlsConfig(context.socketFactory, verifyHostname = false)
        }
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private object AcceptAllTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}

/**
 * ALPN 的公开接口 Android 10 才有；更早的系统上 conscrypt 已实现同样的功能，
 * 只是没有公开，需要反射调用。
 */
internal object Alpn {

    @SuppressLint("NewApi")
    fun offer(socket: SSLSocket, protocol: String) {
        try {
            socket.sslParameters = socket.sslParameters.apply {
                applicationProtocols = arrayOf(protocol)
            }
        } catch (_: NoSuchMethodError) {
            // 线上格式：每个协议名前带一个字节的长度
            val encoded = byteArrayOf(protocol.length.toByte()) + protocol.toByteArray(Charsets.US_ASCII)
            runCatching {
                socket.javaClass.getMethod("setAlpnProtocols", ByteArray::class.java)
                    .invoke(socket, encoded)
            }
        }
    }

    @SuppressLint("NewApi")
    fun selected(socket: SSLSocket): String? = try {
        socket.applicationProtocol
    } catch (_: NoSuchMethodError) {
        runCatching {
            val bytes = socket.javaClass.getMethod("getAlpnSelectedProtocol").invoke(socket)
            (bytes as? ByteArray)?.toString(Charsets.US_ASCII)
        }.getOrNull()
    }
}
