package io.github.funnyhell.daymark.data.cloud

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** The cloud account of this device: null [link] means cloud sync is not set up. */
class CloudState(
    val link: CloudLink?,
    val autoSync: Boolean,
    val lastSyncAt: Instant?,
    val lastRevision: Long?,
    val lastError: CloudException.Reason?,
    /** The local data's fingerprint after the last successful sync (see [CloudSyncEngine]). */
    val lastFingerprint: String? = null,
)

private val Context.cloudStore: DataStore<Preferences> by preferencesDataStore(name = "cloud_sync")

/**
 * Where the link (including the secret token and encryption key) is kept. It lives only in the app's private
 * storage: Android backup of app data is off (see AndroidManifest), so it does not leave the phone by itself.
 */
class CloudAccountStore(private val context: Context) {
    private object Keys {
        val server = stringPreferencesKey("server")
        val accountId = stringPreferencesKey("account_id")
        val token = stringPreferencesKey("token")
        val key = stringPreferencesKey("key")
        val autoSync = booleanPreferencesKey("auto_sync")
        val lastSyncAt = longPreferencesKey("last_sync_at")
        val lastRevision = longPreferencesKey("last_revision")
        val lastError = stringPreferencesKey("last_error")
        val lastFingerprint = stringPreferencesKey("last_fingerprint")
    }

    val state: Flow<CloudState> = context.cloudStore.data.map { read(it) }

    suspend fun current(): CloudState = state.first()

    suspend fun save(link: CloudLink) {
        context.cloudStore.edit { p ->
            p[Keys.server] = link.server
            p[Keys.accountId] = link.accountId
            p[Keys.token] = link.token
            p[Keys.key] = Base64.encodeToString(link.key, Base64.NO_WRAP)
            p[Keys.autoSync] = p[Keys.autoSync] ?: true
            p.remove(Keys.lastSyncAt)
            p.remove(Keys.lastRevision)
            p.remove(Keys.lastError)
            p.remove(Keys.lastFingerprint)
        }
    }

    suspend fun setAutoSync(enabled: Boolean) {
        context.cloudStore.edit { it[Keys.autoSync] = enabled }
    }

    suspend fun markSuccess(at: Instant, revision: Long, fingerprint: String) {
        context.cloudStore.edit {
            it[Keys.lastSyncAt] = at.toEpochMilli()
            it[Keys.lastRevision] = revision
            it[Keys.lastFingerprint] = fingerprint
            it.remove(Keys.lastError)
        }
    }

    suspend fun markFailure(reason: CloudException.Reason) {
        context.cloudStore.edit { it[Keys.lastError] = reason.name }
    }

    /** Forgets the account on this device only. */
    suspend fun clear() {
        context.cloudStore.edit { it.clear() }
    }

    private fun read(p: Preferences): CloudState {
        val link = runCatching {
            CloudLink(
                p[Keys.server] ?: return@runCatching null,
                p[Keys.accountId] ?: return@runCatching null,
                p[Keys.token] ?: return@runCatching null,
                Base64.decode(p[Keys.key] ?: return@runCatching null, Base64.NO_WRAP),
            )
        }.getOrNull()
        return CloudState(
            link = link,
            autoSync = p[Keys.autoSync] ?: true,
            lastSyncAt = p[Keys.lastSyncAt]?.let(Instant::ofEpochMilli),
            lastRevision = p[Keys.lastRevision],
            lastError = p[Keys.lastError]?.let { name -> CloudException.Reason.entries.firstOrNull { it.name == name } },
            lastFingerprint = p[Keys.lastFingerprint],
        )
    }
}
