package io.github.funnyhell.daymark

import android.app.Activity
import android.app.Application
import android.os.Bundle
import io.github.funnyhell.daymark.platform.cloud.CloudSyncWorker
import io.github.funnyhell.daymark.platform.update.UpdateCheckWorker
import io.github.funnyhell.daymark.platform.work.MaintenanceWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DaymarkApplication : Application() {
    lateinit var container: AppContainer
        private set

    /** Process-wide scope for short work started by the app itself (not tied to a screen). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** True while an activity of the app is on screen (the installer's confirmation may then open directly). */
    @Volatile
    var visible = false
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this, appScope)
        container.notifier.createChannels()
        io.github.funnyhell.daymark.module.ModuleRegistry.all.forEach { it.onAppStart(this) }
        MaintenanceWorker.schedule(this)
        CloudSyncWorker.schedule(this)
        container.updater.cleanUp()
        if (container.updater.checkAutomatically) UpdateCheckWorker.schedule(this) else UpdateCheckWorker.cancel(this)
        appScope.launch { container.reminders.runCheck() }
        registerActivityLifecycleCallbacks(ForegroundTracker { visible ->
            this.visible = visible
            if (visible && container.updater.checkAutomatically) appScope.launch { container.updater.check() }
            if (visible) container.syncCoordinator.onForeground() else container.syncCoordinator.onBackground()
            if (visible) container.cloud.onForeground()
            if (visible) {
                appScope.launch {
                    val settings = container.settings.current()
                    io.github.funnyhell.daymark.module.ModuleRegistry.enabled(settings).forEach { module ->
                        runCatching { module.onForeground(this@DaymarkApplication) }
                            .onFailure { android.util.Log.w("Daymark", "Module ${module.id} failed on foreground", it) }
                    }
                }
            }
        })
    }

    /** Reports when the first activity starts and when the last one stops (the app is visible or not). */
    private class ForegroundTracker(private val onChange: (Boolean) -> Unit) : ActivityLifecycleCallbacks {
        private var started = 0

        override fun onActivityStarted(activity: Activity) {
            if (started++ == 0) onChange(true)
        }

        override fun onActivityStopped(activity: Activity) {
            if (--started == 0) onChange(false)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}

val android.content.Context.container: AppContainer
    get() = (applicationContext as DaymarkApplication).container
