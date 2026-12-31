package tech.xvanturing.freeproxy.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import tech.xvanturing.freeproxy.AppContainer
import tech.xvanturing.freeproxy.data.ProxyRepository
import tech.xvanturing.freeproxy.data.SubscriptionError
import tech.xvanturing.freeproxy.data.SubscriptionException
import tech.xvanturing.freeproxy.data.SubscriptionRepository
import tech.xvanturing.freeproxy.data.defaultSubscriptionName
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.data.model.ProxyType
import tech.xvanturing.freeproxy.data.model.Subscription
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

class SubscriptionsViewModel(
    private val repository: SubscriptionRepository,
    private val proxyRepository: ProxyRepository,
) : ViewModel() {

    /** null 表示仍在加载。 */
    val subscriptions: StateFlow<List<Subscription>?> = repository.subscriptions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _updates = MutableStateFlow<Map<String, SubscriptionUpdate>>(emptyMap())

    /** 正在更新或上次更新失败的订阅；成功后移除。 */
    val updates: StateFlow<Map<String, SubscriptionUpdate>> = _updates.asStateFlow()

    private val updateJobs = mutableMapOf<String, Job>()
    private val testRunners = mutableMapOf<String, ProfileTestRunner>()

    /** 添加后立即下载；[url] 须已校验。 */
    fun add(name: String, url: String, defaultType: ProxyType) {
        val subscription = Subscription(
            id = proxyRepository.newProfileId(),
            name = name.trim().ifEmpty { defaultSubscriptionName(url) },
            url = url,
            defaultType = defaultType,
        )
        viewModelScope.launch {
            repository.add(subscription)
            update(subscription.id)
        }
    }

    fun update(id: String) {
        if (updateJobs[id]?.isActive == true) return
        _updates.update { it + (id to SubscriptionUpdate.Running) }
        updateJobs[id] = viewModelScope.launch {
            try {
                repository.refresh(id)
                _updates.update { it - id }
            } catch (e: IOException) {
                val error = (e as? SubscriptionException)?.error ?: SubscriptionError.NETWORK
                _updates.update { it + (id to SubscriptionUpdate.Failed(error)) }
            }
        }
    }

    fun delete(id: String) {
        updateJobs.remove(id)?.cancel()
        testRunners.remove(id)?.cancelAll()
        _updates.update { it - id }
        viewModelScope.launch { repository.delete(id) }
    }

    /** 订阅的节点，更新后自动重新读取。 */
    fun nodes(id: String): Flow<List<ProxyProfile>> = subscriptions
        .filterNotNull()
        .map { list -> list.firstOrNull { it.id == id }?.updatedAt }
        .distinctUntilChanged()
        .map { repository.nodes(id).map { node -> node.toProfile() } }

    /** 每个订阅各有一份测试状态，离开页面后测试继续，回来仍能看到结果。 */
    fun testRunner(id: String): ProfileTestRunner =
        testRunners.getOrPut(id) { ProfileTestRunner(viewModelScope) }

    /** 把节点加入配置并选中；[onCommitted] 在落盘后触发，参数是配置 id。 */
    fun useNode(node: ProxyProfile, onCommitted: (String) -> Unit) {
        val endpoint = "${node.host}:${node.port}"
        val profile = node.copy(name = if (node.name.isEmpty()) endpoint else "${node.name} · $endpoint")
        viewModelScope.launch { onCommitted(proxyRepository.adoptProfile(profile)) }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                SubscriptionsViewModel(AppContainer.subscriptionRepository, AppContainer.proxyRepository)
            }
        }
    }
}

sealed interface SubscriptionUpdate {
    data object Running : SubscriptionUpdate
    data class Failed(val error: SubscriptionError) : SubscriptionUpdate
}
