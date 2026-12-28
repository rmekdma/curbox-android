package neth.iecal.curbox.trackers

import neth.iecal.curbox.utils.AppLog
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import neth.iecal.curbox.services.collectFeatureSettings
import neth.iecal.curbox.services.containFeatureStep
import neth.iecal.curbox.services.featureScope
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.WebsiteStatsDao
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import neth.iecal.curbox.hardcoded.URL_BAR_ID_LIST
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.AccessibilityHelper
import neth.iecal.curbox.utils.KeywordMatcher
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.TimeTools
import java.time.Instant
import kotlin.text.endsWith
import kotlin.text.substring

class WebsiteUsageTracker {

    companion object {
        // Flush the running session this often so time is recorded even when a
        // browser (e.g. Firefox/GeckoView) does not fire a url change or leave
        // event that would otherwise trigger a commit.
        private const val HEARTBEAT_MS = 15_000L

        private const val NO_WINDOW = -1
        private const val REMEMBERED_WINDOWS = 8
        private const val WEB_PAGE_CLASS = "android.webkit.WebView"

        /** Chrome 159 has the page 2 levels below the root of its window. */
        private const val WEB_PAGE_MAX_DEPTH = 4
    }

    private lateinit var service: BaseBlockingService
    private lateinit var websiteStatsDao: WebsiteStatsDao
    private val scope = featureScope(Dispatchers.IO)

    // All timing state is read and written on the main thread (accessibility
    // events, the heartbeat and rechecks all post here) so it never races.
    // The event worker also reads currentPackage and currentWindowId, to see whether the site was left.
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var currentPackage: String? = null
    private var currentDomain: String? = null
    private var currentUrlIdentifier: String? = null
    @Volatile private var currentWindowId = NO_WINDOW
    private var domainStartTimeMs: Long = 0L

    /** The sites in windows beside the current site whose time also counts, all since [besideStartTimeMs]. */
    private var sitesBeside = emptyList<OpenSite>()
    private var besideStartTimeMs = 0L

    /**
     * The last site of each browser window, by window id. A video in full screen or in picture in
     * picture hides the address bar but keeps the window. Kept after the site is left, because the
     * video can come back, as after the screen was off.
     */
    private val siteOfWindow = LruCache<Int, OpenSite>(REMEMBERED_WINDOWS)
    private var onWebsiteObserved: (WebsiteObservation?) -> Unit = {}
    private var onWebsiteSeen: (packageName: String, urlIdentifier: String, hasFocus: Boolean) -> Unit = { _, _, _ -> }
    private var limitGroupsOf: (urlIdentifier: String) -> Set<String> = { emptySet() }

    @Volatile private var trackingEnabled = true

    private val heartbeat = object : Runnable {
        override fun run() {
            val saved = saveSession()
            scope.launch {
                // A site beside is checked against its limit when it is seen, so its time comes first.
                saved.joinAll()
                containFeatureStep { endSiteIfLeft(); startSiteOnScreen() }
            }
            mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    /**
     * [onWebsiteSeen] gets every read of the address in a browser on screen, on the reading thread,
     * also when the address did not change or usage tracking is off, but not while the user types it.
     * In a split screen it gets the site of each browser window, and hasFocus tells whether Back
     * reaches that window. A page that stays still is reported again within [HEARTBEAT_MS].
     * [onWebsiteObserved] gets changes only.
     *
     * [limitGroupsOf] names the groups whose time limit covers an address. With two browser windows
     * the focused site is timed, and one beside it only for a group that is not timed already.
     */
    fun setup(
        service: BaseBlockingService,
        onWebsiteSeen: (packageName: String, urlIdentifier: String, hasFocus: Boolean) -> Unit = { _, _, _ -> },
        limitGroupsOf: (urlIdentifier: String) -> Set<String> = { emptySet() },
        onWebsiteObserved: (WebsiteObservation?) -> Unit = {}
    ) {
        this.service = service
        this.onWebsiteSeen = onWebsiteSeen
        this.limitGroupsOf = limitGroupsOf
        this.onWebsiteObserved = onWebsiteObserved
        val db = AppDatabase.getInstance(service)
        this.websiteStatsDao = db.websiteStatsDao()
        startObservingTrackingSetting()
        mainHandler.postDelayed(heartbeat, HEARTBEAT_MS)
    }

    private fun startObservingTrackingSetting() {
        scope.launch {
            collectFeatureSettings(service.dataStoreManager.settings) { settings ->
                val enabled = settings.isWebsiteUsageTrackingEnabled
                val wasEnabled = trackingEnabled
                trackingEnabled = enabled
                mainHandler.post {
                    when {
                        !enabled -> pauseUsageSession()
                        !wasEnabled -> resumeUsageSession()
                    }
                }
            }
        }
    }

    private val recheck = Runnable {
        AppLog.d("WebsiteUsageTracker", "Executing scheduled recheck")
        saveSession()
        emitCurrentObservation()
    }

    /** Saves the time of the open site and reports the site again at [EnforcementClock] time [timeMs], in place of an earlier request. */
    fun recheckAt(timeMs: Long) {
        mainHandler.removeCallbacks(recheck)
        mainHandler.postDelayed(recheck, timeMs - EnforcementClock.nowMs())
    }

    private fun filterOutUrlFromPlainText(inputText: String?): String? {
        if (inputText.isNullOrBlank()) return null

        AppLog.d("website", "filtering url $inputText")
        val urlRegex = Regex(
            pattern = """(?:https?://|www\.)?[^\s<>\"']+""",
            option = RegexOption.IGNORE_CASE
        )

        for (match in urlRegex.findAll(inputText)) {
            val cleanUrl = match.value
                .trimStart('(', '[', '{')
                .trimEnd('.', ',', ')', ']', '}', '!', ';', ':')
            val uriText = if (cleanUrl.startsWith("http://", ignoreCase = true) ||
                cleanUrl.startsWith("https://", ignoreCase = true)
            ) cleanUrl else "https://$cleanUrl"

            val uri = runCatching { java.net.URI(uriText) }.getOrNull() ?: continue
            val host = uri.host ?: continue
            if (!host.contains('.')) continue

            val normalizedHost = KeywordMatcher.siteHost(host)
            val path = uri.rawPath.orEmpty().let { if (it == "/") "" else it }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
            return "$normalizedHost$path$query$fragment"
        }

        return null
    }
    fun onEvent(event: AccessibilityEvent?) {
        if (event == null) return
        
        // Closing picture in picture sends only a window change, which names no app.
        val packageName = event.packageName?.toString()

        if (packageName == null || !URL_BAR_ID_LIST.containsKey(packageName)) {
            val hadSite = currentPackage != null
            endSiteIfLeft()
            // The focus moved to the other window, or one of two windows was closed.
            if (hadSite && event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) startSiteOnScreen()
            return
        }

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            return
        }

        val frontNode = service.rootInActiveWindow
        val sites = readSitesOnScreen(frontNode, event)
        // While the app in front is unknown, as when an app opens, the listener could not tell Back from Home.
        if (frontNode?.packageName != null) sites.forEach(::reportSeen)
        val timed = siteToTime(sites, frontNode, packageName)?.takeIf { it.packageName == packageName }
        val readEveryWindow = !isFromFocusedWindow(event, frontNode)
        mainHandler.post {
            timed?.let { observeWebsite(packageName, it.siteInfo) }
            if (readEveryWindow) containFeatureStep { timeSitesBeside(sites.besideFocus()) }
        }
    }

    private fun isFromFocusedWindow(event: AccessibilityEvent?, frontNode: AccessibilityNodeInfo?): Boolean =
        event != null && event.windowId == frontNode?.windowId

    /**
     * A keyboard, a notification or the clock also send events, so an event from another app alone
     * does not mean the browser was left.
     */
    private fun endSiteIfLeft() {
        val sitePackage = currentPackage ?: return
        if (!service.hasLeft(sitePackage) || currentWindowId in windowsWatchedInPictureInPicture()) return
        mainHandler.post { if (currentPackage == sitePackage) leaveCurrentWebsite() }
    }

    /** Coming back to a page that stays still sends no browser event that would start its time again. */
    private fun startSiteOnScreen() {
        val frontNode = service.rootInActiveWindow
        val sites = readSitesOnScreen(frontNode, event = null).filterNot { service.hasLeft(it.packageName) }
        if (frontNode?.packageName != null) sites.forEach(::reportSeen)
        val timed = siteToTime(sites, frontNode, currentPackage)
            ?.let { OpenSite(it.packageName, it.siteInfo) } ?: siteWatchedInPictureInPicture()
        mainHandler.post {
            timed?.let { observeWebsite(it.packageName, it.siteInfo) }
            containFeatureStep { timeSitesBeside(sites.besideFocus()) }
        }
    }

    private fun List<SiteOnScreen>.besideFocus(): List<OpenSite> =
        filterNot { it.hasFocus || it.siteInfo.isBeingTyped }.map { OpenSite(it.packageName, it.siteInfo) }

    /** [sites] are all sites on screen without the focus. Main thread only. */
    private fun timeSitesBeside(sites: List<OpenSite>) {
        // The stored time has no start and end, so time counted twice could not be told apart later.
        val timedGroups = currentUrlIdentifier?.let(limitGroupsOf).orEmpty().toMutableSet()
        val timed = sites.filter { site ->
            val isCurrent = site.packageName == currentPackage && site.siteInfo.urlIdentifier == currentUrlIdentifier
            !isCurrent && timedGroups.addAll(limitGroupsOf(site.siteInfo.urlIdentifier))
        }
        val isTiming = besideStartTimeMs > 0L || !trackingEnabled
        // A page can report many changes a second, and each save writes to the database.
        if (timed == sitesBeside && isTiming) return
        saveSitesBeside()
        sitesBeside = timed
        besideStartTimeMs = if (trackingEnabled) SystemClock.uptimeMillis() else 0L
    }

    private fun siteWatchedInPictureInPicture(): OpenSite? = windowsWatchedInPictureInPicture()
        .firstNotNullOfOrNull { siteOfWindow[it] }

    private fun windowsWatchedInPictureInPicture(): Set<Int> =
        if (service.getSystemService(PowerManager::class.java).isInteractive) {
            service.pictureInPictureWindowIds()
        } else {
            emptySet()
        }

    /**
     * The address of the site in each picture in picture window, by window id. A window whose
     * address was never read, as when the service started later, is missing. Not on the main thread.
     */
    fun sitesInPictureInPicture(): Map<Int, String> {
        if (!::service.isInitialized) return emptyMap()
        return service.pictureInPictureWindowIds()
            .mapNotNull { id -> siteOfWindow[id]?.let { id to it.siteInfo.urlIdentifier } }
            .toMap()
    }

    /**
     * The site of each browser window on screen, the focused one first. For an [event] of the focused
     * window that is only this window, because pages send many events and each window costs a read.
     */
    private fun readSitesOnScreen(frontNode: AccessibilityNodeInfo?, event: AccessibilityEvent?): List<SiteOnScreen> {
        val sites = ArrayList<SiteOnScreen>(2)
        frontNode?.packageName?.toString()?.let { packageName ->
            readSite(packageName, frontNode, event)?.let { sites += SiteOnScreen(packageName, it, hasFocus = true) }
        }
        if (isFromFocusedWindow(event, frontNode)) return sites
        service.readAppsOnScreen { packageName, root ->
            if (root.windowId == frontNode?.windowId) return@readAppsOnScreen
            readSite(packageName, root, event)?.let { read ->
                rememberSite(packageName, read)
                // Nobody types in a window without the focus. A tapped address bar there stays empty over the page.
                val shown = siteOfWindow[root.windowId]?.takeIf { read.isBeingTyped && it.packageName == packageName }
                sites += SiteOnScreen(packageName, shown?.siteInfo ?: read, hasFocus = false)
            }
        }
        return sites
    }

    /**
     * The one of [sites] that time is counted for. The focused browser wins, because two sites on
     * screen would otherwise take turns. Beside another app it is the one of [preferredPackage].
     */
    private fun siteToTime(
        sites: List<SiteOnScreen>,
        frontNode: AccessibilityNodeInfo?,
        preferredPackage: String?
    ): SiteOnScreen? = if (URL_BAR_ID_LIST.containsKey(frontNode?.packageName?.toString())) {
        sites.firstOrNull { it.hasFocus }
    } else {
        sites.firstOrNull { it.packageName == preferredPackage } ?: sites.firstOrNull()
    }

    /**
     * Reads the sites of the browsers on screen again and reports them to onWebsiteSeen only. Without
     * an address bar, as in a full screen video, that is the last site of the same window.
     * Does nothing before [setup] or when no supported browser is on screen. Returns at once.
     */
    fun rereadWebsiteOnScreen() {
        if (!::service.isInitialized) return
        scope.launch {
            readSitesOnScreen(service.rootInActiveWindow, event = null).forEach(::reportSeen)
        }
    }

    private fun reportSeen(site: SiteOnScreen) {
        // Half of an allowed address looks like another site, so leaving it would stop the typing.
        if (!site.siteInfo.isBeingTyped) onWebsiteSeen(site.packageName, site.siteInfo.urlIdentifier, site.hasFocus)
    }

    private fun rememberSite(packageName: String, siteInfo: SiteInfo) {
        if (siteInfo.windowId != NO_WINDOW && !siteInfo.isBeingTyped) {
            siteOfWindow.put(siteInfo.windowId, OpenSite(packageName, siteInfo))
        }
    }

    private fun readSite(
        packageName: String,
        rootNode: AccessibilityNodeInfo,
        event: AccessibilityEvent?
    ): SiteInfo? {
        val urlBarInfo = URL_BAR_ID_LIST[packageName] ?: return null
        try {
            val nodes = AccessibilityHelper.findElementById(
                rootNode,
                urlBarInfo.displayUrlBarId
            ) ?: AccessibilityHelper.findElementById(
                event?.takeIf { it.windowId == rootNode.windowId }?.source,
                urlBarInfo.displayUrlBarId
            ) ?: return siteOfFullScreenPage(packageName, rootNode)
            AppLog.d("found node",nodes.toString())
            val text = (nodes.text ?: nodes.contentDescription).toString()
            if (text.isEmpty()) return null

            val filteredUrl = filterOutUrlFromPlainText(text)
            return extractSiteInfo(filteredUrl?:text)
                .copy(isBeingTyped = nodes.isFocused, windowId = rootNode.windowId)
                .takeIf { it.domain.isNotEmpty() }
        } catch (e: Exception) {
            Log.e("WebsiteUsageTracker", "Failed to find node", e)
            return null
        }
    }

    /**
     * Only for a page that fills its window. The list of tabs and a new tab hide the address too, but
     * show no page, and the last site is then not what the user sees.
     */
    private fun siteOfFullScreenPage(packageName: String, rootNode: AccessibilityNodeInfo): SiteInfo? {
        val site = siteOfWindow[rootNode.windowId]?.takeIf { it.packageName == packageName } ?: return null
        val page = findWebPage(rootNode, WEB_PAGE_MAX_DEPTH) ?: return null
        val windowBounds = Rect().also(rootNode::getBoundsInScreen)
        val pageBounds = Rect().also(page::getBoundsInScreen)
        return site.siteInfo.takeIf { pageBounds == windowBounds }
    }

    private fun findWebPage(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (node.className?.toString() == WEB_PAGE_CLASS) return node
        if (depth == 0) return null
        return (0 until node.childCount).firstNotNullOfOrNull { index ->
            node.getChild(index)?.let { findWebPage(it, depth - 1) }
        }
    }

    /** [windowId] is the browser window that showed the address. */
    internal data class SiteInfo(
        val domain: String,
        val urlIdentifier: String,
        val isBeingTyped: Boolean = false,
        val windowId: Int = NO_WINDOW
    )
    private data class OpenSite(val packageName: String, val siteInfo: SiteInfo)
    private class SiteOnScreen(val packageName: String, val siteInfo: SiteInfo, val hasFocus: Boolean)
    private data class HourSlice(val date: String, val hour: Int, val durationMs: Long)

    /** A browser of [packageName] shows [siteInfo]. Main thread only. */
    internal fun observeWebsite(packageName: String, siteInfo: SiteInfo) {
        rememberSite(packageName, siteInfo)
        currentWindowId = siteInfo.windowId
        if (siteInfo.urlIdentifier == currentUrlIdentifier && packageName == currentPackage) return

        AppLog.d("saving session", siteInfo.urlIdentifier)
        saveSession()
        currentDomain = siteInfo.domain
        currentUrlIdentifier = siteInfo.urlIdentifier
        currentPackage = packageName
        domainStartTimeMs = if (trackingEnabled) SystemClock.uptimeMillis() else 0L
        // The new site can be one of those beside, or of their group.
        containFeatureStep { timeSitesBeside(sitesBeside) }
        emitCurrentObservation()
        saveInitialSession()
    }

    private fun emitCurrentObservation() {
        val packageName = currentPackage ?: return
        val domain = currentDomain ?: return
        val urlIdentifier = currentUrlIdentifier ?: return
        onWebsiteObserved(WebsiteObservation(packageName, domain, urlIdentifier))
    }

    private fun leaveCurrentWebsite() {
        if (currentPackage == null) return
        saveSession()
        currentPackage = null
        currentDomain = null
        currentUrlIdentifier = null
        currentWindowId = NO_WINDOW
        domainStartTimeMs = 0L
        sitesBeside = emptyList()
        onWebsiteObserved(null)
    }

    private fun pauseUsageSession() {
        domainStartTimeMs = 0L
        besideStartTimeMs = 0L
    }

    private fun resumeUsageSession() {
        if (currentPackage == null || currentDomain == null || currentUrlIdentifier == null) return
        domainStartTimeMs = SystemClock.uptimeMillis()
        saveInitialSession()
    }

    private fun splitByLocalHour(startMs: Long, endMs: Long): List<HourSlice> {
        if (endMs <= startMs) return emptyList()
        val zone = EnforcementClock.zone()
        val slices = ArrayList<HourSlice>(2)
        var cursor = startMs
        while (cursor < endMs) {
            val current = Instant.ofEpochMilli(cursor).atZone(zone)
            val nextHour = current.withMinute(0).withSecond(0).withNano(0)
                .plusHours(1).toInstant().toEpochMilli()
            val sliceEnd = minOf(endMs, nextHour.coerceAtLeast(cursor + 1))
            slices += HourSlice(
                date = TimeTools.dayKey(current.toLocalDate()),
                hour = current.hour,
                durationMs = sliceEnd - cursor
            )
            cursor = sliceEnd
        }
        return slices
    }

    private fun extractSiteInfo(urlText: String): SiteInfo {
        return try {
            var url = urlText
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "https://$url"
            }
            val uri = java.net.URI(url)
            // Text without a host is not an address, so its last dot stays.
            val domain = uri.host?.let(KeywordMatcher::siteHost)
                ?: urlText.lowercase().removePrefix("www.")

            // Keep the complete URL identifier because keyword rules can target
            // nested paths, query values, or fragments. Usage limits aggregate
            // every matching identifier later, so URL changes remain combined.
            val path = uri.rawPath.orEmpty().let { if (it == "/") "" else it }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
            val identifier = "$domain$path$query$fragment"

            SiteInfo(domain, identifier)
        } catch (e: Exception) {
            SiteInfo(urlText, urlText)
        }
    }


    private fun saveInitialSession() {
        if (!trackingEnabled) return
        val domain = currentDomain
        val identifier = currentUrlIdentifier
        val packageName = currentPackage

        if (domain != null && identifier != null && packageName != null) {
            val date = TimeTools.getCurrentDate()
            val wallNow = EnforcementClock.nowMs()
            scope.launch {
                if (!trackingEnabled) return@launch
                try {
                    // Make the row visible immediately without ever touching
                    // totalTime, so an in flight time increment is never clobbered.
                    websiteStatsDao.insertIfAbsent(
                        WebsiteStatsEntity(
                            date = date,
                            packageName = packageName,
                            urlIdentifier = identifier,
                            domain = domain,
                            totalTime = 0L,
                            lastVisited = wallNow
                        )
                    )
                    websiteStatsDao.touch(date, packageName, identifier, wallNow)
                } catch (e: Exception) {
                    Log.e("WebsiteUsageTracker", "Failed to save initial website trace", e)
                }
            }
        }
    }

    /** Stores the time of every timed site up to now. The result ends when it is stored. */
    private fun saveSession(): List<Job> {
        val saved = saveSitesBeside()
        if (!trackingEnabled) return saved
        val domain = currentDomain
        val identifier = currentUrlIdentifier
        val packageName = currentPackage
        val startTime = domainStartTimeMs

        if (domain == null || identifier == null || packageName == null || startTime <= 0) return saved

        val now = SystemClock.uptimeMillis()
        // Advance the clock so repeated commits (rechecks, leaving the browser)
        // never double count the same span.
        domainStartTimeMs = now
        return saved + listOfNotNull(storeTime(packageName, domain, identifier, now - startTime))
    }

    private fun saveSitesBeside(): List<Job> {
        val startTime = besideStartTimeMs
        if (!trackingEnabled || startTime <= 0) return emptyList()
        val now = SystemClock.uptimeMillis()
        besideStartTimeMs = now
        return sitesBeside.mapNotNull { (packageName, siteInfo) ->
            storeTime(packageName, siteInfo.domain, siteInfo.urlIdentifier, now - startTime)
        }
    }

    private fun storeTime(packageName: String, domain: String, identifier: String, durationMs: Long): Job? {
        // Conserve every slice instead of discarding short ones. Browsers like
        // Firefox change the address bar text many times a second, so the elapsed
        // time arrives in sub second pieces that must be accumulated, not dropped.
        if (durationMs <= 0) return null

        val wallNow = EnforcementClock.nowMs()
        val wallStart = (wallNow - durationMs).coerceAtMost(wallNow)
        return scope.launch {
            if (!trackingEnabled) return@launch
            try {
                splitByLocalHour(wallStart, wallNow).forEach { slice ->
                    val entity = WebsiteStatsEntity(
                        date = slice.date,
                        packageName = packageName,
                        urlIdentifier = identifier,
                        domain = domain,
                        totalTime = 0L,
                        lastVisited = wallNow
                    )
                    websiteStatsDao.insertIfAbsent(entity)
                    AppLog.d("saving session", entity.toString())
                    websiteStatsDao.addTime(
                        slice.date,
                        packageName,
                        identifier,
                        slice.hour,
                        slice.durationMs,
                        wallNow
                    )
                }
            } catch (e: Exception) {
                Log.e("WebsiteUsageTracker", "Failed to save website trace", e)
            }
        }
    }

    fun onDestroy() {
        mainHandler.removeCallbacks(heartbeat)
        mainHandler.removeCallbacks(recheck)
        // Stores the last stretch and clears the site, so a later recheck has nothing to add.
        // The scope stays alive because that store runs on it.
        leaveCurrentWebsite()
    }
}
