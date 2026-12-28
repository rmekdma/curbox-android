package neth.iecal.curbox.blockers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.FeatureFailures
import neth.iecal.curbox.services.collectLatestFeatureSettings
import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.services.featureScope
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.Constants
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.ReelBlocker
import neth.iecal.curbox.data.models.allowsReels
import neth.iecal.curbox.data.models.upgradeLegacyConfig
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.ui.activity.WarningActivity
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.TimeTools
import neth.iecal.curbox.utils.TimerNotification
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap

class ReelBlocker : BaseBlocker() {

    companion object {
        const val INTENT_ACTION_REFRESH_REEL_BLOCKER = "neth.iecal.curbox.refresh.reelblocker"
        const val INTENT_ACTION_REFRESH_REEL_BLOCKER_COOLDOWN =
            "neth.iecal.curbox.refresh.reelblocker.cooldown"
        // As long as the keyword blocker waits after Home.
        private const val HOME_SETTLE_MS = 1_300L


        private const val TARGET_EVENTS_MASK = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_FOCUSED

    }
    private lateinit var service : BaseBlockingService

    @Volatile private var reelBlockerConfig: ReelBlocker = ReelBlocker(isActive = false)
    private var currentDailyCount: Int = 0
    @Volatile private var currentCountDate: String? = null
    private var settingsJob: Job? = null
    private val scope = featureScope(Dispatchers.IO)
    private var countJob: Job? = null
    
    private val cooldownViewIdsList = ConcurrentHashMap<String, Long>()

    private lateinit var notificationManager: TimerNotification

    fun doViewBlockerCheck(
        event: AccessibilityEvent?,
        dynamicComparator: String?
    ){
        if (event == null || (event.eventType and TARGET_EVENTS_MASK) == 0) return
        if (dynamicComparator == null) return
        onReelOpen(event.packageName?.toString() ?: return)
    }

    /**
     * Blocks the short video open in [packageName] if it is not allowed now. The event worker and the
     * time tracker both call it, and two at once would go Back twice.
     */
    @Synchronized
    fun onReelOpen(packageName: String) {
        if (!reelBlockerConfig.isActive) return
        if (packageName in reelBlockerConfig.excludedPackages) return
        if (isCooldownActive(packageName) || areReelsAllowedNow()) return
        showWarningScreen(packageName)
    }

    private fun showWarningScreen(viewId: String) {
        if (!service.isDelayOver(3000)) return
        // Back goes to the focused app, so beside another app only Home closes the video.
        val frontPackage = service.rootInActiveWindow?.packageName?.toString()
        val isBeside = frontPackage != null && frontPackage != viewId
        if (isBeside) service.pressHome() else service.pressBack()

        if (reelBlockerConfig.warningScreenConfig.isWarningDialogHidden) return
        val dialogIntent = Intent(service, WarningActivity::class.java)
        dialogIntent.flags =
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        dialogIntent.putExtra("mode", Constants.WARNING_SCREEN_MODE_VIEW_BLOCKER)
        dialogIntent.putExtra("result_id", viewId)
        dialogIntent.putExtra(
            "warning_config",
            Gson().toJson(reelBlockerConfig.warningScreenConfig)
        )
        if (isBeside) {
            // Home must finish first, or it covers the block screen.
            Handler(Looper.getMainLooper()).postDelayed(
                { containFeatureStep { service.startActivity(dialogIntent) } },
                HOME_SETTLE_MS
            )
        } else {
            service.startActivity(dialogIntent)
        }
    }


    fun applyCooldown(viewId: String, endTime: Long) {
        notificationManager.startTimer(totalMillis = endTime - SystemClock.uptimeMillis(), timerId = viewId, title = service.getString(R.string.notification_remaining_usage_reels_lockdown))
        cooldownViewIdsList[viewId] = endTime
    }


    fun setupBlocker(service: BaseBlockingService) {
        this.service = service

        // A refresh keeps the same one. A replaced one would count down with nothing left to stop it.
        if (!::notificationManager.isInitialized) {
            notificationManager = TimerNotification(service)
        }

        settingsJob?.cancel()
        countJob?.cancel()

        settingsJob = scope.launch {
            collectLatestFeatureSettings(service.dataStoreManager.settings) { settings ->
                reelBlockerConfig = settings.reelBlockerConfig.upgradeLegacyConfig()
            }
        }

        launchCountFlow(TimeTools.getCurrentDate())
    }

    /**
     * Re-subscribes currentDailyCount to today's row. Room's flow only emits when the
     * queried row changes, so a subscription bound to yesterday's date never sees today's
     * writes — without this, yesterday's cap keeps blocking after midnight.
     */
    private fun ensureCountFlowForToday() {
        val today = TimeTools.getCurrentDate()
        if (today != currentCountDate) {
            currentDailyCount = 0
            launchCountFlow(today)
        }
    }

    private fun launchCountFlow(date: String) {
        countJob?.cancel()
        currentCountDate = date
        val db = AppDatabase.getInstance(service)
        countJob = scope.launch {
            containFeatureStep(report = {
                FeatureFailures.report(it)
                // The count would stay frozen until midnight, so the next check subscribes again.
                currentCountDate = null
            }) {
                db.reelStatsDao().getCountFlow(date).collectLatest { count ->
                    currentDailyCount = count ?: 0
                }
            }
        }
    }

    fun setupReceivers(){
        val filter = IntentFilter().apply {
            addAction(INTENT_ACTION_REFRESH_REEL_BLOCKER)
            addAction(INTENT_ACTION_REFRESH_REEL_BLOCKER_COOLDOWN)
        }
        ContextCompat.registerReceiver(
            service,
            refreshReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun removeReceivers(){
        service.unregisterReceiver(refreshReceiver)
        notificationManager.release()
        settingsJob?.cancel()
        countJob?.cancel()
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            containFeatureStep {
                if (intent == null) return
                when (intent.action) {
                    INTENT_ACTION_REFRESH_REEL_BLOCKER -> setupBlocker(service)

                    INTENT_ACTION_REFRESH_REEL_BLOCKER_COOLDOWN -> {
                        val interval = intent.getLongExtra(
                            "selected_time",
                            reelBlockerConfig.warningScreenConfig.timeInterval
                        )
                        val currentUptime = SystemClock.uptimeMillis()
                        val endTime = if (interval > Long.MAX_VALUE - currentUptime) {
                            Long.MAX_VALUE
                        } else {
                            currentUptime + interval
                        }
                        applyCooldown(
                            intent.getStringExtra("result_id") ?: "xxxxxxxxxxxxxx",
                            endTime
                        )
                    }
                }
            }
        }
    }

    private fun isCooldownActive(viewId: String): Boolean {
        val cooldownEnd = cooldownViewIdsList[viewId] ?: return false
        if (SystemClock.uptimeMillis() > cooldownEnd) {
            cooldownViewIdsList.remove(viewId)
            return false
        }
        return true
    }

    private fun getTodayReelUsageMillis(): Long = runBlocking {
        AppDatabase.getInstance(service).reelUsageStatsDao()
            .getForDate(TimeTools.getCurrentDate())
            .filter { it.packageName !in reelBlockerConfig.excludedPackages }
            .sumOf { it.totalTime }
    }

    private fun areReelsAllowedNow(): Boolean {
        val calendar = EnforcementClock.calendar()
        return reelBlockerConfig.config.allowsReels(
            dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK) - 1,
            minuteOfDay = TimeTools.convertToMinutesFromMidnight(
                calendar.get(Calendar.HOUR_OF_DAY),
                calendar.get(Calendar.MINUTE)
            ),
            usedMillisToday = ::getTodayReelUsageMillis,
            countToday = {
                ensureCountFlowForToday()
                currentDailyCount
            }
        )
    }

}
