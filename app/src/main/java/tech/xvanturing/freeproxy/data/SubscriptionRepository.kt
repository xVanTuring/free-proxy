package tech.xvanturing.freeproxy.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import tech.xvanturing.freeproxy.data.model.ProxyNode
import tech.xvanturing.freeproxy.data.model.Subscription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

private val Context.subscriptionStore: DataStore<Preferences> by preferencesDataStore(name = "subscriptions")

/**
 * 订阅及其节点。
 *
 * 与配置分开存放：节点动辄上万，混进配置会拖慢每一次设置读写。
 * 节点文件可以随时重新下载，因此放在不参与备份的目录。
 */
class SubscriptionRepository(context: Context) {

    private val store = context.applicationContext.subscriptionStore
    private val nodeDirectory = File(context.applicationContext.noBackupFilesDir, "subscriptions")

    private val json = Json {
        ignoreUnknownKeys = true
    }

    val subscriptions: Flow<List<Subscription>> = store.data.map { it.readSubscriptions() }

    suspend fun add(subscription: Subscription) {
        store.edit { it.writeSubscriptions(it.readSubscriptions() + subscription) }
    }

    suspend fun delete(id: String) {
        store.edit { prefs ->
            prefs.writeSubscriptions(prefs.readSubscriptions().filterNot { it.id == id })
        }
        withContext(Dispatchers.IO) { nodeFile(id).delete() }
    }

    /** 重新下载节点列表；失败时保留原有节点。 */
    @Throws(SubscriptionException::class)
    suspend fun refresh(id: String) {
        val subscription = subscriptions.first().firstOrNull { it.id == id } ?: return
        val parsed = withContext(Dispatchers.IO) {
            parseProxyList(fetchSubscription(subscription.url), subscription.defaultType)
        }
        if (parsed.nodes.isEmpty()) throw SubscriptionException(SubscriptionError.NO_NODES)
        withContext(Dispatchers.IO) { writeNodes(id, parsed.nodes) }

        var stillExists = false
        store.edit { prefs ->
            val updated = prefs.readSubscriptions().map {
                if (it.id != id) return@map it
                stillExists = true
                it.copy(
                    updatedAt = System.currentTimeMillis(),
                    nodeCount = parsed.nodes.size,
                    skippedCount = parsed.skipped,
                )
            }
            prefs.writeSubscriptions(updated)
        }
        // 下载期间订阅可能已被删除
        if (!stillExists) withContext(Dispatchers.IO) { nodeFile(id).delete() }
    }

    /** 没有下载过或文件损坏时返回空列表。 */
    suspend fun nodes(id: String): List<ProxyNode> = withContext(Dispatchers.IO) {
        runCatching { json.decodeFromString<List<ProxyNode>>(nodeFile(id).readText()) }
            .getOrDefault(emptyList())
    }

    /** 先写临时文件再改名，中途退出也不会留下半份数据。 */
    private fun writeNodes(id: String, nodes: List<ProxyNode>) {
        nodeDirectory.mkdirs()
        val temporary = File(nodeDirectory, "$id.tmp")
        temporary.writeText(json.encodeToString(nodes))
        if (!temporary.renameTo(nodeFile(id))) throw IOException("无法保存节点列表")
    }

    private fun nodeFile(id: String) = File(nodeDirectory, "$id.json")

    private fun Preferences.readSubscriptions(): List<Subscription> =
        this[KEY_SUBSCRIPTIONS]
            ?.let { runCatching { json.decodeFromString<List<Subscription>>(it) }.getOrNull() }
            .orEmpty()

    private fun MutablePreferences.writeSubscriptions(
        subscriptions: List<Subscription>,
    ) {
        this[KEY_SUBSCRIPTIONS] = json.encodeToString(subscriptions)
    }

    private companion object {
        val KEY_SUBSCRIPTIONS = stringPreferencesKey("subscriptions")
    }
}
