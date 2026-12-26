package neth.iecal.curbox.trackers

import neth.iecal.curbox.utils.AppLog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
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
import neth.iecal.curbox.utils.TimeTools
import java.time.Instant
import java.time.ZoneId
import kotlin.text.endsWith
import kotlin.text.substring

class WebsiteUsageTracker {

    companion object {
        // Flush the running session this often so time is recorded even when a
        // browser (e.g. Firefox/GeckoView) does not fire a url change or leave
        // event that would otherwise trigger a commit.
        private const val HEARTBEAT_MS = 15_000L
    }

    private lateinit var service: BaseBlockingService
    private lateinit var websiteStatsDao: WebsiteStatsDao
    private val scope = featureScope(Dispatchers.IO)

    // All timing state is read and written on the main thread (accessibility
    // events, the heartbeat and rechecks all post here) so it never races.
    // currentPackage is also read by the event worker, to skip its check while no site is open.
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var currentPackage: String? = null
    private var currentDomain: String? = null
    private var currentUrlIdentifier: String? = null
    private var domainStartTimeMs: Long = 0L
    private var onWebsiteObserved: (WebsiteObservation?) -> Unit = {}
    private var onWebsiteSeen: (urlIdentifier: String) -> Unit = {}

    @Volatile private var trackingEnabled = true

    private val heartbeat = object : Runnable {
        override fun run() {
            saveSession()
            scope.launch { containFeatureStep { endSiteIfLeft(); startSiteOnScreen() } }
            mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    /**
     * [onWebsiteSeen] gets every read of the front browser's address, on the reading thread, also
     * when the address did not change or usage tracking is off, but not while the user types it.
     * [onWebsiteObserved] gets changes only.
     */
    fun setup(
        service: BaseBlockingService,
        onWebsiteSeen: (urlIdentifier: String) -> Unit = {},
        onWebsiteObserved: (WebsiteObservation?) -> Unit = {}
    ) {
        this.service = service
        this.onWebsiteSeen = onWebsiteSeen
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

    /** Saves the time of the open site and reports the site again at [timeMs], in place of an earlier request. */
    fun recheckAt(timeMs: Long) {
        mainHandler.removeCallbacks(recheck)
        mainHandler.postDelayed(recheck, timeMs - System.currentTimeMillis())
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

            val normalizedHost = host.removePrefix("www.")
            val path = uri.rawPath.orEmpty().let { if (it == "/") "" else it }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
            return "$normalizedHost$path$query$fragment"
        }

        return null
    }
    fun onEvent(event: AccessibilityEvent?) {
        if (event == null) return
        
        val packageName = event.packageName?.toString() ?: return
        
        if (!URL_BAR_ID_LIST.containsKey(packageName)) {
            endSiteIfLeft()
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
        val frontPackage = frontNode?.packageName?.toString()

        AppLog.d("w source node",event.source.toString())
        val siteInfo = when {
            frontPackage == packageName -> readSite(packageName, frontNode, event)
            // The focused browser wins. Two sites on screen would otherwise take turns.
            frontPackage != null && URL_BAR_ID_LIST.containsKey(frontPackage) -> null
            else -> service.readWindowOf(packageName) { readSite(packageName, it, event) }
        } ?: return
        // The listener goes Back, which would hit the other app when this browser is not in front.
        if (frontPackage == packageName) reportSeen(siteInfo)
        mainHandler.post { observeWebsite(packageName, siteInfo) }
    }

    /**
     * A keyboard, a notification or the clock also send events, so an event from another app alone
     * does not mean the browser was left.
     */
    private fun endSiteIfLeft() {
        val sitePackage = currentPackage ?: return
        if (!service.hasLeft(sitePackage)) return
        mainHandler.post { if (currentPackage == sitePackage) leaveCurrentWebsite() }
    }

    /** Coming back to a page that stays still sends no browser event that would start its time again. */
    private fun startSiteOnScreen() {
        val frontNode = service.rootInActiveWindow
        val frontPackage = frontNode?.packageName?.toString()
        var site: Pair<String, SiteInfo>? = null
        if (frontPackage != null && URL_BAR_ID_LIST.containsKey(frontPackage)) {
            site = readSite(frontPackage, frontNode, event = null)?.let { frontPackage to it }
        } else {
            val timedPackage = currentPackage
            service.readAppsOnScreen { packageName, root ->
                // With two browsers beside another app, the one already timed stays.
                if (site == null || packageName == timedPackage) {
                    readSite(packageName, root, event = null)?.let { site = packageName to it }
                }
            }
        }
        val (packageName, siteInfo) = site ?: return
        if (service.hasLeft(packageName)) return
        mainHandler.post { observeWebsite(packageName, siteInfo) }
    }

    /**
     * Reads the address bar of the browser in front again and reports it to onWebsiteSeen only.
     * Does nothing before [setup] or when no supported browser is in front. Returns at once.
     */
    fun rereadFrontWebsite() {
        if (!::service.isInitialized) return
        scope.launch {
            val rootNode = service.rootInActiveWindow ?: return@launch
            val packageName = rootNode.packageName?.toString() ?: return@launch
            val siteInfo = readSite(packageName, rootNode, event = null) ?: return@launch
            reportSeen(siteInfo)
        }
    }

    private fun reportSeen(siteInfo: SiteInfo) {
        // Half of an allowed address looks like another site, so going Back would stop the typing.
        if (!siteInfo.isBeingTyped) onWebsiteSeen(siteInfo.urlIdentifier)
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
                event?.source,
                urlBarInfo.displayUrlBarId
            ) ?: return null
            AppLog.d("found node",nodes.toString())
            val text = (nodes.text ?: nodes.contentDescription).toString()
            if (text.isEmpty()) return null

            val filteredUrl = filterOutUrlFromPlainText(text)
            return extractSiteInfo(filteredUrl?:text)
                .copy(isBeingTyped = nodes.isFocused)
                .takeIf { it.domain.isNotEmpty() }
        } catch (e: Exception) {
            Log.e("WebsiteUsageTracker", "Failed to find node", e)
            return null
        }
    }

    internal data class SiteInfo(
        val domain: String,
        val urlIdentifier: String,
        val isBeingTyped: Boolean = false
    )
    private data class HourSlice(val date: String, val hour: Int, val durationMs: Long)

    /** A browser of [packageName] shows [siteInfo]. Main thread only. */
    internal fun observeWebsite(packageName: String, siteInfo: SiteInfo) {
        if (siteInfo.urlIdentifier == currentUrlIdentifier && packageName == currentPackage) return

        AppLog.d("saving session", siteInfo.urlIdentifier)
        saveSession()
        currentDomain = siteInfo.domain
        currentUrlIdentifier = siteInfo.urlIdentifier
        currentPackage = packageName
        domainStartTimeMs = if (trackingEnabled) SystemClock.uptimeMillis() else 0L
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
        domainStartTimeMs = 0L
        onWebsiteObserved(null)
    }

    private fun pauseUsageSession() {
        domainStartTimeMs = 0L
    }

    private fun resumeUsageSession() {
        if (currentPackage == null || currentDomain == null || currentUrlIdentifier == null) return
        domainStartTimeMs = SystemClock.uptimeMillis()
        saveInitialSession()
    }

    private fun splitByLocalHour(startMs: Long, endMs: Long): List<HourSlice> {
        if (endMs <= startMs) return emptyList()
        val zone = ZoneId.systemDefault()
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
            val domain = (uri.host ?: urlText).lowercase().removePrefix("www.")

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
            val wallNow = System.currentTimeMillis()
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

    private fun saveSession() {
        if (!trackingEnabled) return
        val domain = currentDomain
        val identifier = currentUrlIdentifier
        val packageName = currentPackage
        val startTime = domainStartTimeMs

        if (domain == null || identifier == null || packageName == null || startTime <= 0) return

        val now = SystemClock.uptimeMillis()
        val durationMs = now - startTime
        // Advance the clock so repeated commits (rechecks, leaving the browser)
        // never double count the same span.
        domainStartTimeMs = now

        // Conserve every slice instead of discarding short ones. Browsers like
        // Firefox change the address bar text many times a second, so the elapsed
        // time arrives in sub second pieces that must be accumulated, not dropped.
        if (durationMs <= 0) return

        val wallNow = System.currentTimeMillis()
        val wallStart = (wallNow - durationMs).coerceAtMost(wallNow)
        scope.launch {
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
