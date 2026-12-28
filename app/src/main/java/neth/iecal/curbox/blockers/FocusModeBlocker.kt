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
import androidx.annotation.WorkerThread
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
import neth.iecal.curbox.data.models.isFocusRunning
import neth.iecal.curbox.services.AppBlockerService
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.AppSuspendHelper
import neth.iecal.curbox.utils.DndRequest
import neth.iecal.curbox.utils.EnforcementClock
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

/** The first app of [onScreen] that [group] sends Home, null when none does. */
internal fun focusModeBlockedApp(
    group: ManualFocusGroup,
    homePackages: Set<String>,
    neverSentHome: Set<String>,
    onScreen: List<String>
): String? = onScreen.firstOrNull {
    it !in neverSentHome &&
        focusModeSendsHome(group, homePackages, it, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
}

/** Whether going from [before] to [now] can block an app that was allowed until now. */
internal fun focusModeBlocksOtherApps(before: ManualFocusGroup?, now: ManualFocusGroup): Boolean =
    before == null ||
        before.groupId != now.groupId ||
        before.blockMode != now.blockMode ||
        before.packages != now.packages

class FocusModeBlocker : BaseBlocker() {

    private data class ManualFocusModeData(
        val focusGroupData: ManualFocusGroup,
        val endTimeInMillis: Long,
        val websitePatterns: Pair<List<Regex>, List<String>>?
    )

    companion object {
        const val INTENT_ACTION_REFRESH_FOCUS_MODE = "neth.iecal.curbox.refresh.focus_mode"
        const val INTENT_ACTION_UNSUSPEND_ALL = "neth.iecal.curbox.unsuspend_all_apps"
        private const val HOME_GATE_MS = 1000
        private const val BACK_INTERVAL_MS = 1500L
    }

    @Volatile private var focusModeData: ManualFocusModeData? = null
    private var lastBlockTime = 0L
    private var requestWebsiteReread: () -> Unit = {}
    private var sitesInPictureInPicture: () -> Map<Int, String> = { emptyMap() }
    private lateinit var service: AppBlockerService
    private lateinit var notificationManager: TimerNotification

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
        mainHandler.removeCallbacks(websiteReread)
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

    /** True when no time is left. Then the session is ended here. */
    private fun endFocusModeIfOver(): Boolean {
        val focus = focusModeData ?: return false
        if (focus.endTimeInMillis > EnforcementClock.nowMs()) return false
        turnOffFocusMode()
        return true
    }

    fun doFocusModeCheck(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString() ?: return
        checkPackage(packageName, event.eventType)
    }

    private fun checkPackage(packageName: String, eventType: Int) {
        if (packageName == service.packageName) return
        if (!service.isDelayOver(HOME_GATE_MS)) {
            if (focusModeData != null) checkScreenAfterGate()
            return
        }

        val focus = focusModeData
        if (focus != null) {
            // First, because a blocked app in front returns below on every event.
            if (endFocusModeIfOver()) return

            if (focusModeSendsHome(focus.focusGroupData, homePackages, packageName, eventType)) {
                service.pressHome()
                AppLog.d("focus mode", "home pressed $packageName")
                // Home can turn a video into picture in picture, which then keeps playing.
                checkScreenAfterGate()
            }
        }
    }

    /**
     * The browser [packageName] shows [urlIdentifier] now. Leaves the page when the focus session
     * blocks that site: with Back, or with Home when another app beside the browser has the focus.
     * Reads the window in front, so not on the main thread.
     */
    @WorkerThread
    fun onWebsiteSeen(packageName: String, urlIdentifier: String) {
        val focus = focusModeData ?: return
        if (!focusModeBlocksWebsite(focus.websitePatterns, focus.focusGroupData.blockMode, urlIdentifier)) return
        // Back goes to the focused app, so beside another app only Home closes the page.
        val hasFocus = service.isInFront(packageName)
        mainHandler.post { containFeatureStep { leaveBlockedWebsite(focus, hasFocus) } }
    }

    private fun leaveBlockedWebsite(judgedBy: ManualFocusModeData, hasFocus: Boolean) {
        val focus = focusModeData ?: return
        // Any settings write replaces the data, also within one session. Dropping the verdict
        // there could leave a page that sends no more events open, so read it again.
        if (focus !== judgedBy) {
            checkWebsitesAgain()
            return
        }
        if (focus.endTimeInMillis < EnforcementClock.nowMs()) return

        val now = SystemClock.uptimeMillis()
        if (!service.isDelayOver(HOME_GATE_MS) || now - lastBlockTime <= BACK_INTERVAL_MS) {
            val readyAt = maxOf(service.lastBackPressTimeStamp + HOME_GATE_MS, lastBlockTime + BACK_INTERVAL_MS)
            mainHandler.removeCallbacks(websiteReread)
            mainHandler.postDelayed(websiteReread, readyAt - now + 100L)
            return
        }
        if (hasFocus) service.pressBack() else service.pressHome()
        AppLog.d("focus mode", if (hasFocus) "back pressed" else "home pressed, site beside")
        lastBlockTime = now
        // Home can turn a video into picture in picture, as in checkPackage.
        if (!hasFocus) checkScreenAfterGate()
    }

    /** Also the sites in picture in picture, which neither Back nor Home closes. Returns at once. */
    private fun checkWebsitesAgain() {
        requestWebsiteReread()
        scope.launch {
            containFeatureStep {
                val focus = focusModeData ?: return@launch
                val blocked = sitesInPictureInPicture().filterValues {
                    focusModeBlocksWebsite(focus.websitePatterns, focus.focusGroupData.blockMode, it)
                }
                service.closePictureInPictureWindows(blocked.keys)
            }
        }
    }

    /**
     * An app on screen may send nothing more, so waiting for its next event could leave it open until
     * focus mode ends. Reads the windows on IO, as an app that hangs would stop the main thread.
     */
    private fun checkAppsOnScreen() {
        scope.launch {
            containFeatureStep {
                // Also the active window, for a screen that reports no app window.
                val onScreen = listOfNotNull(service.rootInActiveWindow?.packageName?.toString()) +
                    service.readAppsOnScreen().packages
                val neverSentHome =
                    setOfNotNull(service.packageName, getCurrentKeyboardPackageName(service))
                mainHandler.post {
                    containFeatureStep {
                        val group = focusModeData?.focusGroupData ?: return@post
                        focusModeBlockedApp(group, homePackages, neverSentHome, onScreen)?.let {
                            checkPackage(it, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                        }
                    }
                }
                focusModeData?.focusGroupData?.let { group ->
                    service.closePictureInPicture {
                        focusModeBlockedApp(group, homePackages, neverSentHome, listOf(it)) != null
                    }
                }
            }
        }
    }

    /** An app opened while the gate drops events may send nothing more once it is on screen. */
    private fun checkScreenAfterGate() {
        mainHandler.removeCallbacks(screenCheckAfterGate)
        val gateOpensInMs = service.lastBackPressTimeStamp + HOME_GATE_MS - SystemClock.uptimeMillis()
        mainHandler.postDelayed(screenCheckAfterGate, gateOpensInMs.coerceAtLeast(0L) + 100L)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenCheckAfterGate = Runnable {
        containFeatureStep {
            checkAppsOnScreen()
            // A browser opened within the gate may send nothing more either.
            if (focusModeData?.websitePatterns != null) checkWebsitesAgain()
        }
    }
    // Reads the site again instead of judging a remembered one: the user may have left.
    private val websiteReread = Runnable {
        containFeatureStep { if (focusModeData != null) checkWebsitesAgain() }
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
        mainHandler.removeCallbacks(screenCheckAfterGate)
        mainHandler.removeCallbacks(websiteReread)
        settingsJob?.cancel()
        containFeatureStep { dndRequest.end() }
        if (this::notificationManager.isInitialized) {
            notificationManager.release()
        }
        service.unregisterReceiver(refreshReceiver)
    }

    /**
     * [requestWebsiteReread] asks for the site in the browser on screen to reach [onWebsiteSeen].
     * [sitesInPictureInPicture] gives the address of the site in each such window, by window id.
     */
    fun setupFocusMode(
        service: BaseBlockingService,
        requestWebsiteReread: () -> Unit = {},
        sitesInPictureInPicture: () -> Map<Int, String> = { emptyMap() }
    ) {
        if (service !is AppBlockerService) return
        this.service = service
        this.requestWebsiteReread = requestWebsiteReread
        this.sitesInPictureInPicture = sitesInPictureInPicture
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
            if (currentFocusingGroup != null && settings.isFocusRunning(EnforcementClock.nowMs())) {
                // Fix: copy the packages set instead of mutating the original data object
                val effectiveGroup = if (currentFocusingGroup.blockMode == FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED) {
                    val packagesCopy = HashSet(currentFocusingGroup.packages)
                    packagesCopy.addAll(essentialPackages)
                    currentFocusingGroup.copy(packages = packagesCopy)
                } else {
                    currentFocusingGroup
                }
                homePackages = getHomePackageNames(service.packageManager)
                val previousGroup = focusModeData?.focusGroupData
                focusModeData = ManualFocusModeData(
                    effectiveGroup,
                    settings.activeManualFocusGroupId.second,
                    focusWebsitePatterns(effectiveGroup.keywords)
                )
                // Before the next suspension point: newer settings cancel this and see the group as known.
                if (focusModeBlocksOtherApps(previousGroup, effectiveGroup)) checkAppsOnScreen()
                // An open page that stays still sends nothing that would report its address.
                if (focusModeData?.websitePatterns != null) checkWebsitesAgain()
                withContext(Dispatchers.Main) {
                    val endTime = focusModeData!!.endTimeInMillis
                    notificationManager.startTimer(
                        endTime - EnforcementClock.nowMs(),
                        // A session with another end needs its own timer.
                        timerId = "focus_mode:$endTime",
                        title = service.getString(R.string.notification_title_focus_mode_on),
                        // With the screen off no app sends a signal that would end the session.
                        onFinishCallback = { containFeatureStep { endFocusModeIfOver() } }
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
