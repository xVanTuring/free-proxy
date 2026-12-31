package tech.xvanturing.freeproxy.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.ui.MainViewModel
import tech.xvanturing.freeproxy.ui.components.BatchTestProgress
import tech.xvanturing.freeproxy.ui.components.ProtocolBadge
import tech.xvanturing.freeproxy.ui.components.ProxyTestActions
import tech.xvanturing.freeproxy.ui.components.ResponsiveContainer
import tech.xvanturing.freeproxy.ui.components.TestButton
import tech.xvanturing.freeproxy.vpn.FreeProxyVpnService
import tech.xvanturing.freeproxy.vpn.proxy.ProxyTestResult

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesScreen(
    viewModel: MainViewModel,
    contentPadding: PaddingValues,
    onOpenSubscriptions: () -> Unit,
    // 转场淡出期间导航层会置为 false，避免“残影”FAB 响应点击
    fabEnabled: Boolean = true,
) {
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val activeProfile by viewModel.activeProfile.collectAsStateWithLifecycle()
    val tests by viewModel.profileTests.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var sortByLatency by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    // 只在测试全部结束后重新排序，否则测试过程中卡片会不停跳动
    val orderedProfiles = remember(profiles, sortByLatency, tests.pending.isEmpty()) {
        if (sortByLatency) tests.sortByLatency(profiles) else profiles
    }

    // 列表铺在悬浮按钮后面，方向键按“上”时系统找不到它，需要显式指定
    val listFocus = remember { FocusRequester() }

    var editing by remember { mutableStateOf<ProxyProfile?>(null) }
    var pendingDelete by remember { mutableStateOf<ProxyProfile?>(null) }

    val listPadding = PaddingValues(
        start = 16.dp,
        end = 16.dp,
        top = 8.dp,
        bottom = contentPadding.calculateBottomPadding() + 88.dp,
    )

    ResponsiveContainer {
    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.profiles_title)) },
            actions = {
                IconButton(onClick = onOpenSubscriptions) {
                    Icon(
                        Icons.Rounded.CloudDownload,
                        contentDescription = stringResource(R.string.subscriptions_title),
                    )
                }
                if (profiles.isNotEmpty()) {
                    ProxyTestActions(
                        sortByLatency = sortByLatency,
                        onSortChange = {
                            sortByLatency = it
                            // 列表默认会跟着原来的首项滚动，排序后要回到最前面
                            listState.requestScrollToItem(0)
                        },
                        testing = tests.batch != null,
                        onTestAll = viewModel::testAllProfiles,
                        onStop = viewModel::cancelProfileTests,
                    )
                }
            },
        )
        tests.batch?.let { BatchTestProgress(it) }
        Box(modifier = Modifier.fillMaxSize()) {
            if (profiles.isEmpty()) {
                EmptyHint(
                    title = stringResource(R.string.profiles_empty),
                    hint = stringResource(R.string.profiles_empty_hint),
                    modifier = Modifier.padding(listPadding),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.focusRequester(listFocus).fillMaxSize(),
                    contentPadding = listPadding,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(orderedProfiles, key = { it.id }) { profile ->
                        ProfileCard(
                            profile = profile,
                            selected = profile.id == activeProfile?.id,
                            testing = profile.id in tests.pending,
                            testResult = tests.resultOf(profile),
                            onTest = { viewModel.testProfile(profile) },
                            onSelect = {
                                viewModel.selectProfile(profile.id) {
                                    // 落盘完成后再通知服务热切换；未激活时只改选中项
                                    val state = viewModel.vpnState.value
                                    if (state.isActive && state.profileId != profile.id) {
                                        FreeProxyVpnService.switchProfile(context, profile.id)
                                    }
                                }
                            },
                            onEdit = { editing = profile },
                            onDuplicate = { viewModel.duplicateProfile(profile) },
                            onDelete = { pendingDelete = profile },
                        )
                    }
                }
            }

            ExtendedFloatingActionButton(
                // 这版 M3 的 FAB 没有 enabled 参数，在 onClick 里挡掉转场残影的点击
                onClick = {
                    if (fabEnabled) {
                        editing = ProxyProfile(id = viewModel.newProfileId(), name = "")
                    }
                },
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.profile_add)) },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = 16.dp,
                        bottom = contentPadding.calculateBottomPadding() + 16.dp,
                    )
                    .focusProperties { if (profiles.isNotEmpty()) up = listFocus },
            )
        }
    }
    }

    editing?.let { profile ->
        ProfileEditorDialog(
            initial = profile,
            isNew = profiles.none { it.id == profile.id },
            onDismiss = { editing = null },
            onSave = {
                viewModel.saveProfile(it)
                editing = null
            },
        )
    }

    pendingDelete?.let { profile ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.profile_delete_title)) },
            text = { Text(stringResource(R.string.profile_delete_message, profile.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteProfile(profile.id)
                        pendingDelete = null
                    },
                ) {
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun ProfileCard(
    profile: ProxyProfile,
    selected: Boolean,
    testing: Boolean,
    testResult: ProxyTestResult?,
    onTest: () -> Unit,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    // 方向键不会从卡片自动进入它内部的按钮，遥控器要靠这里的左右跳转才能编辑和删除
    val cardFocus = remember { FocusRequester() }
    val actionsFocus = remember { FocusRequester() }
    Card(
        onClick = onSelect,
        colors = if (selected) {
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        } else {
            CardDefaults.cardColors()
        },
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(cardFocus)
            .focusProperties { right = actionsFocus },
    ) {
        // 窄屏（如 360dp 宽）下一行放不下 Radio + 三个操作按钮 + 地址，
        // 改为两行：首行放选择/名称/操作，次行缩进放地址、协议徽章与测试结果。
        Column(
            modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected, onClick = onSelect)
                Text(
                    text = profile.name.ifBlank { profile.host },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (selected) {
                    Spacer(Modifier.width(8.dp))
                    Badge { Text(stringResource(R.string.profile_in_use)) }
                }
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier
                        .focusRequester(actionsFocus)
                        .focusProperties { left = cardFocus },
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.profile_edit))
                }
                IconButton(onClick = onDuplicate) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.profile_duplicate),
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.delete))
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 48.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "${profile.host}:${profile.port}",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(8.dp))
                    ProtocolBadge(profile.type)
                }
                TestButton(
                    testing = testing,
                    result = testResult,
                    selected = selected,
                    onClick = onTest,
                    modifier = Modifier.focusProperties { left = cardFocus },
                )
            }
        }
    }
}
