package neth.iecal.curbox.anti_stimulants

import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.utils.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.collectLatestFeatureSettings
import neth.iecal.curbox.services.featureScope
import neth.iecal.curbox.blockers.BaseBlocker
import neth.iecal.curbox.data.models.GrayscaleGroup
import neth.iecal.curbox.data.models.graysAt
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.GrayscaleControl
import neth.iecal.curbox.utils.getCurrentKeyboardPackageName
import java.util.Calendar

class GrayScaleFilter : BaseBlocker() {

    companion object {
        const val INTENT_ACTION_REFRESH_GRAYSCALE = "neth.iecal.curbox.refresh.grayscale"
        private const val SECOND_LOOK_MS = 500L
        private const val TARGET_EVENTS_MASK = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    }

    private lateinit var service: BaseBlockingService
    private val grayscaleControl = GrayscaleControl()
    private var ignoredGrayScalePackages: List<String> = listOf()
    private var lastPackageName: String? = null
    private var lastAppliedGrayscale = false
    @Volatile private var frontLookPending = false
    private var settingsJob: Job? = null
    private val scope = featureScope(Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var grayscaleGroups: List<GrayscaleGroup> = emptyList()

    fun doGrayscaleCheck(event: AccessibilityEvent?) {
        if (event == null || (event.eventType and TARGET_EVENTS_MASK) == 0) return

        val eventPackage = event.packageName?.toString() ?: return
        if (eventPackage == lastPackageName || isIgnored(eventPackage)) return
        // The other half of a split screen can send signals all the time, so a signal only asks to
        // look at the app in front. The second look is for a window that is still changing, and
        // for the signals skipped in between.
        if (frontLookPending) return
        frontLookPending = true
        scope.launch {
            followAppInFront()
            delay(SECOND_LOOK_MS)
            frontLookPending = false
            followAppInFront()
        }
    }

    /** Not on the main thread, because reading the window waits up to 5 seconds for an app that hangs. */
    @WorkerThread
    private fun followAppInFront() = containFeatureStep {
        val packageName = service.rootInActiveWindow?.packageName?.toString() ?: return@containFeatureStep
        handler.post {
            // The service can end while the window is read. Nothing would undo a color set after that.
            if (scope.isActive) containFeatureStep { switchTo(packageName) }
        }
    }

    private fun switchTo(packageName: String) {
        if (packageName == lastPackageName || isIgnored(packageName)) return
        lastPackageName = packageName
        applyGrayscale(packageName, shouldGrayscale(packageName))
    }

    private fun isIgnored(packageName: String): Boolean =
        packageName == "com.android.systemui" || packageName in ignoredGrayScalePackages

    private fun shouldGrayscale(packageName: String): Boolean {
        val now = Calendar.getInstance()
        val calDay = now.get(Calendar.DAY_OF_WEEK)
        // Monday=0, ..., Sunday=6 mapping (matches GrayscaleTimeSettingsFragment)
        val currentDay = if (calDay == Calendar.SUNDAY) 6 else calDay - 2
        val currentMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)

        return grayscaleGroups.any {
            it.isActive && it.packages.contains(packageName) && it.graysAt(currentDay, currentMinutes)
        }
    }

    private fun applyGrayscale(packageName: String, enable: Boolean) {
        lastAppliedGrayscale = enable
        if (enable) {
            AppLog.d("GrayScaleFilter", "Enabling monochrome for $packageName")
            grayscaleControl.enableGrayscale(service)
        } else {
            AppLog.d("GrayScaleFilter", "Disabling monochrome for $packageName")
            grayscaleControl.disableGrayscale(service)
        }
    }

    // Hours can start or end while the same app stays open, which sends no event for a new package.
    // Applying only a changed answer leaves alone what the user toggled by hand in between.
    private fun recheckLastPackage() {
        val packageName = lastPackageName ?: return
        val enable = shouldGrayscale(packageName)
        if (enable != lastAppliedGrayscale) applyGrayscale(packageName, enable)
    }

    fun setup(service: BaseBlockingService) {
        this.service = service
        ignoredGrayScalePackages = listOf(
            getCurrentKeyboardPackageName(service) ?: "com.google.android.inputmethod.latin",
            service.packageName,
            "com.google.android.apps.wellbeing"
        )
        
        settingsJob?.cancel()
        settingsJob = scope.launch {
            collectLatestFeatureSettings(service.dataStoreManager.settings) { settings ->
                grayscaleGroups = settings.grayscaleGroups
                AppLog.d("GrayScaleFilter", "Grayscale Groups loaded: $grayscaleGroups")
                
                // Force a check for the current package to apply changes immediately
                handler.post {
                    lastPackageName = null // Reset to force re-check
                    scope.launch { followAppInFront() }
                }
            }
        }
    }

    fun setupReceivers() {
        val filter = IntentFilter().apply {
            addAction(INTENT_ACTION_REFRESH_GRAYSCALE)
            // System clock ticks, because a handler timer stops counting in deep sleep
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(
            service,
            refreshReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun unregisterReceivers() {
        try {
            service.unregisterReceiver(refreshReceiver)
        } catch (e: Exception) {
            // Ignored
        }
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            containFeatureStep {
                if (intent == null) return
                when (intent.action) {
                    INTENT_ACTION_REFRESH_GRAYSCALE -> setup(service)
                    Intent.ACTION_TIME_TICK,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED -> {
                        // Moving between two still halves of a split screen may send no signal.
                        scope.launch { followAppInFront() }
                        recheckLastPackage()
                    }
                }
            }
        }
    }
}
