package tech.xvanturing.freeproxy.ui

import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.vpn.proxy.ProxyTestResult
import tech.xvanturing.freeproxy.vpn.proxy.ProxyTester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 配置列表的连通性测试状态。只留在内存里：可用性随时会变，存下来反而误导。 */
data class ProfileTests(
    private val outcomes: Map<String, Outcome> = emptyMap(),
    /** 正在测试或排队等待的配置 id。 */
    val pending: Set<String> = emptySet(),
    /** 批量测试的进度；没有在批量测试时为空。 */
    val batch: BatchProgress? = null,
) {
    /** 连同测试时的配置一起记下：配置改过之后，旧结果就不再适用。 */
    data class Outcome(val profile: ProxyProfile, val result: ProxyTestResult)

    data class BatchProgress(val completed: Int, val total: Int)

    fun resultOf(profile: ProxyProfile): ProxyTestResult? =
        outcomes[profile.id]?.takeIf { it.profile == profile }?.result

    /** 可用的按延迟从低到高，其次是没测过的，不可用的排最后；同类保持原有顺序。 */
    fun sortByLatency(profiles: List<ProxyProfile>): List<ProxyProfile> =
        profiles.sortedBy { profile ->
            when (val result = resultOf(profile)) {
                is ProxyTestResult.Success -> result.elapsedMillis
                null -> Long.MAX_VALUE - 1
                is ProxyTestResult.Failure -> Long.MAX_VALUE
            }
        }

    internal fun started(ids: Collection<String>) = copy(pending = pending + ids)

    internal fun finished(profile: ProxyProfile, result: ProxyTestResult) = copy(
        outcomes = outcomes + (profile.id to Outcome(profile, result)),
        pending = pending - profile.id,
    )
}

/** 执行配置列表里的单条与批量测试。所有方法都只能在 [scope] 所在的主线程调用。 */
class ProfileTestRunner(private val scope: CoroutineScope) {

    private val _state = MutableStateFlow(ProfileTests())
    val state = _state.asStateFlow()

    private var batchJob: Job? = null
    private var batchIds: Set<String> = emptySet()

    fun test(profile: ProxyProfile) {
        if (profile.id in _state.value.pending) return
        _state.update { it.started(listOf(profile.id)) }
        scope.launch {
            val result = ProxyTester.test(profile)
            _state.update { it.finished(profile, result) }
        }
    }

    fun testAll(profiles: List<ProxyProfile>) {
        if (_state.value.batch != null) return
        // 正在单独测试的不重复测
        val targets = profiles.filterNot { it.id in _state.value.pending }
        if (targets.isEmpty()) return
        batchIds = targets.mapTo(mutableSetOf()) { it.id }
        _state.update {
            it.started(batchIds).copy(batch = ProfileTests.BatchProgress(0, targets.size))
        }
        batchJob = scope.launch {
            ProxyTester.testAll(targets) { profile, result ->
                _state.update {
                    it.finished(profile, result).copy(
                        batch = it.batch?.copy(completed = it.batch.completed + 1),
                    )
                }
            }
            _state.update { it.copy(batch = null) }
        }
    }

    /** 停止批量测试，已经得出的结果保留。 */
    fun cancelAll() {
        if (_state.value.batch == null) return
        batchJob?.cancel()
        _state.update { it.copy(pending = it.pending - batchIds, batch = null) }
    }
}
