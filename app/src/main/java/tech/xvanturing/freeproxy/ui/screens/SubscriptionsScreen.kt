package tech.xvanturing.freeproxy.ui.screens

import android.text.format.DateUtils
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.data.SubscriptionError
import tech.xvanturing.freeproxy.data.guessDefaultType
import tech.xvanturing.freeproxy.data.model.ProxyType
import tech.xvanturing.freeproxy.data.model.Subscription
import tech.xvanturing.freeproxy.data.normalizeSubscriptionUrl
import tech.xvanturing.freeproxy.ui.SubscriptionUpdate
import tech.xvanturing.freeproxy.ui.SubscriptionsViewModel
import tech.xvanturing.freeproxy.ui.components.FreeProxyTextField
import tech.xvanturing.freeproxy.ui.components.ResponsiveContainer

/** 订阅列表：添加、更新、删除，点进去查看节点。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionsScreen(
    viewModel: SubscriptionsViewModel,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    // 转场淡出期间导航层会置为 false，避免“残影”FAB 响应点击
    fabEnabled: Boolean = true,
) {
    val subscriptions by viewModel.subscriptions.collectAsStateWithLifecycle()
    val updates by viewModel.updates.collectAsStateWithLifecycle()

    // 列表铺在悬浮按钮后面，方向键按“上”时系统找不到它，需要显式指定
    val listFocus = remember { FocusRequester() }
    var adding by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Subscription?>(null) }

    val listPadding = PaddingValues(
        start = 16.dp,
        end = 16.dp,
        top = 8.dp,
        bottom = contentPadding.calculateBottomPadding() + 88.dp,
    )

    ResponsiveContainer {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = { Text(stringResource(R.string.subscriptions_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    }
                },
            )
            Box(modifier = Modifier.fillMaxSize()) {
                val list = subscriptions
                when {
                    list == null -> Unit
                    list.isEmpty() -> EmptyHint(
                        title = stringResource(R.string.subscriptions_empty),
                        hint = stringResource(R.string.subscriptions_empty_hint),
                        modifier = Modifier.padding(listPadding),
                    )

                    else -> LazyColumn(
                        modifier = Modifier.focusRequester(listFocus).fillMaxSize(),
                        contentPadding = listPadding,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(list, key = { it.id }) { subscription ->
                            SubscriptionCard(
                                subscription = subscription,
                                update = updates[subscription.id],
                                onOpen = { onOpen(subscription.id) },
                                onUpdate = { viewModel.update(subscription.id) },
                                onDelete = { pendingDelete = subscription },
                            )
                        }
                    }
                }

                ExtendedFloatingActionButton(
                    onClick = { if (fabEnabled) adding = true },
                    icon = {
                        // 悬浮按钮的文字不会进入无障碍信息，说明要写在图标上
                        Icon(
                            Icons.Rounded.Add,
                            contentDescription = stringResource(R.string.subscription_add),
                        )
                    },
                    text = { Text(stringResource(R.string.subscription_add)) },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(
                            end = 16.dp,
                            bottom = contentPadding.calculateBottomPadding() + 16.dp,
                        )
                        .focusProperties { if (!list.isNullOrEmpty()) up = listFocus },
                )
            }
        }
    }

    if (adding) {
        AddSubscriptionDialog(
            onDismiss = { adding = false },
            onConfirm = { name, url, type ->
                viewModel.add(name, url, type)
                adding = false
            },
        )
    }

    pendingDelete?.let { subscription ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.subscription_delete_title)) },
            text = { Text(stringResource(R.string.subscription_delete_message, subscription.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.delete(subscription.id)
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
private fun SubscriptionCard(
    subscription: Subscription,
    update: SubscriptionUpdate?,
    onOpen: () -> Unit,
    onUpdate: () -> Unit,
    onDelete: () -> Unit,
) {
    // 方向键不会从卡片自动进入它内部的按钮，需要左右跳转
    val cardFocus = remember { FocusRequester() }
    val actionsFocus = remember { FocusRequester() }
    Card(
        onClick = onOpen,
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(cardFocus)
            .focusProperties { right = actionsFocus },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = subscription.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                SubscriptionStatus(subscription, update)
            }
            IconButton(
                // 更新期间不禁用：遥控器的焦点停在上面，禁用会让焦点丢失。重复点击由上层忽略
                onClick = onUpdate,
                modifier = Modifier
                    .focusRequester(actionsFocus)
                    .focusProperties { left = cardFocus },
            ) {
                if (update == SubscriptionUpdate.Running) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = LocalContentColor.current,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = stringResource(R.string.subscription_update),
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.delete))
            }
        }
    }
}

@Composable
private fun SubscriptionStatus(subscription: Subscription, update: SubscriptionUpdate?) {
    val style = MaterialTheme.typography.bodySmall
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    if (subscription.updatedAt > 0) {
        Text(
            text = pluralStringResource(
                R.plurals.subscription_nodes, subscription.nodeCount, subscription.nodeCount,
            ),
            style = style,
            color = muted,
        )
        if (subscription.skippedCount > 0) {
            Text(
                text = pluralStringResource(
                    R.plurals.subscription_skipped, subscription.skippedCount, subscription.skippedCount,
                ),
                style = style,
                color = muted,
            )
        }
    }
    when (update) {
        SubscriptionUpdate.Running ->
            Text(stringResource(R.string.subscription_updating), style = style, color = muted)

        is SubscriptionUpdate.Failed -> Text(
            text = stringResource(update.error.messageRes),
            style = style,
            color = MaterialTheme.colorScheme.error,
        )

        null -> Text(
            text = if (subscription.updatedAt > 0) {
                stringResource(
                    R.string.subscription_updated_at,
                    DateUtils.formatDateTime(
                        LocalContext.current,
                        subscription.updatedAt,
                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or
                            DateUtils.FORMAT_ABBREV_ALL,
                    ),
                )
            } else {
                stringResource(R.string.subscription_never_updated)
            },
            style = style,
            color = muted,
        )
    }
}

private val SubscriptionError.messageRes: Int
    get() = when (this) {
        SubscriptionError.NETWORK -> R.string.subscription_error_network
        SubscriptionError.BAD_STATUS -> R.string.subscription_error_status
        SubscriptionError.TOO_LARGE -> R.string.subscription_error_too_large
        SubscriptionError.NO_NODES -> R.string.subscription_error_no_nodes
    }

@Composable
private fun AddSubscriptionDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, url: String, defaultType: ProxyType) -> Unit,
) {
    var url by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    // 用户没有选过时，跟随地址推断
    var chosenType by rememberSaveable { mutableStateOf<ProxyType?>(null) }
    var showError by rememberSaveable { mutableStateOf(false) }
    val defaultType = chosenType ?: guessDefaultType(url)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.subscription_add)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FreeProxyTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        showError = false
                    },
                    label = { Text(stringResource(R.string.subscription_url)) },
                    supportingText = {
                        Text(
                            stringResource(
                                if (showError) {
                                    R.string.subscription_url_invalid
                                } else {
                                    R.string.subscription_url_hint
                                },
                            ),
                        )
                    },
                    isError = showError,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                FreeProxyTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.subscription_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column {
                    Text(
                        text = stringResource(R.string.subscription_default_type),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(ProxyType.SOCKS5 to "SOCKS5", ProxyType.HTTP to "HTTP").forEach { (type, label) ->
                            FilterChip(
                                selected = type == defaultType,
                                onClick = { chosenType = type },
                                label = { Text(label) },
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.subscription_risk),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val normalized = normalizeSubscriptionUrl(url)
                    if (normalized == null) showError = true else onConfirm(name, normalized, defaultType)
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** 列表为空时居中显示的说明。 */
@Composable
internal fun EmptyHint(title: String, hint: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            text = hint,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
