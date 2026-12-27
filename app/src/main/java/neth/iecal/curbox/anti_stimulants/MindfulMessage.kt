package neth.iecal.curbox.anti_stimulants

import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.utils.AppLog
import android.content.IntentFilter
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.collectLatestFeatureSettings
import neth.iecal.curbox.services.featureScope
import neth.iecal.curbox.data.models.MindfulMessageConfig
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.services.FrontApp
import neth.iecal.curbox.ui.overlay.MindfulMessageOverlayManager

class MindfulMessage {

    companion object {
        /**
         * must be provided packagename, duration to display and intent text
         */
        const val ADD_NEW_INTENT = "neth.iecal.curbox.ACTION_NEW_INTENT"
    }
    private lateinit var service: BaseBlockingService
    private lateinit var overlayManager: MindfulMessageOverlayManager
    private val scope = featureScope(Dispatchers.IO)
    private var settingsJob: Job? = null
    private var config = MindfulMessageConfig()
    private var currentPkg: String? = null

    private val activeIntents = mutableMapOf<String, Pair<String, Long>>()
    private val intentReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            containFeatureStep {
                if (intent.action == ADD_NEW_INTENT) {
                    val pkg = intent.getStringExtra("package_name") ?: return
                    val text = intent.getStringExtra("intent_text") ?: return
                    val duration = intent.getLongExtra("duration_ms", 0)
                    activeIntents[pkg] = Pair(text, System.currentTimeMillis() + duration)
                    AppLog.d("active intent", activeIntents.toString())
                }
            }
        }
    }

    fun setup(service: BaseBlockingService, frontApp: FrontApp) {
        this.service = service
        this.overlayManager = MindfulMessageOverlayManager(service)


        val filter = IntentFilter().apply {
            addAction(ADD_NEW_INTENT)
        }

        ContextCompat.registerReceiver(
            service,
            intentReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        settingsJob?.cancel()
        settingsJob = scope.launch {
            collectLatestFeatureSettings(service.dataStoreManager.settings) { settings ->
                config = settings.mindfulMessageConfig
            }
        }
        frontApp.follow(::showFor)
    }

    private fun showFor(pkg: String) {
        if (currentPkg == pkg) return

        activeIntents.entries.removeIf { System.currentTimeMillis() > it.value.second }

        val activeIntent = activeIntents[pkg]
        val shouldShowOverlay = activeIntent != null || (config.isActive && config.selectedApps.contains(pkg))

        if (shouldShowOverlay) {
            val displayConfig = if (activeIntent != null) {
                config.copy(messages = "Your Intent:\n${activeIntent.first}\n\nTime used today: {app_usage_today}")
            } else {
                config
            }

            if (pkg != currentPkg) {
                overlayManager.removeOverlay()
                currentPkg = pkg
            }
            if (Settings.canDrawOverlays(service) && !overlayManager.isOverlayVisible) {
                overlayManager.startDisplaying(pkg, displayConfig)
            }
        } else if (overlayManager.isOverlayVisible) {
            currentPkg = null
            overlayManager.removeOverlay()
        }
    }

    fun onDestroy() {
        settingsJob?.cancel()
        try {
            service.unregisterReceiver(intentReceiver)
        } catch(e: Exception) {}
        overlayManager.removeOverlay()
    }
}