package tech.xvanturing.freeproxy.vpn.proxy

import java.net.DatagramSocket
import java.net.Socket
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** 测试共用：持有 localhost 自签名证书、并且信任它的 TLS 上下文。 */
internal object TestTls {

    val context: SSLContext by lazy {
        val password = "changeit".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply {
            load(Base64.getMimeDecoder().decode(TEST_KEYSTORE).inputStream(), password)
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(store, password) }
        // 只含私钥条目的 keystore 不会被当作信任锚，把证书单独放进信任库
        val trusted = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("proxy", store.getCertificate("proxy"))
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(trusted) }
        SSLContext.getInstance("TLS").apply {
            init(keys.keyManagers, trust.trustManagers, null)
        }
    }

    /** 仅供测试使用的自签名证书（CN / SAN = localhost），不对应任何真实服务。 */
    private const val TEST_KEYSTORE = """
MIID/gIBAzCCA6gGCSqGSIb3DQEHAaCCA5kEggOVMIIDkTCCASgGCSqGSIb3DQEHAaCCARkEggEVMIIBETCCAQ0GCyqGSIb3DQEM
CgECoIG9MIG6MGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBSUzkLuI/LHZEO0iT/rtc9OIs4iogICJxACASAwDAYIKoZI
hvcNAgkFADAdBglghkgBZQMEASoEEPCcOwvZ25aL2j3tk6bnOUEEUM1xAO16lH5tBILgSYJHpDApt9QP+HypkMPpsi/WeA5zHfmd
cY8AsnLQKzeIuX7QyVYY0SHf5mMwc7oO4NlN+YTnQJztVSDRbNBfSuv/BdIBMT4wGQYJKoZIhvcNAQkUMQweCgBwAHIAbwB4AHkw
IQYJKoZIhvcNAQkVMRQEElRpbWUgMTc5ODQ1Njg3OTUzMzCCAmEGCSqGSIb3DQEHBqCCAlIwggJOAgEAMIICRwYJKoZIhvcNAQcB
MGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBSGjEAPq9Ns1tTFhXZeEhkiVXjEYAICJxACASAwDAYIKoZIhvcNAgkFADAd
BglghkgBZQMEASoEEC+u+CXvnL0Zr98zgAnj1t6AggHQaq+/GAVx8KXlUkpvmJFpJ9vx+wUKT4c+9GVpZhPDeuovZsTrPauy4va9
NXXR8Cv58kEcdSkHPlrZrb4BhJdNmpAsnMSehBeeMSUX8obW/2iIrOq2bnN7C+PgeCSvgKulGhaTS+sQLltjIONzCqdGKMCxHKgP
Ij3cFDFK1JAasO9z6LAbozBYL3oT0a10ElQqDdQ/a8wNXUlte6OFTfq/AkeyHwH7TdR6bRx9NpR/quhkGb/2fPunr0hMrUS7tqXY
K3LtxEc8tVSFGoWQaO3+OKYjX5hzO1dlL6+PBcIjtCOh2GoNTP/nqaAnuq3Dy4BzbjYL+RoNtqgXQCCMxZyAaNlI1wkbJ2B+zbzv
l4YwdJvTO9KpBhUJogouM8WDdo6M7YAzIFG1/omIfSXVhijHDJrDj1rdvotdQtCdka2HOQxrMbmchNbj7I+OqRs8AvTdx3vDaXvV
FwPyqR8d+AEWDSIvd9pn8uhAtopUAfE2WP0hXvQqlFp14Zx2gvkwF8feRu2N71uj2hz1CKGriDTh7AJUkUmCyCD19BW3ZUW0ODjr
jU5sCUNVKWAXJ7XHav5ejoFPE7th0JEXSKkYSYp2FdMaBF9WtK2g2kg2VkmarzkwTTAxMA0GCWCGSAFlAwQCAQUABCB1KjAshk51
KwBDISBTDpqRAGejkmlSy6RMI1htgOqYfQQU5SyH9rkvlPFMdczIF2m4Tw6poVUCAicQ
"""
}

internal object NoProtector : SocketProtector {
    override fun protect(socket: Socket): Boolean = true
    override fun protect(socket: DatagramSocket): Boolean = true
}
