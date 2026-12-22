package io.github.funnyhell.daymark

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.funnyhell.daymark.data.repo.Settings
import io.github.funnyhell.daymark.data.repo.ThemeMode
import io.github.funnyhell.daymark.ui.DaymarkRoot
import io.github.funnyhell.daymark.ui.theme.DaymarkTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as DaymarkApplication).container
        handleIntent(intent)
        setContent {
            val settings by container.settings.settings.collectAsStateWithLifecycle<Settings?>(initialValue = null)
            val s = settings
            DaymarkTheme(themeMode = s?.themeMode ?: ThemeMode.SYSTEM, dynamicColor = s?.dynamicColor ?: true) {
                if (s != null) DaymarkRoot(onboardingDone = s.onboardingDone)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** The update notification opens the app with [ACTION_UPDATE]: start the download right away. */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != ACTION_UPDATE) return
        intent.action = null // a recreated activity must not start it again
        val container = (application as DaymarkApplication).container
        container.notifier.cancelUpdate()
        container.updater.startUpdate()
    }

    companion object {
        const val ACTION_UPDATE = "io.github.funnyhell.daymark.action.UPDATE"
    }
}
