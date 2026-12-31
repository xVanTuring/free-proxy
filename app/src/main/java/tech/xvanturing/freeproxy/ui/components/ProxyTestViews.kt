package tech.xvanturing.freeproxy.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.data.model.ProxyType
import tech.xvanturing.freeproxy.ui.ProfileTests
import tech.xvanturing.freeproxy.ui.theme.ConnectedGreen
import tech.xvanturing.freeproxy.vpn.proxy.ProxyTestResult

/** 标题栏上的“按延迟排序”与“全部测试 / 停止”按钮。 */
@Composable
fun ProxyTestActions(
    sortByLatency: Boolean,
    onSortChange: (Boolean) -> Unit,
    testing: Boolean,
    onTestAll: () -> Unit,
    onStop: () -> Unit,
) {
    IconToggleButton(checked = sortByLatency, onCheckedChange = onSortChange) {
        Icon(
            Icons.AutoMirrored.Rounded.Sort,
            contentDescription = stringResource(R.string.profile_sort_latency),
        )
    }
    IconButton(onClick = if (testing) onStop else onTestAll) {
        Icon(
            if (testing) Icons.Rounded.Stop else Icons.Rounded.Speed,
            contentDescription = stringResource(
                if (testing) R.string.profile_test_stop else R.string.profile_test_all,
            ),
        )
    }
}

/** 批量测试的进度。 */
@Composable
fun BatchTestProgress(progress: ProfileTests.BatchProgress) {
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

/** 显示上次测试结果，点按重新测试。 */
@Composable
fun TestButton(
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
fun ProtocolBadge(type: ProxyType) {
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
