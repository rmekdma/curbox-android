package neth.iecal.curbox.blockers

import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.utils.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.collectLatestFeatureSettings
import neth.iecal.curbox.services.featureScope
import kotlinx.coroutines.withContext
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.FocusBlockMode
import neth.iecal.curbox.data.models.ManualFocusGroup
import neth.iecal.curbox.hardcoded.URL_BAR_ID_LIST
import neth.iecal.curbox.services.AppBlockerService
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.AppSuspendHelper
import neth.iecal.curbox.utils.DndRequest
import neth.iecal.curbox.utils.TimerNotification
import neth.iecal.curbox.utils.getCurrentKeyboardPackageName
import neth.iecal.curbox.utils.getDefaultLauncherPackageName
import neth.iecal.curbox.utils.getHomePackageNames

private const val APP_ON_SCREEN_EVENTS =
    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

/**
 * True when an event of [packageName] shows an app that [group] blocks, so it must be sent Home.
 *
 * It keeps no memory of earlier events. After Home the service drops every event for a second, so a
 * remembered app would stay "already handled" when the user opens it again in that time.
 */
internal fun focusModeSendsHome(
    group: ManualFocusGroup,
    homePackages: Set<String>,
    packageName: String,
    eventType: Int
): Boolean {
    // Other events, such as a notification, can come from an app that is not on screen.
    if ((eventType and APP_ON_SCREEN_EVENTS) == 0) return false
    // Home leads here, so sending it Home again would repeat until focus mode ends.
    if (packageName in homePackages) return false
    val selected = packageName in group.packages
    return when (group.blockMode) {
        FocusBlockMode.BLOCK_SELECTED -> selected
        FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED -> !selected
    }
}

class FocusModeBlocker : BaseBlocker() {

    private data class ManualFocusModeData(
        val focusGroupData: ManualFocusGroup,
        val endTimeInMillis: Long
    )

    companion object {
        const val INTENT_ACTION_REFRESH_FOCUS_MODE = "neth.iecal.curbox.refresh.focus_mode"
        const val INTENT_ACTION_UNSUSPEND_ALL = "neth.iecal.curbox.unsuspend_all_apps"
        private const val HOME_GATE_MS = 1000
    }

    @Volatile private var focusModeData: ManualFocusModeData? = null
    private var lastBlockTime = 0L
    private var lastWebsiteCheckTime = 0L
    private lateinit var service: AppBlockerService
    private lateinit var notificationManager: TimerNotification
    private val keywordBlocker = KeywordBlocker()
    private var focusKeywordsPatterns = Pair(emptyList<Regex>(), emptyList<String>())

    @Volatile private var essentialPackages: Set<String> = emptySet()
    @Volatile private var homePackages: Set<String> = emptySet()

    @Volatile private var currentlySuspendedPackages = setOf<String>()

    private val dndRequest = DndRequest { service.syncDndState() }

    // Tracks the active settings-watching coroutine so it can be cancelled on re-setup
    private var settingsJob: kotlinx.coroutines.Job? = null
    private val scope = featureScope(Dispatchers.IO)

    @Synchronized
    private fun updateSuspendedPackages(serviceContext: Context) {
        val newSuspendedPackages = mutableSetOf<String>()
        var shouldDndBeOn = false
        focusModeData?.focusGroupData?.let { group ->
            if (group.autoTurnOnDnd) shouldDndBeOn = true
            newSuspendedPackages.addAll(
                AppSuspendHelper.getPackagesToSuspend(serviceContext, group.blockMode, group.packages, essentialPackages)
            )
        }

        val toSuspend = newSuspendedPackages - currentlySuspendedPackages
        val toUnsuspend = currentlySuspendedPackages - newSuspendedPackages

        if (toSuspend.isNotEmpty()) {
            AppSuspendHelper.suspendApps(toSuspend.toList())
        }
        if (toUnsuspend.isNotEmpty()) {
            AppSuspendHelper.unsuspendApps(toUnsuspend.toList())
        }

        currentlySuspendedPackages = newSuspendedPackages
        
        dndRequest.set(shouldDndBeOn)
    }

    fun isDndRequested(): Boolean = dndRequest.isOn

    private fun turnOffFocusMode() {
        val groupId = focusModeData?.focusGroupData?.groupId
        focusModeData = null
        scope.launch {
            if (!service.dataStoreManager.setManualFocusStateToInactive()) {
                // A locked session replaced the one held here. The settings may not change again,
                // so the collector alone would not bring its blocking back.
                applySettings(service.dataStoreManager.settings.first())
                return@launch
            }
            if (groupId != null) {
                val db = neth.iecal.curbox.data.db.AppDatabase.getInstance(service)
                val statsDao = db.focusStatsDao()
                val runningSessions = statsDao.getRunningSessions().filter { it.groupId == groupId }
                for (session in runningSessions) {
                    statsDao.update(session.copy(status = 1, actualEndTimeInMillis = session.estimatedEndTimeInMillis))
                }
            }
        }
        notificationManager.stopTimer()
        updateSuspendedPackages(service)
    }

    fun doFocusModeCheck(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString() ?: return
        checkPackage(packageName, event.eventType)
    }

    private fun checkPackage(packageName: String, eventType: Int) {
        if (packageName == service.packageName) return
        if (!service.isDelayOver(HOME_GATE_MS)) {
            if (focusModeData != null) checkAppInFrontAfterGate()
            return
        }

        val focus = focusModeData
        if (focus != null) {
            // First, because a blocked app in front returns below on every event.
            if (focus.endTimeInMillis < System.currentTimeMillis()) {
                turnOffFocusMode()
                return
            }

            if (focusModeSendsHome(focus.focusGroupData, homePackages, packageName, eventType)) {
                service.pressHome()
                AppLog.d("focus mode", "home pressed $packageName")
                return
            }

            if (focus.focusGroupData.keywords.isNotEmpty() &&
                URL_BAR_ID_LIST.containsKey(packageName)) {

                val now = System.currentTimeMillis()
                // Throttle website checks to every 400ms within the same app to preserve performance
                if (now - lastWebsiteCheckTime > 400) {
                    lastWebsiteCheckTime = now
                    if (keywordBlocker.isFocusWebsiteBlocked(packageName, focusKeywordsPatterns, focus.focusGroupData.blockMode)) {
                        if (now - lastBlockTime > 1500) {
                            service.pressBack()
                            AppLog.d("focus mode","back pressed")
                            lastBlockTime = now
                        }
                    }
                }
            }
        }
    }

    /**
     * An app opened while the gate drops events may send nothing more once it is on screen, so
     * waiting for its next event could leave it open until focus mode ends.
     */
    private fun checkAppInFrontAfterGate() {
        mainHandler.removeCallbacks(appInFrontCheck)
        val gateOpensInMs = service.lastBackPressTimeStamp + HOME_GATE_MS - SystemClock.uptimeMillis()
        mainHandler.postDelayed(appInFrontCheck, gateOpensInMs.coerceAtLeast(0L) + 100L)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val appInFrontCheck = Runnable {
        containFeatureStep {
            service.rootInActiveWindow?.packageName?.toString()?.let {
                checkPackage(it, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            }
        }
    }

    fun setupReceivers() {
        val filter = IntentFilter().apply {
            addAction(INTENT_ACTION_REFRESH_FOCUS_MODE)
            addAction(INTENT_ACTION_UNSUSPEND_ALL)
        }
        ContextCompat.registerReceiver(
            service,
            refreshReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun removeReceivers() {
        mainHandler.removeCallbacks(appInFrontCheck)
        settingsJob?.cancel()
        containFeatureStep { dndRequest.end() }
        if (this::notificationManager.isInitialized) {
            notificationManager.release()
        }
        service.unregisterReceiver(refreshReceiver)
    }

    fun setupFocusMode(service: BaseBlockingService) {
        if (service !is AppBlockerService) return
        this.service = service
        keywordBlocker.setupBlocker(service, watchSettings = false)
        if (!this::notificationManager.isInitialized) {
            notificationManager = TimerNotification(service)
        }

        // cache essential packages
        val essential = mutableSetOf("com.android.systemui")
        getDefaultLauncherPackageName(service.packageManager)?.let { essential.add(it) }
        getCurrentKeyboardPackageName(service)?.let { essential.add(it) }
        essentialPackages = essential

        AppLog.d("essential package", essentialPackages.toString())
        scope.launch {
            val db = neth.iecal.curbox.data.db.AppDatabase.getInstance(service)
            val statsDao = db.focusStatsDao()
            val runningSessions = statsDao.getRunningSessions()
            for (session in runningSessions) {
                if (session.estimatedEndTimeInMillis < System.currentTimeMillis()) {
                     statsDao.update(session.copy(status = 1, actualEndTimeInMillis = session.estimatedEndTimeInMillis))
                }
            }
        }

        settingsJob?.cancel()
        settingsJob = scope.launch {
            collectLatestFeatureSettings(service.dataStoreManager.settings) { settings ->
                applySettings(settings)
            }
        }
    }

    /**
     * Applies settings to in-memory state and updates suspended packages.
     * Must be called from a coroutine context.
     */
    private suspend fun applySettings(settings: neth.iecal.curbox.data.models.Settings) {
        if (settings.activeManualFocusGroupId.first != null) {
            val currentFocusingGroup = settings.manualFocusGroups.find { it.groupId == settings.activeManualFocusGroupId.first }
            if (currentFocusingGroup != null && settings.activeManualFocusGroupId.second > System.currentTimeMillis()) {
                // Fix: copy the packages set instead of mutating the original data object
                val effectiveGroup = if (currentFocusingGroup.blockMode == FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED) {
                    val packagesCopy = HashSet(currentFocusingGroup.packages)
                    packagesCopy.addAll(essentialPackages)
                    currentFocusingGroup.copy(packages = packagesCopy)
                } else {
                    currentFocusingGroup
                }
                homePackages = getHomePackageNames(service.packageManager)
                focusModeData = ManualFocusModeData(effectiveGroup, settings.activeManualFocusGroupId.second)
                focusKeywordsPatterns = keywordBlocker.compileKeywords(effectiveGroup.keywords)
                withContext(Dispatchers.Main) {
                    notificationManager.startTimer(
                        focusModeData!!.endTimeInMillis - System.currentTimeMillis(),
                        timerId = "focus_mode",
                        title = service.getString(R.string.notification_title_focus_mode_on)
                    )
                }
            } else {
                focusModeData = null
                withContext(Dispatchers.Main) {
                    notificationManager.stopTimer()
                }
            }
        } else {
            focusModeData = null
            withContext(Dispatchers.Main) {
                notificationManager.stopTimer()
            }
        }

        updateSuspendedPackages(service)
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            containFeatureStep {
                if (intent == null) return
                when (intent.action) {
                    INTENT_ACTION_REFRESH_FOCUS_MODE -> {
                        scope.launch {
                            val settings = service.dataStoreManager.settings.first()
                            applySettings(settings)
                        }
                    }
                    INTENT_ACTION_UNSUSPEND_ALL -> {
                        AppSuspendHelper.unsuspendAllApps(context ?: service)
                    }
                }
            }
        }
    }
}
