package io.github.funnyhell.daymark.ui.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.funnyhell.daymark.R
import io.github.funnyhell.daymark.container
import io.github.funnyhell.daymark.platform.update.UpdateException
import io.github.funnyhell.daymark.platform.update.UpdateState

/** One line that describes the update state, for the settings row and the dialog. */
@Composable
fun updateStatusText(state: UpdateState): String = when (state) {
    UpdateState.Unsupported -> stringResource(R.string.update_unsupported)
    UpdateState.Idle -> stringResource(R.string.update_idle)
    UpdateState.Checking -> stringResource(R.string.update_checking)
    UpdateState.UpToDate -> stringResource(R.string.update_up_to_date)
    is UpdateState.Available -> stringResource(R.string.update_available, state.release.versionName)
    is UpdateState.Downloading -> state.progress?.let { stringResource(R.string.update_downloading_percent, (it * 100).toInt()) }
        ?: stringResource(R.string.update_downloading)
    is UpdateState.NeedsPermission -> stringResource(R.string.update_needs_permission)
    is UpdateState.Installing -> stringResource(R.string.update_installing)
    is UpdateState.Failed -> stringResource(
        when (state.reason) {
            UpdateException.Reason.NETWORK -> R.string.update_error_network
            UpdateException.Reason.BAD_RELEASE -> R.string.update_error_release
            UpdateException.Reason.CHECKSUM -> R.string.update_error_checksum
            UpdateException.Reason.STORAGE -> R.string.update_error_storage
            UpdateException.Reason.INSTALL -> R.string.update_error_install
        },
    )
}

/**
 * Shown above every screen while the user follows an update (from the notification or the settings button):
 * progress of the download, the permission step, errors with a retry.
 */
@Composable
fun UpdateDialog() {
    val context = LocalContext.current
    val updater = context.container.updater
    val visible by updater.dialog.collectAsStateWithLifecycle()
    val state by updater.state.collectAsStateWithLifecycle()
    if (!visible) return
    // Back from the system screen "install unknown apps": continue at once if the user allowed it.
    var allowed by remember { mutableStateOf(updater.canInstall()) }
    LifecycleResumeEffect(Unit) {
        allowed = updater.canInstall()
        (updater.state.value as? UpdateState.NeedsPermission)?.let { if (allowed) updater.install(it.release) }
        onPauseOrDispose { }
    }
    val release = when (val s = state) {
        is UpdateState.Available -> s.release
        is UpdateState.Downloading -> s.release
        is UpdateState.NeedsPermission -> s.release
        is UpdateState.Installing -> s.release
        is UpdateState.Failed -> s.release
        else -> null
    }
    AlertDialog(
        onDismissRequest = { updater.dismiss() },
        title = {
            Text(release?.let { stringResource(R.string.update_dialog_title, it.versionName) } ?: stringResource(R.string.update_dialog_title_plain))
        },
        text = {
            Column {
                Text(updateStatusText(state), style = MaterialTheme.typography.bodyMedium)
                when (val s = state) {
                    is UpdateState.Downloading -> {
                        val p = s.progress
                        if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                        else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                    }
                    UpdateState.Checking, is UpdateState.Installing -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                    is UpdateState.NeedsPermission -> Text(
                        stringResource(R.string.update_permission_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    else -> Unit
                }
            }
        },
        confirmButton = {
            when (val s = state) {
                is UpdateState.Available, is UpdateState.Failed -> TextButton(onClick = { updater.startUpdate() }) {
                    Text(stringResource(if (s is UpdateState.Failed) R.string.update_retry else R.string.update_now))
                }
                is UpdateState.NeedsPermission -> {
                    if (allowed) {
                        TextButton(onClick = { updater.install(s.release) }) { Text(stringResource(R.string.update_install)) }
                    } else {
                        TextButton(onClick = { context.startActivity(updater.permissionIntent()) }) { Text(stringResource(R.string.update_allow)) }
                    }
                }
                else -> Unit
            }
        },
        dismissButton = {
            TextButton(onClick = { updater.dismiss() }) {
                Text(stringResource(if (state is UpdateState.Downloading) R.string.update_cancel else R.string.update_close))
            }
        },
    )
}
