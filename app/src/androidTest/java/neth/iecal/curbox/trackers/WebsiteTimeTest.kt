package neth.iecal.curbox.trackers

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.ShiftedEnforcementClock
import neth.iecal.curbox.testing.ShiftedEnforcementClock.DAY_MS
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.EnforcementClock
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

/**
 * Website time must grow while a browser is in front, and stop when it is not or when the service is turned off.
 *
 * The test stores time under a made up site name in the debug app's database and deletes only
 * those rows. It turns website tracking on and puts that one setting back. No browser is opened.
 */
@RunWith(AndroidJUnit4::class)
class WebsiteTimeTest {
    @get:Rule
    val awake = AwakeScreenRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val database = AppDatabase.getInstance(context)
    private val browser = "neth.iecal.curbox.serviceoff.browser"
    private val site = "serviceoff-${UUID.randomUUID()}.invalid"

    @Before
    fun skipNearMidnight() {
        assumeTrue(
            "skipped near midnight: the use day would change during the test",
            LocalTime.now() < LocalTime.of(23, 58)
        )
    }

    @After
    fun restoreTheClock() = ShiftedEnforcementClock.restore(context)

    /** The device clock is a day ahead, so its date is not the day the limits read. */
    @Test
    fun timeIsStoredUnderTheEnforcementDateWithTheDeviceClockADayAhead() {
        ShiftedEnforcementClock.install(-DAY_MS)
        val enforcementDay = EnforcementClock.today().toString()
        onOpenSite { tracker, _ ->
            SystemClock.sleep(ON_SITE_MS)
            onMain { tracker.onDestroy() }
            assertTrue("no time stored", waitFor { storedMs() >= ON_SITE_MS })
            SystemClock.sleep(SETTLE_MS)

            assertEquals("time stored under another date", storedMs(), storedMs(enforcementDay))
        }
    }

    @Test
    fun noTimeIsAddedAfterTheServiceIsTurnedOff() = onOpenSite { tracker, _ ->
        SystemClock.sleep(ON_SITE_MS)
        onMain { tracker.onDestroy() }
        check(waitFor { storedMs() >= ON_SITE_MS }) {
            "the time on the site before shutdown was not stored: ${storedMs()}ms"
        }
        SystemClock.sleep(SETTLE_MS)
        val atShutdown = storedMs()
        check(atShutdown < HEARTBEAT_MS) { "the last stretch was stored more than once: ${atShutdown}ms" }

        SystemClock.sleep(PAST_A_HEARTBEAT_MS)

        assertEquals("website time stored after the service was turned off", atShutdown, storedMs())
    }

    @Test
    fun aSignalFromAnotherAppDoesNotStopTheTimeOfTheBrowserInFront() = onOpenSite { tracker, _ ->
        sendEventFromAnotherApp(tracker)
        instrumentation.waitForIdleSync()

        SystemClock.sleep(PAST_A_HEARTBEAT_MS)

        assertTrue("stored only ${storedMs()}ms", waitFor { storedMs() >= COUNTED_MS })
    }

    @Test
    fun timeStopsWhenTheBrowserIsNoLongerInFrontEvenWithoutASignal() = onOpenSite { _, service ->
        service.frontPackage = "neth.iecal.curbox.serviceoff.notabrowser"
        SystemClock.sleep(PAST_A_HEARTBEAT_MS)
        val afterLeaving = storedMs()

        SystemClock.sleep(PAST_A_HEARTBEAT_MS)

        assertEquals("website time stored after the browser was left", afterLeaving, storedMs())
    }

    @Test
    fun anUnknownFrontAppDoesNotStopTheTime() = onOpenSite { tracker, service ->
        service.frontPackage = null
        sendEventFromAnotherApp(tracker)
        instrumentation.waitForIdleSync()

        SystemClock.sleep(PAST_A_HEARTBEAT_MS)

        assertTrue("stored only ${storedMs()}ms", waitFor { storedMs() >= COUNTED_MS })
    }

    /** The check after the close comes before the next heartbeat, so only the window change can stop the time. */
    @Test
    fun timeGoesOnInPictureInPictureAndStopsWithTheWindowChangeThatClosesIt() = onOpenSite { tracker, service ->
        service.frontPackage = "neth.iecal.curbox.serviceoff.notabrowser"
        service.pictureInPictureWindows = setOf(WINDOW_ID)
        SystemClock.sleep(2 * PAST_A_HEARTBEAT_MS)
        assertTrue("stored only ${storedMs()}ms", waitFor { storedMs() >= 2 * COUNTED_MS })

        service.pictureInPictureWindows = emptySet()
        sendWindowChange(tracker)
        instrumentation.waitForIdleSync()
        SystemClock.sleep(SETTLE_MS)
        val atClose = storedMs()
        SystemClock.sleep(PAST_A_HEARTBEAT_MS)

        assertEquals("website time stored after the window was closed", atClose, storedMs())
        assertTrue("the last stretch was stored late", atClose >= 2 * PAST_A_HEARTBEAT_MS)
    }

    @Test
    fun timeStartsAgainWhenAVideoIsBackInPictureInPicture() = onOpenSite { tracker, service ->
        service.frontPackage = "neth.iecal.curbox.serviceoff.notabrowser"
        sendEventFromAnotherApp(tracker)
        instrumentation.waitForIdleSync()
        SystemClock.sleep(SETTLE_MS)
        val away = storedMs()

        service.pictureInPictureWindows = setOf(WINDOW_ID)
        SystemClock.sleep(2 * PAST_A_HEARTBEAT_MS)

        assertTrue("stored only ${storedMs() - away}ms more", waitFor { storedMs() - away >= COUNTED_MS })
    }

    /** Runs [test] with the made up site open in a browser in front. */
    private fun onOpenSite(test: (WebsiteUsageTracker, FrontAppService) -> Unit) {
        val trackingBefore = runBlocking { store.data.first() }.isWebsiteUsageTrackingEnabled
        runBlocking { store.updateData { it.copy(isWebsiteUsageTrackingEnabled = true) } }
        val tracker = WebsiteUsageTracker()
        val service = FrontAppService(browser)
        try {
            onMain {
                service.attach(context)
                tracker.setup(service)
                tracker.observeWebsite(browser, WebsiteUsageTracker.SiteInfo(site, site, windowId = WINDOW_ID))
            }
            test(tracker, service)
        } finally {
            // Leaving the browser clears the site, so a tracker that is still running adds nothing
            // to the rows deleted below.
            service.frontPackage = "neth.iecal.curbox.serviceoff.notabrowser"
            service.pictureInPictureWindows = emptySet()
            sendEventFromAnotherApp(tracker)
            onMain { tracker.onDestroy() }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(SETTLE_MS)
            database.openHelper.writableDatabase
                .execSQL("DELETE FROM website_stats WHERE urlIdentifier = ?", arrayOf(site))
            runBlocking { store.updateData { it.copy(isWebsiteUsageTrackingEnabled = trackingBefore) } }
        }
    }

    private fun sendEventFromAnotherApp(tracker: WebsiteUsageTracker) {
        val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        event.packageName = "com.android.systemui"
        onMain { tracker.onEvent(event) }
        AccessibilityFrameworkTestObjects.releaseEvent(event)
    }

    private fun sendWindowChange(tracker: WebsiteUsageTracker) {
        val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        tracker.onEvent(event)
        AccessibilityFrameworkTestObjects.releaseEvent(event)
    }

    private fun storedMs(): Long = database.openHelper.readableDatabase
        .query("SELECT COALESCE(SUM(totalTime), 0) FROM website_stats WHERE urlIdentifier = ?", arrayOf(site))
        .use {
            it.moveToFirst()
            it.getLong(0)
        }

    private fun storedMs(date: String): Long = database.openHelper.readableDatabase
        .query(
            "SELECT COALESCE(SUM(totalTime), 0) FROM website_stats WHERE urlIdentifier = ? AND date = ?",
            arrayOf(site, date)
        )
        .use {
            it.moveToFirst()
            it.getLong(0)
        }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun waitFor(condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(100L)
        }
        return condition()
    }

    /** A service that is not connected and reports [frontPackage] as the app in front. */
    private class FrontAppService(@Volatile var frontPackage: String?) : BaseBlockingService() {
        @Volatile var pictureInPictureWindows = emptySet<Int>()

        fun attach(context: Context) = attachBaseContext(context)

        override fun pictureInPictureWindowIds() = pictureInPictureWindows

        // No window list, so the active window decides what is on screen.
        override fun getWindows() = mutableListOf<AccessibilityWindowInfo>()

        @Suppress("DEPRECATION")
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? =
            frontPackage?.let { name -> AccessibilityNodeInfo.obtain().apply { packageName = name } }
    }

    private companion object {
        const val WINDOW_ID = 7
        const val ON_SITE_MS = 2_000L
        const val SETTLE_MS = 1_000L

        /** Less than one interval between saves, so the first save is enough. */
        const val COUNTED_MS = 14_000L

        /** The tracker's own interval between saves. */
        const val HEARTBEAT_MS = 15_000L
        const val PAST_A_HEARTBEAT_MS = 16_000L
    }
}
