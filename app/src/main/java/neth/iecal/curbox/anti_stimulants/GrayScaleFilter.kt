package neth.iecal.curbox.anti_stimulants

import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.utils.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.collectLatestFeatureSettings
import neth.iecal.curbox.services.featureScope
import neth.iecal.curbox.blockers.BaseBlocker
import neth.iecal.curbox.data.models.GrayscaleGroup
import neth.iecal.curbox.data.models.graysAt
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.services.FrontApp
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.GrayscaleControl
import java.util.Calendar

class GrayScaleFilter : BaseBlocker() {

    companion object {
        const val INTENT_ACTION_REFRESH_GRAYSCALE = "neth.iecal.curbox.refresh.grayscale"
    }

    private lateinit var service: BaseBlockingService
    private lateinit var frontApp: FrontApp
    private val grayscaleControl = GrayscaleControl()
    private var lastPackageName: String? = null
    private var lastAppliedGrayscale = false
    private var settingsJob: Job? = null
    private val scope = featureScope(Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var grayscaleGroups: List<GrayscaleGroup> = emptyList()

    private fun switchTo(packageName: String) {
        if (packageName == lastPackageName) return
        lastPackageName = packageName
        applyGrayscale(packageName, shouldGrayscale(packageName))
    }

    private fun shouldGrayscale(packageName: String): Boolean {
        val now = EnforcementClock.calendar()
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

    fun setup(service: BaseBlockingService, frontApp: FrontApp) {
        this.service = service
        this.frontApp = frontApp

        settingsJob?.cancel()
        settingsJob = scope.launch {
            collectLatestFeatureSettings(service.dataStoreManager.settings) { settings ->
                grayscaleGroups = settings.grayscaleGroups
                AppLog.d("GrayScaleFilter", "Grayscale Groups loaded: $grayscaleGroups")
                
                // Force a check for the current package to apply changes immediately
                handler.post {
                    lastPackageName = null // Reset to force re-check
                    frontApp.look()
                }
            }
        }
    }

    fun setupReceivers() {
        frontApp.follow(::switchTo)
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
                    INTENT_ACTION_REFRESH_GRAYSCALE -> setup(service, frontApp)
                    Intent.ACTION_TIME_TICK,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED -> {
                        // Moving between two still halves of a split screen may send no signal.
                        frontApp.look()
                        recheckLastPackage()
                    }
                }
            }
        }
    }
}
