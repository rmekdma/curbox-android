package neth.iecal.curbox.blockers

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.room.InvalidationTracker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import neth.iecal.curbox.data.models.AppUsageConfig
import neth.iecal.curbox.data.models.KeywordGroup
import neth.iecal.curbox.data.models.ScheduledUsageConfig
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.FakeBrowserWindow
import neth.iecal.curbox.testing.FakeBrowserWindow.Companion.BRAVE
import neth.iecal.curbox.testing.FakeBrowserWindow.Companion.CHROME
import neth.iecal.curbox.testing.ShiftedEnforcementClock
import neth.iecal.curbox.testing.ShiftedEnforcementClock.DAY_MS
import neth.iecal.curbox.trackers.WebsiteUsageTracker
import neth.iecal.curbox.ui.activity.WarningActivity
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.TimeTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A page that stays open under a site limit must be blocked when the limit is used up, and
 * checking the limit must not keep the app busy until then.
 *
 * The test adds a site group with a made up word to the debug app's settings and stores time under
 * a made up site. It puts the group list back and deletes only its own rows. No browser is opened.
 */
@RunWith(AndroidJUnit4::class)
class SiteLimitTest {
    @get:Rule
    val awake = AwakeScreenRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val dataStore = DataStoreManager(context)
    private val database = AppDatabase.getInstance(context)
    private val browser = "neth.iecal.curbox.sitelimit.browser"
    private val site = "sitelimit-${UUID.randomUUID()}.invalid"
    private val otherSite = "sitelimit-other-${UUID.randomUUID()}.invalid"

    @Before
    fun skipNearMidnight() {
        assumeTrue(
            "skipped near midnight: the use day would change during the test",
            LocalTime.now() < LocalTime.of(23, 58)
        )
        // Stored time counts up to the minutes the hour has had, so 61 seconds need more than one.
        assumeTrue("skipped just after the hour: the stored time would not count yet", LocalTime.now().minute >= 2)
    }

    @After
    fun restoreTheClock() = ShiftedEnforcementClock.restore(context)

    /** The child moved the device clock a day ahead to get a new day. */
    @Test
    fun aLimitUsedUpOnTheEnforcementDayStillBlocksWithTheDeviceClockADayAhead() {
        ShiftedEnforcementClock.install(-DAY_MS)
        onOpenSite(limitMinutes = 1, usedMs = 61_000L, seedEnforcementDay = true) { service ->
            assertTrue(
                "the moved device clock gave the used time back",
                waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() }
            )
        }
    }

    /** The last seconds reach the limit only when they are stored under the day the limit reads. */
    @Test
    fun anOpenPageIsBlockedWhenItsLimitIsUsedUpWithTheDeviceClockADayAhead() {
        ShiftedEnforcementClock.install(-DAY_MS)
        onOpenSite(limitMinutes = 1, usedMs = 57_000L, seedEnforcementDay = true) { service ->
            assertTrue(
                "no block screen although 3 seconds were left",
                waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() }
            )
        }
    }

    /** The check is asked for at an enforcement time, so it must be waited for by that clock too. */
    @Test
    fun anOpenPageIsBlockedWhenItsLimitIsUsedUpWithTheDeviceClockADayBehind() {
        onOpenSite(
            limitMinutes = 1,
            usedMs = 57_000L,
            seedEnforcementDay = true,
            // Not before the settings are written, or the device's waiting changes would count as due.
            afterSettings = { ShiftedEnforcementClock.install(DAY_MS) }
        ) { service ->
            assertTrue(
                "no block screen although 3 seconds were left",
                waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() }
            )
        }
    }

    /** The child moved the device clock back, so only enforcement time passes the end. */
    @Test
    fun extraTimeEndsByEnforcementTimeWhileTheDeviceClockStandsBack() {
        ShiftedEnforcementClock.install(0L)
        onOpenSite(limitMinutes = 0, extraTimeMs = 2 * 60_000L) { service ->
            SystemClock.sleep(1_000L)
            assertTrue("blocked during the extra time", service.warnings.isEmpty())

            ShiftedEnforcementClock.install(10 * 60_000L)
            // The open page is looked at again, as after any settings refresh.
            context.sendBroadcast(
                Intent(KeywordBlocker.INTENT_ACTION_REFRESH_CONFIG).setPackage(context.packageName)
            )

            assertTrue(
                "no block screen although the extra time ended",
                waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() }
            )
        }
    }

    @Test
    fun anOpenPageDoesNotKeepWritingTheSettings() = onOpenSite(limitMinutes = 5) {
        SystemClock.sleep(2_000L)
        val changes = AtomicInteger(-1) // The first value is the state before any change.
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            scope.launch { store.data.collect { changes.incrementAndGet() } }
            SystemClock.sleep(5_000L)
        } finally {
            scope.cancel()
        }

        assertTrue("the settings changed ${changes.get()} times in 5 seconds", changes.get() <= 2)
    }

    @Test
    fun anOpenPageIsBlockedWhenItsLimitIsUsedUp() = onOpenSite(limitMinutes = 1, usedMs = 57_000L) { service ->
        assertTrue(
            "no block screen although 3 seconds were left",
            waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() }
        )
    }

    @Test
    fun anOpenPageIsBlockedAgainWhenItsExtraTimeEndsWithoutUsageTracking() =
        onOpenSite(limitMinutes = 0, extraTimeMs = 4_000L, trackingOn = false) { service ->
            assertTrue("blocked during the extra time", service.warnings.isEmpty())
            assertTrue(
                "no block screen although the extra time ended",
                waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() }
            )
        }

    /** Back goes to the focused app, so it must not be pressed for a browser beside that app. */
    @Test
    fun aSiteBesideTheFocusedAppIsClosedWithHomeAndNoBack() = onOpenSite(
        limitMinutes = 1,
        usedMs = 61_000L,
        frontPackage = "neth.iecal.curbox.sitelimit.calculator"
    ) { service ->
        assertTrue("Home was not pressed", waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.homes.get() > 0 })
        assertEquals("Back would reach the other app", 0, service.backs.get())
    }

    @Test
    fun aSiteBesideAnAppThatIsNoBrowserUsesUpItsLimit() {
        val beside = FakeBrowserWindow(2, CHROME, site)
        onOpenSite(
            limitMinutes = 1,
            usedMs = 57_000L,
            frontPackage = "neth.iecal.curbox.sitelimit.calculator",
            windows = listOf(beside),
            focusedWindow = null,
            onTracker = { beside.sendChange(it) }
        ) { service ->
            assertTrue("Home was not pressed", waitFor(PAST_A_REGULAR_SAVE_MS) { service.homes.get() > 0 })
        }
    }

    @Test
    fun aSiteBesideAnotherBrowserUsesUpItsLimit() = usesUpTheLimitBeside(BRAVE)

    @Test
    fun aSiteInTheOtherWindowOfTheFocusedBrowserUsesUpItsLimit() = usesUpTheLimitBeside(CHROME)

    private fun usesUpTheLimitBeside(besidePackage: String) = onOpenSite(
        limitMinutes = 1,
        usedMs = 50_000L,
        frontPackage = CHROME,
        windows = listOf(FakeBrowserWindow(1, CHROME, otherSite), FakeBrowserWindow(2, besidePackage, site)),
        onTracker = { tracker -> FakeBrowserWindow(2, besidePackage, site).sendChange(tracker) }
    ) { service ->
        SystemClock.sleep(5_000L)
        assertEquals("closed with time left", 0, service.homes.get())
        assertTrue("Home was not pressed", waitFor(2 * PAST_A_REGULAR_SAVE_MS) { service.homes.get() > 0 })
        assertEquals("Back would reach the focused window", 0, service.backs.get())
    }

    /** The limit is for the group, so its pages in two windows use it up no faster than one page. */
    @Test
    fun twoPagesOfOneGroupSideBySideAreCountedOnce() {
        val windows = listOf(FakeBrowserWindow(1, CHROME, "$site/a"), FakeBrowserWindow(2, BRAVE, "$site/b"))
        val startMs = SystemClock.elapsedRealtime()
        onOpenSite(
            limitMinutes = 5,
            frontPackage = CHROME,
            windows = windows,
            onTracker = { tracker -> windows.forEach { it.sendChange(tracker) } }
        ) {
            SystemClock.sleep(2 * PAST_A_REGULAR_SAVE_MS)
            val passedMs = SystemClock.elapsedRealtime() - startMs
            val countedMs = groupTimeMs()
            assertTrue("counted ${countedMs}ms of ${passedMs}ms", countedMs in PAST_A_REGULAR_SAVE_MS..passedMs)
        }
    }

    /** A chat or a video can report many changes a second, and each write also makes the limits read the day again. */
    @Test
    fun aBusyPageBesideDoesNotKeepWritingItsTime() {
        val beside = FakeBrowserWindow(2, BRAVE, site)
        lateinit var opened: WebsiteUsageTracker
        onOpenSite(
            limitMinutes = 5,
            frontPackage = CHROME,
            windows = listOf(FakeBrowserWindow(1, CHROME, otherSite), beside),
            onTracker = { opened = it }
        ) {
            beside.sendChange(opened)
            SystemClock.sleep(1_000L)
            val writes = AtomicInteger()
            val observer = object : InvalidationTracker.Observer("website_stats") {
                override fun onInvalidated(tables: Set<String>) {
                    writes.incrementAndGet()
                }
            }
            database.invalidationTracker.addObserver(observer)
            try {
                repeat(30) {
                    beside.sendChange(opened)
                    SystemClock.sleep(100L)
                }
            } finally {
                database.invalidationTracker.removeObserver(observer)
            }

            assertTrue("the stored time changed ${writes.get()} times in 3 seconds", writes.get() <= 4)
        }
    }

    /** A used up limit closes the page beside at once, before any more of its time is stored. */
    @Test
    fun aSiteBesideAnotherBrowserIsClosedWithHomeAndNoBack() = closesTheSiteBeside(BRAVE, BEFORE_THE_NEXT_REGULAR_SAVE_MS) { tracker, beside -> beside.sendChange(tracker) }

    @Test
    fun aSiteInTheOtherWindowOfTheFocusedBrowserIsClosedWithHomeAndNoBack() =
        closesTheSiteBeside(CHROME, BEFORE_THE_NEXT_REGULAR_SAVE_MS) { tracker, beside -> beside.sendChange(tracker) }

    /** As when the extra time of a page that stays still ends. */
    @Test
    fun aStillPageBesideAnotherBrowserIsClosedToo() = closesTheSiteBeside(BRAVE, PAST_A_REGULAR_SAVE_MS) { _, _ -> }

    /** A tap on the address bar empties it and leaves the page visible, also after the other window is tapped. */
    @Test
    fun aPageBesideWhoseAddressBarWasTappedIsClosedWhenItsExtraTimeEnds() {
        val focused = FakeBrowserWindow(1, CHROME, otherSite)
        val beside = FakeBrowserWindow(2, CHROME, site)
        lateinit var opened: RecordingService
        onOpenSite(
            limitMinutes = 1,
            usedMs = 61_000L,
            extraTimeMs = 6_000L,
            frontPackage = CHROME,
            windows = listOf(focused, beside),
            onService = { opened = it },
            onTracker = {
                beside.sendChange(it)
                val tapped = FakeBrowserWindow(beside.id, CHROME, "Search Google or type URL", barFocused = true)
                opened.browserWindows = listOf(focused, tapped)
            }
        ) { service ->
            assertEquals("closed during the extra time", 0, service.homes.get())
            assertTrue("Home was not pressed", waitFor(PAST_A_REGULAR_SAVE_MS) { service.homes.get() > 0 })
        }
    }

    /** The focused Chrome shows another site and [besidePackage] the used up one. */
    private fun closesTheSiteBeside(
        besidePackage: String,
        withinMs: Long,
        change: (WebsiteUsageTracker, FakeBrowserWindow) -> Unit
    ) {
        val beside = FakeBrowserWindow(2, besidePackage, site)
        onOpenSite(
            limitMinutes = 1,
            usedMs = 61_000L,
            frontPackage = CHROME,
            windows = listOf(FakeBrowserWindow(1, CHROME, otherSite), beside),
            onTracker = { change(it, beside) }
        ) { service ->
            assertTrue("Home was not pressed", waitFor(withinMs) { service.homes.get() > 0 })
            assertEquals("Back would reach the focused window", 0, service.backs.get())
        }
    }

    /** Home does not close picture in picture, it would only close the app in use. */
    @Test
    fun aSiteOnlyInPictureInPictureIsClosedThereWithoutHome() = onOpenSite(
        limitMinutes = 1,
        usedMs = 61_000L,
        frontPackage = "neth.iecal.curbox.sitelimit.calculator",
        pictureInPictureSites = { mapOf(7 to site, 8 to "other.invalid") }
    ) { service ->
        assertTrue("no block screen", waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() })
        assertEquals("closed windows", listOf(setOf(7)), service.closedWindows.toList())
        assertEquals("Home would close the app in use", 0, service.homes.get())
        assertEquals("Back would reach the other app", 0, service.backs.get())
    }

    @Test
    fun aVideoThatHomeTurnsIntoPictureInPictureIsClosedToo() {
        lateinit var opened: RecordingService
        onOpenSite(
            limitMinutes = 1,
            usedMs = 61_000L,
            pictureInPictureSites = { if (opened.homes.get() > 0) mapOf(7 to site) else emptyMap() },
            onService = { opened = it }
        ) { service ->
            assertTrue("no block screen", waitFor(BEFORE_THE_NEXT_REGULAR_SAVE_MS) { service.warnings.isNotEmpty() })
            assertEquals("closed windows", listOf(setOf(7)), service.closedWindows.toList())
        }
    }

    /**
     * Runs [test] with the made up site open under its own limit, of which [usedMs] is already
     * used. [extraTimeMs] is what the block screen gave just before the site was opened.
     */
    private fun onOpenSite(
        limitMinutes: Long,
        usedMs: Long = 0L,
        extraTimeMs: Long = 0L,
        trackingOn: Boolean = true,
        frontPackage: String = browser,
        pictureInPictureSites: () -> Map<Int, String> = { emptyMap() },
        // With windows the site is open where they show it, and only [onTracker] reports it.
        windows: List<FakeBrowserWindow> = emptyList(),
        focusedWindow: FakeBrowserWindow? = windows.firstOrNull(),
        onTracker: (WebsiteUsageTracker) -> Unit = {},
        onService: (RecordingService) -> Unit = {},
        // Seeds the stored time under the enforcement day, whatever day the code under test reads.
        seedEnforcementDay: Boolean = false,
        afterSettings: () -> Unit = {},
        test: (RecordingService) -> Unit
    ) {
        val before = runBlocking { store.data.first() }
        val group = KeywordGroup(
            id = UUID.randomUUID().toString(),
            name = "sitelimit",
            selectedKeywords = listOf(site),
            config = ScheduledUsageConfig(usage = AppUsageConfig(uniformLimit = limitMinutes)),
            isActive = true
        )
        runBlocking {
            store.updateData { it.copy(isWebsiteUsageTrackingEnabled = trackingOn) }
            dataStore.updateKeywordBlockerConfig {
                it.copy(isActive = true, keywordGroups = it.keywordGroups + group)
            }
            afterSettings()
            if (usedMs > 0L) {
                if (seedEnforcementDay) {
                    storeUsed(usedMs, EnforcementClock.today().toString(), EnforcementClock.nowMs())
                } else {
                    storeUsed(usedMs)
                }
            }
        }
        val service = RecordingService(frontPackage, windows, focusedWindow).also(onService)
        val tracker = WebsiteUsageTracker()
        val blocker = KeywordBlocker()
        val observations = CoroutineScope(Dispatchers.IO)
        try {
            onMain {
                service.attach(context)
                blocker.setupBlocker(service, tracker::recheckAt, pictureInPictureSites)
                blocker.setupReceivers()
            }
            SystemClock.sleep(1_000L)
            if (extraTimeMs > 0L) {
                context.sendBroadcast(
                    Intent(KeywordBlocker.INTENT_ACTION_REFRESH_KEYWORD_BLOCKER_COOLDOWN)
                        .setPackage(context.packageName)
                        .putExtra("result_id", group.id)
                        .putExtra("selected_time", extraTimeMs)
                )
                SystemClock.sleep(1_000L)
            }
            onMain {
                tracker.setup(
                    service,
                    onWebsiteSeen = { packageName, seen, hasFocus ->
                        if (!hasFocus) observations.launch { blocker.onWebsiteBeside(packageName, seen) }
                    },
                    limitGroupsOf = blocker::limitGroupsOf
                ) { observations.launch { blocker.onWebsiteObserved(it) } }
                if (windows.isEmpty()) tracker.observeWebsite(browser, WebsiteUsageTracker.SiteInfo(site, site))
            }
            onTracker(tracker)
            test(service)
        } finally {
            onMain {
                tracker.onDestroy()
                blocker.removeReceivers()
            }
            SystemClock.sleep(1_000L)
            observations.cancel()
            // Settings are put back by the real clock, so a shifted one ends nothing early.
            ShiftedEnforcementClock.restore(context)
            context.getSharedPreferences("keyword_blocker_prefs", Context.MODE_PRIVATE).let { prefs ->
                val keys = prefs.getStringSet("cooldown_keys", emptySet()).orEmpty() - group.id
                prefs.edit().remove("cooldown_${group.id}").putStringSet("cooldown_keys", keys).apply()
            }
            database.openHelper.writableDatabase
                .execSQL("DELETE FROM website_stats WHERE domain IN (?, ?)", arrayOf(site, otherSite))
            runBlocking {
                dataStore.updateKeywordBlockerConfig { before.keywordBlockerConfig }
                store.updateData { it.copy(isWebsiteUsageTrackingEnabled = before.isWebsiteUsageTrackingEnabled) }
            }
        }
    }

    private fun groupTimeMs(): Long = database.openHelper.readableDatabase
        .query("SELECT COALESCE(SUM(totalTime), 0) FROM website_stats WHERE domain = ?", arrayOf(site))
        .use {
            it.moveToFirst()
            it.getLong(0)
        }

    private suspend fun storeUsed(
        usedMs: Long,
        date: String = TimeTools.getCurrentDate(),
        now: Long = System.currentTimeMillis()
    ) {
        val dao = database.websiteStatsDao()
        dao.insertIfAbsent(
            WebsiteStatsEntity(
                date = date,
                packageName = browser,
                urlIdentifier = site,
                domain = site,
                totalTime = 0L,
                lastVisited = now
            )
        )
        dao.addTime(date, browser, site, LocalTime.now().hour, usedMs, now)
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(100L)
        }
        return condition()
    }

    /**
     * A service that is not connected, with [focusedWindow] in front, or else [frontPackage]. It records the block screens and opens none.
     */
    private class RecordingService(
        private val frontPackage: String,
        @Volatile var browserWindows: List<FakeBrowserWindow>,
        private val focusedWindow: FakeBrowserWindow?
    ) : BaseBlockingService() {
        val warnings = CopyOnWriteArrayList<Intent>()
        val homes = AtomicInteger()
        val backs = AtomicInteger()
        val closedWindows = CopyOnWriteArrayList<Set<Int>>()

        fun attach(context: Context) = attachBaseContext(context)

        override fun pressHome() {
            homes.incrementAndGet()
            super.pressHome()
        }

        override fun pressBack() {
            backs.incrementAndGet()
            super.pressBack()
        }

        override fun closePictureInPictureWindows(windowIds: Set<Int>) {
            closedWindows += windowIds
        }

        override fun startActivity(intent: Intent) {
            if (intent.component?.className == WarningActivity::class.java.name) warnings += intent
        }

        // No window list, so the active window decides what is on screen.
        override fun getWindows() = mutableListOf<AccessibilityWindowInfo>()

        override fun readAppsOnScreen(visit: (packageName: String, root: AccessibilityNodeInfo) -> Unit) =
            FakeBrowserWindow.read(browserWindows, visit)

        @Suppress("DEPRECATION")
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? =
            focusedWindow?.root() ?: object : AccessibilityNodeInfo() {
                // Fake events have no window id either, and would pass for events of this window.
                override fun getWindowId() = OTHER_APP_WINDOW_ID
            }.apply { packageName = frontPackage }
    }

    private companion object {
        /** The tracker saves every 15 seconds on its own. A block before that comes from the limit's own check. */
        const val BEFORE_THE_NEXT_REGULAR_SAVE_MS = 12_000L
        const val PAST_A_REGULAR_SAVE_MS = 18_000L
        const val OTHER_APP_WINDOW_ID = 99
    }
}
