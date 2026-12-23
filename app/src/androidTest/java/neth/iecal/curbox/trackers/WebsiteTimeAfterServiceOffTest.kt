package neth.iecal.curbox.trackers

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalTime
import java.util.UUID

/**
 * Website time must stop growing once the blocking service is turned off with a site open.
 *
 * The test stores time under a made up site name in the debug app's database and deletes only
 * those rows. It turns website tracking on and puts that one setting back. No browser is opened.
 */
@RunWith(AndroidJUnit4::class)
class WebsiteTimeAfterServiceOffTest {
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

    @Test
    fun noTimeIsAddedAfterTheServiceIsTurnedOff() {
        val trackingBefore = runBlocking { store.data.first() }.isWebsiteUsageTrackingEnabled
        runBlocking { store.updateData { it.copy(isWebsiteUsageTrackingEnabled = true) } }
        val tracker = WebsiteUsageTracker()
        try {
            onMain {
                tracker.setup(RecordingService().apply { attach(context) })
                tracker.observeWebsite(browser, WebsiteUsageTracker.SiteInfo(site, site))
            }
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
        } finally {
            // Leaving the browser clears the site, so a tracker that is still running adds nothing
            // to the rows deleted below.
            val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            event.packageName = "neth.iecal.curbox.serviceoff.notabrowser"
            onMain { tracker.onEvent(event) }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(SETTLE_MS)
            AccessibilityFrameworkTestObjects.releaseEvent(event)
            database.openHelper.writableDatabase
                .execSQL("DELETE FROM website_stats WHERE urlIdentifier = ?", arrayOf(site))
            runBlocking { store.updateData { it.copy(isWebsiteUsageTrackingEnabled = trackingBefore) } }
        }
    }

    private fun storedMs(): Long = database.openHelper.readableDatabase
        .query("SELECT COALESCE(SUM(totalTime), 0) FROM website_stats WHERE urlIdentifier = ?", arrayOf(site))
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

    /** A service that is not connected. */
    private class RecordingService : BaseBlockingService() {
        fun attach(context: Context) = attachBaseContext(context)
    }

    private companion object {
        const val ON_SITE_MS = 2_000L
        const val SETTLE_MS = 1_000L

        /** The tracker's own interval between saves. */
        const val HEARTBEAT_MS = 15_000L
        const val PAST_A_HEARTBEAT_MS = 16_000L
    }
}
