package io.github.funnyhell.daymark.platform.cloud

import android.util.Log
import io.github.funnyhell.daymark.data.cloud.CloudAccountStore
import io.github.funnyhell.daymark.data.cloud.CloudCrypto
import io.github.funnyhell.daymark.data.cloud.CloudException
import io.github.funnyhell.daymark.data.cloud.CloudLink
import io.github.funnyhell.daymark.data.cloud.CloudLocal
import io.github.funnyhell.daymark.data.cloud.CloudSyncEngine
import io.github.funnyhell.daymark.data.cloud.CloudSyncMark
import io.github.funnyhell.daymark.data.cloud.CloudTransport
import io.github.funnyhell.daymark.data.sync.SyncRepository
import io.github.funnyhell.daymark.domain.common.TimeSource
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface CloudStatus {
    data object Idle : CloudStatus
    data object Working : CloudStatus
    data class Done(val changes: Int) : CloudStatus
    data class Failed(val reason: CloudException.Reason) : CloudStatus
}

/**
 * Keeps this device in step with the user's cloud account. A sync runs
 * - when the user asks for it,
 * - a little after the data changed on this device (several edits in a row become one sync),
 * - when the app comes to the foreground and the last sync is old,
 * - and every 30 minutes in the background ([CloudSyncWorker]); a round with nothing new on either side is one
 *   small "not modified" request (see [CloudSyncEngine]).
 * A failed automatic sync is not retried in a loop: the next trigger tries again and the screen shows the reason.
 */
class CloudSyncCoordinator(
    private val store: CloudAccountStore,
    private val transport: CloudTransport,
    repository: SyncRepository,
    private val time: TimeSource,
    private val scope: CoroutineScope,
    private val debounce: Duration = Duration.ofSeconds(20),
    private val staleAfter: Duration = Duration.ofMinutes(10),
) {
    private val engine = CloudSyncEngine(
        transport,
        object : CloudLocal {
            override suspend fun payload() = repository.payload()
            override suspend fun fingerprint() = repository.fingerprint()
            override suspend fun applyRemote(bytes: ByteArray) = repository.applyRemote(bytes)
        },
    )
    private val lock = Mutex()
    private var pending: Job? = null

    @Volatile
    private var syncing = false

    private val _status = MutableStateFlow<CloudStatus>(CloudStatus.Idle)
    val status: StateFlow<CloudStatus> = _status.asStateFlow()
    val state = store.state

    /** Creates a new account on [server] with a fresh encryption key, stores the link and runs the first sync. */
    suspend fun createAccount(serverInput: String) {
        val server = CloudLink.normalizeServer(serverInput)
            ?: throw CloudException(CloudException.Reason.INVALID_SERVER, "Not a usable server address")
        transport.info(server) // fails early with NOT_DAYMARK / NETWORK before an account is created
        val registration = transport.register(server)
        connect(CloudLink(server, registration.accountId, registration.token, CloudCrypto.newKey()))
    }

    /** Joins an existing account with the link shown on another device. */
    suspend fun join(linkText: String) {
        val link = CloudLink.parse(linkText)
            ?: throw CloudException(CloudException.Reason.INVALID_SERVER, "This is not a Daymark sync link")
        connect(link)
    }

    private suspend fun connect(link: CloudLink) {
        store.save(link)
        syncNow()
    }

    /** The text to show for adding another device, or null when not set up. */
    suspend fun linkText(): String? = store.current().link?.toText()

    /** Runs one sync now and reports the outcome in [status]. Does nothing when cloud sync is not set up. */
    suspend fun syncNow() = lock.withLock {
        val current = store.current()
        val link = current.link ?: return@withLock
        syncing = true
        _status.value = CloudStatus.Working
        try {
            val mark = current.lastRevision?.let { rev -> current.lastFingerprint?.let { CloudSyncMark(rev, it) } }
            val result = engine.sync(link, mark)
            store.markSuccess(time.now(), result.revision, result.fingerprint)
            _status.value = CloudStatus.Done(result.changes)
        } catch (e: CancellationException) {
            _status.value = CloudStatus.Idle
            throw e
        } catch (e: CloudException) {
            Log.w(TAG, "Cloud sync failed: ${e.reason} ${e.message}")
            store.markFailure(e.reason)
            _status.value = CloudStatus.Failed(e.reason)
        } catch (e: Exception) {
            Log.e(TAG, "Cloud sync failed", e)
            store.markFailure(CloudException.Reason.SERVER_ERROR)
            _status.value = CloudStatus.Failed(CloudException.Reason.SERVER_ERROR)
        } finally {
            syncing = false
        }
    }

    /** Called after every change of the local data; also fires for changes a sync itself makes, which are ignored. */
    fun onLocalChange() {
        if (syncing) return
        pending?.cancel()
        pending = scope.launch {
            val current = store.current()
            if (current.link == null || !current.autoSync) return@launch
            delay(debounce.toMillis())
            syncNow()
        }
    }

    fun onForeground() {
        scope.launch {
            val current = store.current()
            if (current.link == null || !current.autoSync) return@launch
            val last = current.lastSyncAt
            if (last == null || Duration.between(last, time.now()) > staleAfter || current.lastError != null) syncNow()
        }
    }

    /** For the background worker. Returns true when it ran. */
    suspend fun syncIfEnabled(): Boolean {
        val current = store.current()
        if (current.link == null || !current.autoSync) return false
        syncNow()
        return true
    }

    fun clearStatus() {
        if (_status.value !is CloudStatus.Working) _status.value = CloudStatus.Idle
    }

    suspend fun setAutoSync(enabled: Boolean) = store.setAutoSync(enabled)

    /** Forgets the account on this device; the data on the phone and in the cloud stay as they are. */
    suspend fun disconnect() {
        pending?.cancel()
        store.clear()
        _status.value = CloudStatus.Idle
    }

    /** Deletes the account and its data from the server, then forgets it here. The data on the phone stays. */
    suspend fun deleteCloudData() {
        val link = store.current().link ?: return
        transport.deleteAccount(link)
        disconnect()
    }

    private companion object {
        const val TAG = "CloudSync"
    }
}
