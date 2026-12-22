package io.github.funnyhell.daymark.ui.sync

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.funnyhell.daymark.R
import io.github.funnyhell.daymark.data.cloud.CloudException
import io.github.funnyhell.daymark.data.cloud.CloudState
import io.github.funnyhell.daymark.platform.cloud.CloudStatus
import io.github.funnyhell.daymark.ui.common.AppCard
import io.github.funnyhell.daymark.ui.common.AppViewModel
import io.github.funnyhell.daymark.ui.common.ConfirmDialog
import io.github.funnyhell.daymark.ui.common.MessageEffect
import io.github.funnyhell.daymark.ui.common.SectionHeader
import io.github.funnyhell.daymark.ui.common.appViewModelFactory
import io.github.funnyhell.daymark.ui.format.Formats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@StringRes
internal fun cloudErrorText(reason: CloudException.Reason): Int = when (reason) {
    CloudException.Reason.NETWORK -> R.string.cloud_error_network
    CloudException.Reason.INVALID_SERVER -> R.string.cloud_error_invalid_server
    CloudException.Reason.NOT_DAYMARK -> R.string.cloud_error_not_daymark
    CloudException.Reason.UNAUTHORIZED -> R.string.cloud_error_unauthorized
    CloudException.Reason.REGISTRATION_DENIED -> R.string.cloud_error_registration
    CloudException.Reason.SERVER_FULL -> R.string.cloud_error_full
    CloudException.Reason.RATE_LIMITED -> R.string.cloud_error_rate
    CloudException.Reason.TOO_LARGE -> R.string.cloud_error_too_large
    CloudException.Reason.WRONG_KEY -> R.string.cloud_error_wrong_key
    CloudException.Reason.INVALID_DATA -> R.string.cloud_error_data
    CloudException.Reason.CONFLICT -> R.string.cloud_error_conflict
    CloudException.Reason.SERVER_ERROR -> R.string.cloud_error_server
}

class CloudSyncViewModel(application: Application) : AppViewModel(application) {
    private val cloud = container.cloud

    val state: StateFlow<CloudState?> = cloud.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val status: StateFlow<CloudStatus> = cloud.status
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Runs a setup step and reports a failure to the user instead of crashing. */
    private fun setup(block: suspend () -> Unit) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudException) {
                say(string(cloudErrorText(e.reason)))
            } catch (e: Exception) {
                say(string(R.string.error_generic, e.message ?: e.javaClass.simpleName))
            } finally {
                _busy.value = false
            }
        }
    }

    fun create(server: String, registrationKey: String) = setup { cloud.createAccount(server, registrationKey) }
    fun join(link: String) = setup { cloud.join(link) }
    fun syncNow() { viewModelScope.launch { cloud.syncNow() } }
    fun setAutoSync(on: Boolean) = launchSafely { cloud.setAutoSync(on) }
    fun disconnect() = launchSafely { cloud.disconnect() }
    fun deleteCloudData() = setup { cloud.deleteCloudData() }
    suspend fun linkText(): String? = cloud.linkText()
    fun dismissStatus() = cloud.clearStatus()

    companion object {
        val Factory = appViewModelFactory { app, _ -> CloudSyncViewModel(app) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudSyncScreen(onBack: () -> Unit, vm: CloudSyncViewModel = viewModel(factory = CloudSyncViewModel.Factory)) {
    val state by vm.state.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(vm.messages) { snackbar.showSnackbar(it.text) }
    // The status of an earlier visit (for example "Synced") must not greet the user on a fresh start.
    LaunchedEffect(Unit) { if (status is CloudStatus.Done || status is CloudStatus.Failed) vm.dismissStatus() }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cloud_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val current = state ?: return@Column
            if (current.link == null) SetupContent(busy, onCreate = vm::create, onJoin = vm::join)
            else ConnectedContent(current, status, busy, vm)
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
    )
}

@Composable
private fun SetupContent(busy: Boolean, onCreate: (server: String, registrationKey: String) -> Unit, onJoin: (link: String) -> Unit) {
    var server by remember { mutableStateOf("") }
    var registrationKey by remember { mutableStateOf("") }
    var link by remember { mutableStateOf("") }
    Hint(stringResource(R.string.cloud_intro))
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp))

    SectionHeader(stringResource(R.string.cloud_create))
    Hint(stringResource(R.string.cloud_create_hint))
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = server,
            onValueChange = { server = it.take(200) },
            label = { Text(stringResource(R.string.cloud_server)) },
            placeholder = { Text("sync.example.com") },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedTextField(
            value = registrationKey,
            onValueChange = { registrationKey = it.take(200) },
            label = { Text(stringResource(R.string.cloud_registration_key)) },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        Button(onClick = { onCreate(server, registrationKey) }, enabled = !busy && server.isNotBlank()) {
            Text(stringResource(R.string.cloud_create_button))
        }
    }

    SectionHeader(stringResource(R.string.cloud_join))
    Hint(stringResource(R.string.cloud_join_hint))
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = link,
            onValueChange = { link = it.take(1000) },
            label = { Text(stringResource(R.string.cloud_link)) },
            minLines = 2,
            maxLines = 4,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { onJoin(link) }, enabled = !busy && link.isNotBlank()) { Text(stringResource(R.string.cloud_join_button)) }
    }
}

@Composable
private fun ConnectedContent(current: CloudState, status: CloudStatus, busy: Boolean, vm: CloudSyncViewModel) {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var confirmDisconnect by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val link = current.link ?: return
    val working = status is CloudStatus.Working || busy

    // The server address only: the account id, token and key are never shown on screen.
    AppCard(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(link.server.substringAfter("://"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            when (status) {
                CloudStatus.Working -> {
                    Text(stringResource(R.string.cloud_working), style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                is CloudStatus.Done -> Text(
                    if (status.changes == 0) stringResource(R.string.sync_no_changes)
                    else pluralStringResource(R.plurals.sync_changes, status.changes, status.changes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                is CloudStatus.Failed -> Text(
                    stringResource(cloudErrorText(status.reason)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                CloudStatus.Idle -> current.lastError?.let {
                    Text(stringResource(cloudErrorText(it)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
            Text(
                current.lastSyncAt?.let { stringResource(R.string.sync_last, Formats.dateTime(context, it)) } ?: stringResource(R.string.sync_never),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = vm::syncNow, enabled = !working) { Text(stringResource(R.string.sync_now)) }
        }
    }
    Row(
        Modifier.fillMaxWidth().clickable { vm.setAutoSync(!current.autoSync) }.padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.sync_auto), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.cloud_auto_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = current.autoSync, onCheckedChange = vm::setAutoSync)
    }

    SectionHeader(stringResource(R.string.cloud_add_device))
    Hint(stringResource(R.string.cloud_add_device_hint))
    Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { scope.launch { vm.linkText()?.let { share(context, it) } } }) { Text(stringResource(R.string.cloud_share_link)) }
        OutlinedButton(onClick = { scope.launch { vm.linkText()?.let { copy(context, it) } } }) { Text(stringResource(R.string.cloud_copy_link)) }
    }

    SectionHeader(stringResource(R.string.cloud_manage))
    TextButton(onClick = { confirmDisconnect = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
        Text(stringResource(R.string.cloud_disconnect))
    }
    TextButton(onClick = { confirmDelete = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
        Text(stringResource(R.string.cloud_delete), color = MaterialTheme.colorScheme.error)
    }
    if (confirmDisconnect) {
        ConfirmDialog(
            title = stringResource(R.string.cloud_disconnect_title),
            text = stringResource(R.string.cloud_disconnect_body),
            confirmLabel = stringResource(R.string.cloud_disconnect),
            onConfirm = vm::disconnect,
            onDismiss = { confirmDisconnect = false },
        )
    }
    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.cloud_delete_title),
            text = stringResource(R.string.cloud_delete_body),
            confirmLabel = stringResource(R.string.cloud_delete),
            onConfirm = vm::deleteCloudData,
            onDismiss = { confirmDelete = false },
            destructive = true,
        )
    }
}

private fun share(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun copy(context: Context, text: String) {
    val clip = ClipData.newPlainText("Daymark", text)
    // Keeps the keyboard and the clipboard preview from showing the secret (Android 13+).
    clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
