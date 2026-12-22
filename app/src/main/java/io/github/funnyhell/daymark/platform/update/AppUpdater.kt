package io.github.funnyhell.daymark.platform.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.github.funnyhell.daymark.BuildConfig
import io.github.funnyhell.daymark.platform.notifications.Notifier
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface UpdateState {
    /** This build does not come from a GitHub Release (a local or branch build): it cannot be updated from there. */
    data object Unsupported : UpdateState
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(val release: AppRelease, val progress: Float?) : UpdateState

    /** The APK is downloaded and checked, but Android has not allowed Daymark to install apps yet. */
    data class NeedsPermission(val release: AppRelease) : UpdateState
    data class Installing(val release: AppRelease) : UpdateState
    data class Failed(val reason: UpdateException.Reason, val release: AppRelease?) : UpdateState
}

/**
 * Updates the app from the repository's GitHub Releases (the APK that release.yml publishes):
 * checks the latest release, downloads the APK, verifies it against the published SHA-256 and hands it to the
 * system installer. Android shows its own confirmation (unless Daymark installed the current version itself, then
 * Android 12+ may update without asking) and refuses an APK signed with another key, so a broken or foreign file
 * can never replace the app.
 */
class AppUpdater(
    private val context: Context,
    private val scope: CoroutineScope,
    private val notifier: Notifier,
    private val client: ReleaseClient = ReleaseClient(),
    private val repo: String = BuildConfig.UPDATE_REPO,
    private val currentCode: Int = BuildConfig.VERSION_CODE,
    private val supported: Boolean = BuildConfig.UPDATES_ENABLED,
) {
    private val prefs = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private var job: Job? = null

    private val _state = MutableStateFlow<UpdateState>(if (supported) UpdateState.Idle else UpdateState.Unsupported)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** True while the user follows an update (the dialog is shown); the notification and the settings button set it. */
    private val _dialog = MutableStateFlow(false)
    val dialog: StateFlow<Boolean> = _dialog.asStateFlow()

    private val _auto = MutableStateFlow(prefs.getBoolean(KEY_AUTO, true))

    /** Background checks (twice a day and when the app opens). The button in Settings works either way. */
    val auto: StateFlow<Boolean> = _auto.asStateFlow()
    val checkAutomatically: Boolean get() = _auto.value

    fun setCheckAutomatically(on: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO, on).apply()
        _auto.value = on
        if (on) UpdateCheckWorker.schedule(context) else UpdateCheckWorker.cancel(context)
    }

    /** Removes downloaded APKs that are installed by now (or older). */
    fun cleanUp() {
        apkDir().listFiles()?.forEach { f ->
            val code = f.name.removePrefix("daymark-").substringBefore('.').toIntOrNull()
            if (code == null || code <= currentCode) f.delete()
        }
    }

    /** Asks GitHub for the latest release. Without [force] it does nothing when the last check is recent. */
    suspend fun check(force: Boolean = false): AppRelease? = lock.withLock {
        if (!supported) return@withLock null
        val last = Instant.ofEpochMilli(prefs.getLong(KEY_LAST_CHECK, 0))
        if (!force && Duration.between(last, Instant.now()) < MIN_CHECK_INTERVAL) {
            return@withLock (_state.value as? UpdateState.Available)?.release
        }
        if (_state.value.isBusy()) return@withLock null
        _state.value = UpdateState.Checking
        try {
            val latest = withContext(Dispatchers.IO) { client.latest(repo) }
            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
            if (latest != null && latest.versionCode > currentCode) {
                _state.value = UpdateState.Available(latest)
                latest
            } else {
                _state.value = UpdateState.UpToDate
                null
            }
        } catch (e: CancellationException) {
            _state.value = UpdateState.Idle
            throw e
        } catch (e: UpdateException) {
            Log.w(TAG, "Update check failed: ${e.reason} ${e.message}")
            _state.value = UpdateState.Failed(e.reason, null)
            null
        }
    }

    /** For the background worker: notifies once per new version. */
    suspend fun checkAndNotify() {
        if (!supported || !checkAutomatically) return
        val release = check() ?: return
        if (prefs.getInt(KEY_NOTIFIED, 0) >= release.versionCode) return
        notifier.showUpdate(release.versionName)
        prefs.edit().putInt(KEY_NOTIFIED, release.versionCode).apply()
    }

    /** The update button and the notification: checks if needed, then downloads, verifies and installs. */
    fun startUpdate() {
        if (!supported) return
        _dialog.value = true
        if (job?.isActive == true) return
        job = scope.launch {
            val release = (_state.value as? UpdateState.Available)?.release
                ?: (_state.value as? UpdateState.Failed)?.release
                ?: (_state.value as? UpdateState.NeedsPermission)?.release
                ?: check(force = true)
                ?: return@launch
            download(release)
        }
    }

    /** Hides the dialog; a running download is stopped (the partial file is removed on the next attempt). */
    fun dismiss() {
        _dialog.value = false
        if (_state.value is UpdateState.Downloading) {
            job?.cancel()
            (_state.value as? UpdateState.Downloading)?.let { _state.value = UpdateState.Available(it.release) }
        }
    }

    private suspend fun download(release: AppRelease) {
        val file = apkFile(release)
        try {
            if (!file.exists()) {
                _state.value = UpdateState.Downloading(release, null)
                withContext(Dispatchers.IO) {
                    val sha = client.sha256(release)
                    apkDir().listFiles()?.forEach { it.delete() } // older downloads
                    client.download(release.apkUrl, sha, file) { p -> _state.value = UpdateState.Downloading(release, p) }
                }
            }
            withContext(Dispatchers.IO) { installNow(release) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            Log.w(TAG, "Update failed: ${e.reason} ${e.message}")
            _state.value = UpdateState.Failed(e.reason, release)
        }
    }

    /** Called again after the user allowed installing apps in the system settings. */
    fun install(release: AppRelease) {
        scope.launch(Dispatchers.IO) { installNow(release) }
    }

    /** Writes the checked APK into an installer session (off the main thread: the file is ~15 MB). */
    private fun installNow(release: AppRelease) {
        val file = apkFile(release)
        if (!file.exists()) {
            startUpdate()
            return
        }
        if (!canInstall()) {
            _state.value = UpdateState.NeedsPermission(release)
            return
        }
        _state.value = UpdateState.Installing(release)
        try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(file.length())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("daymark.apk", 0, file.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val callback = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName),
                    flags,
                )
                session.commit(callback.intentSender)
            }
        } catch (e: IOException) {
            Log.w(TAG, "Cannot hand the APK to the installer", e)
            _state.value = UpdateState.Failed(UpdateException.Reason.INSTALL, release)
        } catch (e: SecurityException) {
            Log.w(TAG, "Installer refused the session", e)
            _state.value = UpdateState.Failed(UpdateException.Reason.INSTALL, release)
        }
    }

    /** The installer's answer (see [InstallResultReceiver]). A success replaces this process, so it is not reported. */
    internal fun onInstallFailed(message: String?) {
        Log.w(TAG, "Install failed: $message")
        val release = (_state.value as? UpdateState.Installing)?.release
        _state.value = UpdateState.Failed(UpdateException.Reason.INSTALL, release)
        _dialog.value = true
    }

    /** The user closed Android's confirmation without installing. */
    internal fun onInstallCancelled() {
        (_state.value as? UpdateState.Installing)?.let { _state.value = UpdateState.Available(it.release) }
    }

    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** The system screen where the user allows Daymark to install apps. */
    fun permissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    private fun apkDir() = File(context.cacheDir, "updates")
    private fun apkFile(release: AppRelease) = File(apkDir(), "daymark-${release.versionCode}.apk")

    private fun UpdateState.isBusy() = this is UpdateState.Downloading || this is UpdateState.Installing || this is UpdateState.Checking

    companion object {
        private const val TAG = "AppUpdater"
        private const val KEY_LAST_CHECK = "last_check"
        private const val KEY_NOTIFIED = "notified_code"
        private const val KEY_AUTO = "check_automatically"
        private val MIN_CHECK_INTERVAL: Duration = Duration.ofHours(3)
    }
}
