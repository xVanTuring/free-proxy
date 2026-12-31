package tech.xvanturing.freeproxy.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.ui.MainViewModel
import tech.xvanturing.freeproxy.ui.SubscriptionsViewModel
import tech.xvanturing.freeproxy.ui.components.BatchTestProgress
import tech.xvanturing.freeproxy.ui.components.ProtocolBadge
import tech.xvanturing.freeproxy.ui.components.ProxyTestActions
import tech.xvanturing.freeproxy.ui.components.ResponsiveContainer
import tech.xvanturing.freeproxy.ui.components.TestButton
import tech.xvanturing.freeproxy.vpn.FreeProxyVpnService
import tech.xvanturing.freeproxy.vpn.proxy.ProxyTestResult

/** 一个订阅的节点：测试、排序，点“使用”加入配置并选中。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionNodesScreen(
    subscriptionId: String,
    viewModel: SubscriptionsViewModel,
    mainViewModel: MainViewModel,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val subscriptions by viewModel.subscriptions.collectAsStateWithLifecycle()
    val activeProfile by mainViewModel.activeProfile.collectAsStateWithLifecycle()
    // null 表示仍在读取
    val nodes: List<ProxyProfile>? by remember(subscriptionId) { viewModel.nodes(subscriptionId) }
        .collectAsStateWithLifecycle(initialValue = null)
    val runner = remember(subscriptionId) { viewModel.testRunner(subscriptionId) }
    val tests by runner.state.collectAsStateWithLifecycle()

    var sortByLatency by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    // 只在测试全部结束后重新排序，否则测试过程中列表会不停跳动
    val orderedNodes = remember(nodes, sortByLatency, tests.pending.isEmpty()) {
        nodes?.let { if (sortByLatency) tests.sortByLatency(it) else it }
    }

    val onUse: (ProxyProfile) -> Unit = { node ->
        viewModel.useNode(node) { profileId ->
            val state = mainViewModel.vpnState.value
            if (state.isActive) {
                // 切换完成后服务自己会提示
                if (state.profileId != profileId) FreeProxyVpnService.switchProfile(context, profileId)
            } else {
                Toast.makeText(
                    context,
                    context.getString(R.string.node_selected_toast, "${node.host}:${node.port}"),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    ResponsiveContainer {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Text(
                        text = subscriptions?.firstOrNull { it.id == subscriptionId }?.name.orEmpty(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    if (!nodes.isNullOrEmpty()) {
                        ProxyTestActions(
                            sortByLatency = sortByLatency,
                            onSortChange = {
                                sortByLatency = it
                                // 列表默认会跟着原来的首项滚动，排序后要回到最前面
                                listState.requestScrollToItem(0)
                            },
                            testing = tests.batch != null,
                            // 按显示顺序测试，先出结果的就是眼前这些
                            onTestAll = { runner.testAll(orderedNodes.orEmpty()) },
                            onStop = runner::cancelAll,
                        )
                    }
                },
            )
            tests.batch?.let { BatchTestProgress(it) }

            val listPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 24.dp,
            )
            when {
                orderedNodes == null -> Unit
                orderedNodes.isEmpty() -> EmptyHint(
                    title = stringResource(R.string.subscription_no_nodes),
                    hint = stringResource(R.string.subscription_no_nodes_hint),
                    modifier = Modifier.padding(listPadding),
                )

                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = listPadding,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(orderedNodes, key = { it.id }) { node ->
                        NodeCard(
                            node = node,
                            inUse = activeProfile?.hasSameEndpoint(node) == true,
                            testing = node.id in tests.pending,
                            testResult = tests.resultOf(node),
                            onTest = { runner.test(node) },
                            onUse = { onUse(node) },
                        )
                    }
                }
            }
        }
    }
}

/** 卡片本身不可点按，避免滑动长列表时误触而切换代理。 */
@Composable
private fun NodeCard(
    node: ProxyProfile,
    inUse: Boolean,
    testing: Boolean,
    testResult: ProxyTestResult?,
    onTest: () -> Unit,
    onUse: () -> Unit,
) {
    Card(
        colors = if (inUse) {
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        } else {
            CardDefaults.cardColors()
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "${node.host}:${node.port}",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ProtocolBadge(node.type)
                    Text(
                        text = node.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalContentColor.current.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TestButton(testing = testing, result = testResult, selected = inUse, onClick = onTest)
            TextButton(onClick = { if (!inUse) onUse() }) {
                Text(
                    text = stringResource(if (inUse) R.string.profile_in_use else R.string.node_use),
                    color = if (inUse) LocalContentColor.current else MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
