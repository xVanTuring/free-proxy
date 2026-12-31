package tech.xvanturing.freeproxy.data

import tech.xvanturing.freeproxy.data.model.ProxyType
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** 订阅更新失败的原因，界面据此给出对应语言的提示。 */
enum class SubscriptionError { NETWORK, BAD_STATUS, TOO_LARGE, NO_NODES }

class SubscriptionException(
    val error: SubscriptionError,
    cause: Throwable? = null,
) : IOException(error.name, cause)

/** 下载订阅内容。阻塞调用，需在 IO 线程执行。 */
@Throws(SubscriptionException::class)
fun fetchSubscription(url: String, maxBytes: Int = MAX_SUBSCRIPTION_BYTES): String {
    val connection = try {
        URL(url).openConnection() as HttpURLConnection
    } catch (e: IOException) {
        throw SubscriptionException(SubscriptionError.NETWORK, e)
    }
    try {
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.useCaches = false
        // 系统默认的 User-Agent 带有机型与系统版本，没有必要发出去
        connection.setRequestProperty("User-Agent", "FreeProxy")
        // https 跳转到 http 时系统不会跟随，会在这里得到 3xx
        if (connection.responseCode != HttpURLConnection.HTTP_OK) {
            throw SubscriptionException(SubscriptionError.BAD_STATUS)
        }
        return connection.inputStream.use { input ->
            val body = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                body.write(buffer, 0, read)
                if (body.size() > maxBytes) throw SubscriptionException(SubscriptionError.TOO_LARGE)
            }
            String(body.toByteArray(), Charsets.UTF_8)
        }
    } catch (e: SubscriptionException) {
        throw e
    } catch (e: IOException) {
        throw SubscriptionException(SubscriptionError.NETWORK, e)
    } finally {
        connection.disconnect()
    }
}

/** 常见的公开列表不超过 500 KB，2 MB 约十万行。 */
private const val MAX_SUBSCRIPTION_BYTES = 2 * 1024 * 1024
private const val TIMEOUT_MS = 15_000

/** 只接受 https 地址；不合法时返回 null。 */
fun normalizeSubscriptionUrl(raw: String): String? {
    val url = raw.trim()
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    return url.takeIf { uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty() }
}

/** 没有填写名称时的默认名：GitHub 上的列表用“仓库 · 文件名”，其余用域名。 */
fun defaultSubscriptionName(url: String): String {
    val uri = runCatching { URI(url) }.getOrNull() ?: return url
    val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
    return if (uri.host == "raw.githubusercontent.com" && segments.size >= 3) {
        "${segments[0]}/${segments[1]} · ${segments.last()}"
    } else {
        uri.host ?: url
    }
}

/** 不少仓库按协议分文件（http.txt、socks5.txt），据此给出默认协议的初始值。 */
fun guessDefaultType(url: String): ProxyType {
    val file = url.trim().substringBefore('?').substringAfterLast('/').lowercase()
    return if ("http" in file) ProxyType.HTTP else ProxyType.SOCKS5
}
