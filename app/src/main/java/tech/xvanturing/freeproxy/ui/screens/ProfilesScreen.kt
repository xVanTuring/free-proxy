package tech.xvanturing.freeproxy.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.data.model.ProxyType
import tech.xvanturing.freeproxy.ui.MainViewModel
import tech.xvanturing.freeproxy.ui.ProfileTests
import tech.xvanturing.freeproxy.ui.components.ResponsiveContainer
import tech.xvanturing.freeproxy.ui.theme.ConnectedGreen
import tech.xvanturing.freeproxy.vpn.FreeProxyVpnService
import tech.xvanturing.freeproxy.vpn.proxy.ProxyTestResult

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesScreen(
    viewModel: MainViewModel,
    contentPadding: PaddingValues,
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
                if (profiles.isNotEmpty()) {
                    IconToggleButton(
                        checked = sortByLatency,
                        onCheckedChange = {
                            sortByLatency = it
                            // 列表默认会跟着原来的首项滚动，排序后要回到最前面
                            listState.requestScrollToItem(0)
                        },
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Sort,
                            contentDescription = stringResource(R.string.profile_sort_latency),
                        )
                    }
                    val testing = tests.batch != null
                    IconButton(
                        onClick = {
                            if (testing) viewModel.cancelProfileTests() else viewModel.testAllProfiles()
                        },
                    ) {
                        Icon(
                            if (testing) Icons.Rounded.Stop else Icons.Rounded.Speed,
                            contentDescription = stringResource(
                                if (testing) R.string.profile_test_stop else R.string.profile_test_all,
                            ),
                        )
                    }
                }
            },
        )
        tests.batch?.let { BatchTestProgress(it) }
        Box(modifier = Modifier.fillMaxSize()) {
            if (profiles.isEmpty()) {
                EmptyProfiles(modifier = Modifier.padding(listPadding))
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
private fun BatchTestProgress(progress: ProfileTests.BatchProgress) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.profile_test_progress, progress.completed, progress.total),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearProgressIndicator(
            progress = { progress.completed.toFloat() / progress.total },
            modifier = Modifier.fillMaxWidth(),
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

/** 显示上次测试结果，点按重新测试。 */
@Composable
private fun TestButton(
    testing: Boolean,
    result: ProxyTestResult?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 测试期间不禁用按钮：遥控器的焦点停在上面，禁用会让焦点丢失。重复点击由上层忽略
    TextButton(onClick = onClick, modifier = modifier) {
        if (testing) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                color = LocalContentColor.current,
                strokeWidth = 2.dp,
            )
            return@TextButton
        }
        Text(
            text = when (result) {
                is ProxyTestResult.Success ->
                    stringResource(R.string.profile_latency, result.elapsedMillis)
                is ProxyTestResult.Failure -> stringResource(R.string.profile_unavailable)
                null -> stringResource(R.string.profile_test_short)
            },
            color = when {
                result is ProxyTestResult.Failure -> MaterialTheme.colorScheme.error
                // 选中卡片的底色也是绿的，绿字会看不清
                selected -> MaterialTheme.colorScheme.onPrimaryContainer
                result is ProxyTestResult.Success -> ConnectedGreen
                else -> LocalContentColor.current
            },
            maxLines = 1,
        )
    }
}

/** 协议徽章：一眼区分各种协议，配色固定以免被动态取色冲淡。 */
@Composable
private fun ProtocolBadge(type: ProxyType) {
    val color = when (type) {
        ProxyType.SOCKS5 -> Color(0xFFD81B60)
        ProxyType.HTTP -> Color(0xFF1E88E5)
        ProxyType.HTTPS -> Color(0xFF00897B)
        ProxyType.HTTP2 -> Color(0xFF8E24AA)
    }
    Surface(
        color = color.copy(alpha = 0.18f),
        contentColor = color,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = if (type == ProxyType.HTTP) "HTTP" else type.displayName,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun EmptyProfiles(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.profiles_empty),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.profiles_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
