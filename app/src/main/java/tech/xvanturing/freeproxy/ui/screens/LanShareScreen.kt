package tech.xvanturing.freeproxy.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.ui.MainViewModel
import tech.xvanturing.freeproxy.ui.components.FreeProxyTextField
import tech.xvanturing.freeproxy.ui.components.ResponsiveContainer
import tech.xvanturing.freeproxy.ui.components.SettingRow
import tech.xvanturing.freeproxy.ui.components.SwitchRow
import tech.xvanturing.freeproxy.vpn.VpnStatus
import tech.xvanturing.freeproxy.vpn.share.LanAddresses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 局域网共享：把当前代理开放给同一网络下的其他设备。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanShareScreen(
    viewModel: MainViewModel,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val vpnState by viewModel.vpnState.collectAsStateWithLifecycle()
    var showPortDialog by remember { mutableStateOf(false) }
    var showAuthDialog by remember { mutableStateOf(false) }

    // 切换 Wi-Fi 或打开热点后地址会变，停留在本页时定期刷新
    val addresses by produceState(initialValue = emptyList<String>()) {
        while (true) {
            value = withContext(Dispatchers.IO) { LanAddresses.shareable() }
            delay(ADDRESS_REFRESH_MS)
        }
    }

    ResponsiveContainer {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = { Text(stringResource(R.string.lan_share_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    }
                },
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = contentPadding.calculateBottomPadding() + 24.dp),
            ) {
                SwitchRow(
                    title = stringResource(R.string.lan_share_enable),
                    subtitle = stringResource(R.string.lan_share_enable_desc),
                    checked = settings.lanShareEnabled,
                    onCheckedChange = viewModel::setLanShareEnabled,
                )
                SettingRow(
                    title = stringResource(R.string.lan_share_port),
                    subtitle = settings.lanSharePort.toString(),
                    onClick = { showPortDialog = true },
                )
                SettingRow(
                    title = stringResource(R.string.lan_share_auth),
                    subtitle = settings.lanShareUsername.ifEmpty {
                        stringResource(R.string.lan_share_auth_none)
                    },
                    onClick = { showAuthDialog = true },
                )
                if (settings.lanShareEnabled) {
                    SettingRow(
                        title = stringResource(R.string.lan_share_address),
                        subtitle = when {
                            vpnState.status != VpnStatus.CONNECTED ->
                                stringResource(R.string.lan_share_inactive)

                            addresses.isEmpty() -> stringResource(R.string.lan_share_no_address)
                            else -> addresses.joinToString("\n") { "$it:${settings.lanSharePort}" }
                        },
                    )
                    Text(
                        text = stringResource(R.string.lan_share_address_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }

    if (showPortDialog) {
        TextInputDialog(
            title = stringResource(R.string.lan_share_port),
            initial = settings.lanSharePort.toString(),
            keyboardType = KeyboardType.Number,
            onConfirm = { value ->
                // 1024 以下的端口普通应用无权监听
                value.trim().toIntOrNull()?.takeIf { it in 1024..65535 }
                    ?.let(viewModel::setLanSharePort)
                showPortDialog = false
            },
            onDismiss = { showPortDialog = false },
        )
    }

    if (showAuthDialog) {
        CredentialsDialog(
            initialUsername = settings.lanShareUsername,
            initialPassword = settings.lanSharePassword,
            onConfirm = { username, password ->
                viewModel.setLanShareCredentials(username, password)
                showAuthDialog = false
            },
            onDismiss = { showAuthDialog = false },
        )
    }
}

@Composable
private fun CredentialsDialog(
    initialUsername: String,
    initialPassword: String,
    onConfirm: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var username by remember { mutableStateOf(initialUsername) }
    var password by remember { mutableStateOf(initialPassword) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.lan_share_auth)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FreeProxyTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.profile_username)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 明文显示：这个密码就是要照着输入到另一台设备上的
                FreeProxyTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.profile_password)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.lan_share_auth_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(username.trim(), password) }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private const val ADDRESS_REFRESH_MS = 3_000L
