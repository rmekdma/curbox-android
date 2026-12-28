package neth.iecal.curbox.blockers

import neth.iecal.curbox.utils.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.room.InvalidationTracker
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.collectLatestFeatureSettings
import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.services.featureScope
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.Constants
import neth.iecal.curbox.R
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import neth.iecal.curbox.data.models.AppUsageConfig
import neth.iecal.curbox.data.models.KeywordGroup
import neth.iecal.curbox.data.models.keywordLimitOn
import neth.iecal.curbox.data.models.upgradeLegacyKeywordGroupConfigs
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.trackers.WebsiteObservation
import neth.iecal.curbox.ui.activity.WarningActivity
import neth.iecal.curbox.utils.ActiveTimeGroupWindow
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.KeywordMatcher
import neth.iecal.curbox.utils.TimerNotification
import neth.iecal.curbox.utils.TimeTools
import neth.iecal.curbox.utils.WebsiteUsageWindow
import neth.iecal.curbox.utils.activeWindow
import neth.iecal.curbox.utils.nextChangeAfter
import java.time.Instant
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap

class KeywordBlocker : BaseBlocker() {
    companion object {
        const val INTENT_ACTION_REFRESH_CONFIG = "neth.iecal.curbox.refresh.keywordblocker.config"
        const val INTENT_ACTION_REFRESH_KEYWORD_BLOCKER_COOLDOWN = "neth.iecal.curbox.refresh.keywordblocker.cooldown"
        private const val TARGET_EVENTS_MASK =
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        private const val BLOCK_SUPPRESSION_MS = 5_000L
        private const val BESIDE_CHECK_INTERVAL_MS = 1_000L
        private const val COOLDOWN_NOTIFICATION_ID = 1004
    }

    private lateinit var service: BaseBlockingService
    private lateinit var browserBlocker: BrowserBlocker
    private lateinit var prefs: SharedPreferences

    private var activeGroups = listOf<KeywordGroup>()
    // Maps group ID → (compiled regexes, lowercase literal keywords)
    private var groupPatternMap = mutableMapOf<String, Pair<List<Regex>, List<String>>>()

    private val detectionCache = LruCache<String, List<KeywordGroup>>(200)
    private var isTurnedOn = false
    private var isUnsupportedBrowserBlockingOn = false
    private var cooldownGroupsList = ConcurrentHashMap<String, Long>()
    private lateinit var notificationManager: TimerNotification
    private var notifiedCooldownGroupId: String? = null
    private var observationJob: Job? = null
    private val scope = featureScope(Dispatchers.IO)
    private val observationGuard = Any()
    private var lastObservedSnapshot: WebsiteStatsEntity? = null
    private val blockGuard = Any()
    private var lastBlockedTarget = ""
    private var blockSuppressedUntil = 0L
    // Only the worker of [onWebsiteBeside] uses these two.
    private var lastSiteBeside = ""
    private var lastBesideCheckMs = 0L
    @Volatile private var lastWebsiteObservation: WebsiteObservation? = null
    @Volatile private var scheduleRecheck: (timeMs: Long) -> Unit = {}
    @Volatile private var sitesInPictureInPicture: () -> Map<Int, String> = { emptyMap() }

    fun compileKeywords(keywords: Collection<String>): Pair<List<Regex>, List<String>> =
        KeywordMatcher.compileKeywords(keywords)

    private fun matchesPatterns(patterns: Pair<List<Regex>, List<String>>, urlIdentifier: String): Boolean =
        KeywordMatcher.matchesPatterns(patterns, urlIdentifier)

    // Returns every active group whose keywords match, preserving activeGroups order so the
    // first group in the list wins the tie-break when more than one would block.
    private fun findMatchingGroups(urlIdentifier: String): List<KeywordGroup> {
        detectionCache.get(urlIdentifier)?.let { return it }   // empty list = cached "no match"

        val matches = activeGroups.filter { group ->
            groupPatternMap[group.id]?.let { matchesPatterns(it, urlIdentifier) } == true
        }
        detectionCache.put(urlIdentifier, matches)
        return matches
    }

    private fun matchesGroup(group: KeywordGroup, urlIdentifier: String): Boolean {
        val patterns = groupPatternMap[group.id] ?: return false
        return matchesPatterns(patterns, urlIdentifier)
    }

    fun checkIfUnsupportedBrowser(event: AccessibilityEvent?) {
        val ev = event ?: return
        if (ev.packageName == null) return
        if ((ev.eventType and TARGET_EVENTS_MASK) == 0) return
        if (isUnsupportedBrowserBlockingOn && ::browserBlocker.isInitialized && browserBlocker.isAppBrowser(ev)) {
            if (!service.isDelayOver(1000)) return
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(service, service.getString(R.string.toast_unsupported_browser), Toast.LENGTH_LONG).show()
            }
            service.pressHome()
        }
    }

    private fun startObservingDatabase() {
        if (observationJob?.isActive == true) return

        observationJob = scope.launch {
            val db = AppDatabase.getInstance(service)
            val dao = db.websiteStatsDao()
            callbackFlow {
                val observer = object : InvalidationTracker.Observer("website_stats") {
                    override fun onInvalidated(tables: Set<String>) { trySend(Unit) }
                }
                db.invalidationTracker.addObserver(observer)
                awaitClose { db.invalidationTracker.removeObserver(observer) }
            }.collect {
                // A failed round loses one evaluation, not the observation.
                containFeatureStep {
                    val date = TimeTools.getCurrentDate()
                    // A site beside the observed one stores time too. It goes through [onWebsiteBeside].
                    val observed = lastWebsiteObservation
                    val latest = dao.getStatsForDate(date)
                        .filter {
                            observed == null ||
                                it.packageName == observed.packageName && it.urlIdentifier == observed.urlIdentifier
                        }
                        .maxByOrNull { it.lastVisited }
                    if (latest != null &&
                        latest.lastVisited > (EnforcementClock.nowMs() - 2500) &&
                        markSnapshotAsObserved(latest)
                    ) {
                        evaluateAndBlock(latest.packageName, latest.urlIdentifier)
                        AppLog.d("KeywordBlocker", "Evaluated $latest")
                    }
                }
            }
        }
    }

    private fun markSnapshotAsObserved(snapshot: WebsiteStatsEntity): Boolean =
        synchronized(observationGuard) {
            val previous = lastObservedSnapshot
            if (previous != null &&
                previous.date == snapshot.date &&
                previous.packageName == snapshot.packageName &&
                previous.urlIdentifier == snapshot.urlIdentifier &&
                previous.domain == snapshot.domain &&
                previous.totalTime == snapshot.totalTime &&
                previous.lastVisited == snapshot.lastVisited &&
                previous.hourlyUsage.contentEquals(snapshot.hourlyUsage)
            ) {
                false
            } else {
                lastObservedSnapshot = snapshot
                true
            }
        }

    fun onWebsiteObserved(observation: WebsiteObservation?) {
        lastWebsiteObservation = observation
        if (observation == null || !isTurnedOn) return
        evaluateAndBlock(observation.packageName, observation.urlIdentifier)
    }

    /**
     * [packageName] shows [urlIdentifier] in a window beside the focused one. Closes it when its limit
     * is used up, and asks for no later check, which would replace the one of the focused site.
     * Can wait more than a second.
     */
    @WorkerThread
    fun onWebsiteBeside(packageName: String, urlIdentifier: String) {
        if (!isTurnedOn) return
        val matched = findMatchingGroups(urlIdentifier)
        if (matched.isEmpty()) return
        // A page can report many changes a second, and each check reads the stored time.
        val now = SystemClock.uptimeMillis()
        if (urlIdentifier == lastSiteBeside && now - lastBesideCheckMs < BESIDE_CHECK_INTERVAL_MS) return
        lastSiteBeside = urlIdentifier
        lastBesideCheckMs = now
        blockIfUsedUp(matched, packageName, urlIdentifier, isBeside = true)
    }

    /** The ids of the active groups with [urlIdentifier] in them. */
    fun limitGroupsOf(urlIdentifier: String): Set<String> =
        findMatchingGroups(urlIdentifier).mapTo(HashSet()) { it.id }

    private fun evaluateAndBlock(packageName: String, urlIdentifier: String) {
        val matched = findMatchingGroups(urlIdentifier)
        if (matched.isEmpty() || blockIfUsedUp(matched, packageName, urlIdentifier)) return
        val now = EnforcementClock.nowMs()

        // None blocked → schedule the soonest re-check across the matched groups
        var soonest = 0L
        // Also the groups in extra time: an open page may send nothing when that time ends.
        for (group in matched) {
            val recheck = computeNextRecheck(group)
            if (recheck > now && (soonest == 0L || recheck < soonest)) soonest = recheck
        }
        if (soonest > now) {
            scheduleRecheck(soonest)
        }
    }

    /** Whether the limit of one of [matched] is used up, also when its page was closed just before. */
    private fun blockIfUsedUp(
        matched: List<KeywordGroup>,
        packageName: String,
        urlIdentifier: String,
        isBeside: Boolean = false
    ): Boolean {
        val now = EnforcementClock.nowMs()

        val eligible = matched.filter { group ->
            val cooldownEnd = cooldownGroupsList[group.id]
            if (cooldownEnd != null) {
                if (cooldownEnd > now) return@filter false
                else removeCooldownFrom(group.id)
            }
            true
        }

        for (group in eligible) {
            val window = group.config?.schedule?.activeWindow(now) ?: continue
            if (isUsageLimitExceeded(group, window)) {
                if (claimBlock(packageName, urlIdentifier, group.id)) handleBlocking(group, packageName, isBeside)
                return true
            }
        }
        return false
    }

    private fun claimBlock(
        packageName: String,
        urlIdentifier: String,
        groupId: String
    ): Boolean = synchronized(blockGuard) {
        val now = EnforcementClock.nowMs()
        val target = blockTarget(packageName, urlIdentifier, groupId)
        if (target == lastBlockedTarget && now < blockSuppressedUntil) {
            false
        } else {
            lastBlockedTarget = target
            blockSuppressedUntil = now + BLOCK_SUPPRESSION_MS
            true
        }
    }

    private fun blockTarget(packageName: String, urlIdentifier: String, groupId: String): String =
        "$groupId\u0000$packageName\u0000$urlIdentifier"

    private fun handleBlocking(group: KeywordGroup, packageName: String, isBeside: Boolean) {
        Thread.sleep(250)
        // Home does not close picture in picture. It would only close the app in use.
        val onlyInPictureInPicture =
            !service.isOnScreen(packageName) && pictureInPictureWindowsOf(group).isNotEmpty()
        if (!onlyInPictureInPicture) {
            // Back goes to the focused window, so beside it Back would act there.
            if (!isBeside && service.isInFront(packageName)) service.pressBack()
            service.pressHome()
            Thread.sleep(1000)
        }
        // After Home, because Home can turn a full screen video into picture in picture.
        service.closePictureInPictureWindows(pictureInPictureWindowsOf(group))

        if (group.warningScreenConfig.isWarningDialogHidden) return

        Handler(Looper.getMainLooper()).postDelayed({
            val intent = Intent(service, WarningActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra("mode", Constants.WARNING_SCREEN_MODE_KEYWORD_BLOCKER)
                putExtra("result_id", group.id)
                putExtra("warning_config", Gson().toJson(group.warningScreenConfig))
            }
            service.startActivity(intent)
        }, 300)
    }

    private fun pictureInPictureWindowsOf(group: KeywordGroup): Set<Int> =
        sitesInPictureInPicture().filterValues { matchesGroup(group, it) }.keys

    private fun isUsageLimitExceeded(
        group: KeywordGroup,
        window: ActiveTimeGroupWindow
    ): Boolean {
        val usage = group.config?.usage ?: return false
        return isKeywordUsageLimitExceeded(limitForToday(usage)) {
            groupUsage(group, window)
        }
    }

    // Combined usage of every keyword in the group across all browsers, so the
    // limit applies to the group as a whole rather than each browser separately.
    private fun groupUsage(
        group: KeywordGroup,
        window: ActiveTimeGroupWindow
    ): Long {
        return runBlocking(Dispatchers.IO) {
            val dao = AppDatabase.getInstance(service).websiteStatsDao()
            val usageEndMs = minOf(EnforcementClock.nowMs(), window.endMs)
            val zone = EnforcementClock.zone()
            val startDate = Instant.ofEpochMilli(window.startMs).atZone(zone).toLocalDate()
            val endDate = Instant.ofEpochMilli(usageEndMs).atZone(zone).toLocalDate()
            val dates = buildList {
                var date = startDate
                while (!date.isAfter(endDate)) {
                    add(TimeTools.dayKey(date))
                    date = date.plusDays(1)
                }
            }
            val rows = dao.getStatsForDates(dates)
                .filter { matchesGroup(group, it.urlIdentifier) }
            WebsiteUsageWindow.sum(rows, window.startMs, usageEndMs)
        }
    }

    // Returns when this group should next be re-checked (0 if no re-check is needed).
    private fun computeNextRecheck(group: KeywordGroup): Long {
        val now = EnforcementClock.nowMs()
        val config = group.config ?: return 0L
        var nextRecheck = config.schedule.nextChangeAfter(now) ?: 0L

        val window = config.schedule.activeWindow(now)
        if (window != null) {
            val limit = limitForToday(config.usage) * 60_000L
            if (limit > 0) {
                val remaining = limit - groupUsage(group, window)
                // Time saved just after the limit check can use the limit up here. Without a check
                // soon the open page would stay. Extra time has its own check, at its end.
                if (remaining > 0 || cooldownGroupsList[group.id] == null) {
                    val usageLimitAt = now + remaining.coerceAtLeast(0L) + 1_000L
                    if (nextRecheck == 0L || usageLimitAt < nextRecheck) {
                        nextRecheck = usageLimitAt
                    }
                }
            }
        }

        val cooldownEnd = cooldownGroupsList[group.id]
        if (cooldownEnd != null && cooldownEnd > now) {
            if (nextRecheck == 0L || cooldownEnd < nextRecheck) nextRecheck = cooldownEnd + 500
        }

        return nextRecheck
    }

    private fun limitForToday(config: AppUsageConfig): Long =
        config.keywordLimitOn(EnforcementClock.calendar().get(Calendar.DAY_OF_WEEK) - 1)

    private var configJob: Job? = null

    /**
     * [scheduleRecheck] asks for the open website to reach [onWebsiteObserved] again at that [EnforcementClock] time.
     * [sitesInPictureInPicture] gives the address of the site in each such window, by window id.
     */
    fun setupBlocker(
        service: BaseBlockingService,
        scheduleRecheck: (timeMs: Long) -> Unit = {},
        sitesInPictureInPicture: () -> Map<Int, String> = { emptyMap() }
    ) {
        this.service = service
        this.scheduleRecheck = scheduleRecheck
        this.sitesInPictureInPicture = sitesInPictureInPicture
        this.browserBlocker = BrowserBlocker(service)
        this.prefs = service.getSharedPreferences("keyword_blocker_prefs", Context.MODE_PRIVATE)
        if (!::notificationManager.isInitialized) {
            notificationManager = TimerNotification(service, COOLDOWN_NOTIFICATION_ID)
        }
        loadPersistedData()

        configJob?.cancel()
        configJob = scope.launch {
            collectLatestFeatureSettings(service.dataStoreManager.settings) { settings ->
                val keywordConfig =
                    settings.keywordBlockerConfig.upgradeLegacyKeywordGroupConfigs()
                isTurnedOn = keywordConfig.isActive
                isUnsupportedBrowserBlockingOn = keywordConfig.blockAllExceptSupported
                browserBlocker.isTurnedOn = isTurnedOn

                activeGroups = if (isTurnedOn) {
                    keywordConfig.keywordGroups.filter { it.isActive }
                } else {
                    emptyList()
                }

                groupPatternMap = activeGroups.associate { group ->
                    group.id to compileKeywords(group.selectedKeywords)
                }.toMutableMap()

                detectionCache.evictAll()

                if (isTurnedOn) {
                    startObservingDatabase()
                    showNextCooldownNotification()
                    reevaluateCurrentWebsite()
                    Handler(Looper.getMainLooper()).post {
                        val currentPackage =
                            service.rootInActiveWindow?.packageName?.toString() ?: return@post
                        @Suppress("DEPRECATION")
                        val event = AccessibilityEvent.obtain(
                            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                        )
                        event.packageName = currentPackage
                        checkIfUnsupportedBrowser(event)
                        @Suppress("DEPRECATION")
                        event.recycle()
                    }
                } else {
                    observationJob?.cancel()
                    observationJob = null
                    notificationManager.stopTimer()
                    notifiedCooldownGroupId = null
                }
            }
        }
    }

    private fun reevaluateCurrentWebsite() {
        val observation = lastWebsiteObservation ?: return
        val isOnScreen = runCatching {
            service.isOnScreen(observation.packageName) ||
                observation.urlIdentifier in sitesInPictureInPicture().values
        }.getOrDefault(false)
        if (!isOnScreen) return

        try {
            evaluateAndBlock(observation.packageName, observation.urlIdentifier)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            Log.e("KeywordBlocker", "Failed to recheck current website", error)
        }
    }

    private fun loadPersistedData() {
        val keys = prefs.getStringSet("cooldown_keys", setOf()) ?: setOf()
        keys.forEach { id ->
            val end = prefs.getLong("cooldown_$id", 0L)
            if (end > EnforcementClock.nowMs()) cooldownGroupsList[id] = end
        }
    }

    private fun persistCooldownData() {
        prefs.edit {
            putStringSet("cooldown_keys", cooldownGroupsList.keys.toSet())
            cooldownGroupsList.forEach { (id, end) -> putLong("cooldown_$id", end) }
        }
    }

    private fun removeCooldownFrom(id: String) {
        cooldownGroupsList.remove(id)
        prefs.edit {
            remove("cooldown_$id")
            putStringSet("cooldown_keys", cooldownGroupsList.keys.toSet())
        }
        if (notifiedCooldownGroupId == id && ::notificationManager.isInitialized) {
            notifiedCooldownGroupId = null
            notificationManager.stopTimer()
            Handler(Looper.getMainLooper()).postDelayed(
                { showNextCooldownNotification() },
                100L
            )
        }
    }

    private fun handleCooldownIntent(intent: Intent) {
        val groupId = intent.getStringExtra("result_id") ?: return
        val duration = intent.getLongExtra("selected_time", 120000L)
        if (duration <= 0L) return

        val cooldownEnd = EnforcementClock.nowMs() + duration
        cooldownGroupsList[groupId] = cooldownEnd
        persistCooldownData()
        showCooldownNotification(groupId, cooldownEnd)

        val date = TimeTools.getCurrentDate()
        scope.launch {
            val latest = AppDatabase.getInstance(service).websiteStatsDao()
                .getStatsForDate(date).maxByOrNull { it.lastVisited }
            if (latest != null && latest.lastVisited > (EnforcementClock.nowMs() - 5000)) {
                evaluateAndBlock(latest.packageName, latest.urlIdentifier)
            }
        }
    }

    private fun showNextCooldownNotification() {
        if (!isTurnedOn || !::notificationManager.isInitialized) return

        val now = EnforcementClock.nowMs()
        val nextCooldown = cooldownGroupsList
            .filterValues { it > now }
            .minByOrNull { it.value }

        if (nextCooldown == null) {
            notificationManager.stopTimer()
            notifiedCooldownGroupId = null
            return
        }

        showCooldownNotification(nextCooldown.key, nextCooldown.value)
    }

    private fun showCooldownNotification(groupId: String, cooldownEnd: Long) {
        if (!::notificationManager.isInitialized) return

        val remaining = cooldownEnd - EnforcementClock.nowMs()
        if (remaining <= 0L) {
            removeCooldownFrom(groupId)
            return
        }

        notifiedCooldownGroupId = groupId
        notificationManager.startTimer(
            totalMillis = remaining,
            timerId = "keyword_cooldown:$groupId:$cooldownEnd",
            title = service.getString(R.string.notification_remaining_usage_lockdown),
            onFinishCallback = {
                if (cooldownGroupsList[groupId] == cooldownEnd) {
                    cooldownGroupsList.remove(groupId)
                    prefs.edit {
                        remove("cooldown_$groupId")
                        putStringSet("cooldown_keys", cooldownGroupsList.keys.toSet())
                    }
                }
                if (notifiedCooldownGroupId == groupId) {
                    notifiedCooldownGroupId = null
                    Handler(Looper.getMainLooper()).postDelayed(
                        { showNextCooldownNotification() },
                        100L
                    )
                }
            }
        )
    }

    fun setupReceivers() {
        val filter = IntentFilter().apply {
            addAction(INTENT_ACTION_REFRESH_CONFIG)
            addAction(INTENT_ACTION_REFRESH_KEYWORD_BLOCKER_COOLDOWN)
        }
        ContextCompat.registerReceiver(
            service,
            refreshReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun removeReceivers() {
        // First, because unregisterReceiver throws when the receivers were never registered.
        configJob?.cancel()
        configJob = null
        service.unregisterReceiver(refreshReceiver)
        observationJob?.cancel()
        observationJob = null
        lastWebsiteObservation = null
        if (::notificationManager.isInitialized) {
            notificationManager.release()
        }
        notifiedCooldownGroupId = null
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            containFeatureStep {
                when (intent?.action) {
                    INTENT_ACTION_REFRESH_CONFIG -> setupBlocker(service, scheduleRecheck, sitesInPictureInPicture)
                    INTENT_ACTION_REFRESH_KEYWORD_BLOCKER_COOLDOWN -> handleCooldownIntent(intent)
                }
            }
        }
    }
}
