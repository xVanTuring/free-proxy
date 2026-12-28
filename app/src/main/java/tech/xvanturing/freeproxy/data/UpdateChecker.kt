package tech.xvanturing.freeproxy.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 查询 GitHub 上的最新正式版本。只负责比较版本号，不下载任何安装包。 */
class UpdateChecker(
    val currentVersion: String,
    private val endpoint: String = LATEST_RELEASE_API,
) {

    /** 返回比当前更新的版本号（不带 `v` 前缀）；已是最新则返回 null。 */
    @Throws(IOException::class)
    suspend fun findNewerVersion(): String? = withContext(Dispatchers.IO) {
        val latest = fetchLatestTag().removePrefix("v")
        latest.takeIf { isNewerVersion(it, currentVersion) }
    }

    private fun fetchLatestTag(): String {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            // 系统默认的 User-Agent 带有机型与系统版本，没有必要发出去
            connection.setRequestProperty("User-Agent", "FreeProxy")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return json.decodeFromString<Release>(body).tagName
        } catch (e: SerializationException) {
            throw IOException("无法解析版本信息", e)
        } finally {
            connection.disconnect()
        }
    }

    @Serializable
    private data class Release(@SerialName("tag_name") val tagName: String)

    companion object {
        const val PROJECT_ADDRESS = "github.com/xVanTuring/free-proxy"
        const val RELEASES_PAGE = "https://$PROJECT_ADDRESS/releases/latest"
        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/xVanTuring/free-proxy/releases/latest"
        private const val TIMEOUT_MS = 10_000

        private val json = Json { ignoreUnknownKeys = true }
    }
}

/** 逐段按数字比较，缺少的段视为 0；[candidate] 不是 `1.2.3` 形式时一律视为没有更新。 */
internal fun isNewerVersion(candidate: String, current: String): Boolean {
    val new = parseVersion(candidate) ?: return false
    val old = parseVersion(current) ?: return false
    for (i in 0 until maxOf(new.size, old.size)) {
        val difference = new.getOrElse(i) { 0 }.compareTo(old.getOrElse(i) { 0 })
        if (difference != 0) return difference > 0
    }
    return false
}

private fun parseVersion(version: String): List<Int>? =
    version.split('.').map { it.toIntOrNull() ?: return null }
