package neth.iecal.curbox.blockers

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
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
import neth.iecal.curbox.trackers.WebsiteUsageTracker
import neth.iecal.curbox.ui.activity.WarningActivity
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.TimeTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    @Before
    fun skipNearMidnight() {
        assumeTrue(
            "skipped near midnight: the use day would change during the test",
            LocalTime.now() < LocalTime.of(23, 58)
        )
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
            if (usedMs > 0L) storeUsed(usedMs)
        }
        val service = RecordingService(frontPackage)
        val tracker = WebsiteUsageTracker()
        val blocker = KeywordBlocker()
        val observations = CoroutineScope(Dispatchers.IO)
        try {
            onMain {
                service.attach(context)
                blocker.setupBlocker(service, tracker::recheckAt)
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
                tracker.setup(service) { observations.launch { blocker.onWebsiteObserved(it) } }
                tracker.observeWebsite(browser, WebsiteUsageTracker.SiteInfo(site, site))
            }
            test(service)
        } finally {
            onMain {
                tracker.onDestroy()
                blocker.removeReceivers()
            }
            SystemClock.sleep(1_000L)
            observations.cancel()
            database.openHelper.writableDatabase
                .execSQL("DELETE FROM website_stats WHERE urlIdentifier = ?", arrayOf(site))
            runBlocking {
                dataStore.updateKeywordBlockerConfig { before.keywordBlockerConfig }
                store.updateData { it.copy(isWebsiteUsageTrackingEnabled = before.isWebsiteUsageTrackingEnabled) }
            }
        }
    }

    private suspend fun storeUsed(usedMs: Long) {
        val dao = database.websiteStatsDao()
        val now = System.currentTimeMillis()
        val date = TimeTools.getCurrentDate()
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

    /** A service that is not connected, with [frontPackage] in front. It records the block screens and opens none. */
    private class RecordingService(private val frontPackage: String) : BaseBlockingService() {
        val warnings = CopyOnWriteArrayList<Intent>()
        val homes = AtomicInteger()
        val backs = AtomicInteger()

        fun attach(context: Context) = attachBaseContext(context)

        override fun pressHome() {
            homes.incrementAndGet()
            super.pressHome()
        }

        override fun pressBack() {
            backs.incrementAndGet()
            super.pressBack()
        }

        override fun startActivity(intent: Intent) {
            if (intent.component?.className == WarningActivity::class.java.name) warnings += intent
        }

        // No window list, so the active window decides what is on screen.
        override fun getWindows() = mutableListOf<AccessibilityWindowInfo>()

        @Suppress("DEPRECATION")
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? =
            AccessibilityNodeInfo.obtain().apply { packageName = frontPackage }
    }

    private companion object {
        /** The tracker saves every 15 seconds on its own. A block before that comes from the limit's own check. */
        const val BEFORE_THE_NEXT_REGULAR_SAVE_MS = 12_000L
    }
}
