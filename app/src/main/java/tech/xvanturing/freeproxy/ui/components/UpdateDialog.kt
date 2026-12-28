package tech.xvanturing.freeproxy.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import tech.xvanturing.freeproxy.R
import tech.xvanturing.freeproxy.data.UpdateChecker

/** 新版本提示：只跳转到发布页，由用户自己决定是否下载。 */
@Composable
fun UpdateDialog(
    version: String,
    currentVersion: String,
    onIgnore: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.update_available_title, version)) },
        text = { Text(stringResource(R.string.update_available_text, currentVersion)) },
        confirmButton = {
            TextButton(
                onClick = {
                    openReleasesPage(context)
                    onDismiss()
                },
            ) { Text(stringResource(R.string.update_open_page)) }
        },
        dismissButton = {
            TextButton(onClick = onIgnore) { Text(stringResource(R.string.update_ignore)) }
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.update_later)) }
        },
    )
}

private fun openReleasesPage(context: Context) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, UpdateChecker.RELEASES_PAGE.toUri()))
    } catch (_: ActivityNotFoundException) {
        // 电视上常常没有浏览器；Toast 最多显示两行，因此给出较短的项目地址
        Toast.makeText(
            context,
            context.getString(R.string.update_no_browser, UpdateChecker.PROJECT_ADDRESS),
            Toast.LENGTH_LONG,
        ).show()
    }
}
