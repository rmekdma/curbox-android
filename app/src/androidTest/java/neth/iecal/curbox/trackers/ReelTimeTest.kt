package neth.iecal.curbox.trackers

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.ShiftedEnforcementClock
import neth.iecal.curbox.testing.ShiftedEnforcementClock.DAY_MS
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

/**
 * Short video time must grow while the video's app is in front, and stop when it is not.
 *
 * The test uses a supported app that is not installed and deletes that app's rows. No video is opened.
 */
@RunWith(AndroidJUnit4::class)
class ReelTimeTest {
    @get:Rule
    val awake = AwakeScreenRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = AppDatabase.getInstance(context)

    @Before
    fun skipWhenTheAppIsInstalled() {
        assumeTrue("$REEL_APP is installed", context.packageManager.getLaunchIntentForPackage(REEL_APP) == null)
        deleteRows()
    }

    @After
    fun restoreTheClock() = ShiftedEnforcementClock.restore(context)

    /** The device clock is a day ahead, so its date is not the day the limits read. */
    @Test
    fun timeAndCountAreStoredUnderTheEnforcementDateWithTheDeviceClockADayAhead() {
        assumeTrue("skipped near midnight", LocalTime.now() < LocalTime.of(23, 58))
        ShiftedEnforcementClock.install(-DAY_MS)
        val enforcementDay = EnforcementClock.today().toString()
        onOpenVideo { tracker, _ ->
            tracker.onReelCounted(REEL_APP)
            SystemClock.sleep(PAST_TWO_SAVES_MS)

            val stored = runBlocking { database.reelUsageStatsDao().getForDate(enforcementDay) }
                .firstOrNull { it.packageName == REEL_APP }
            assertTrue("time under the enforcement date: $stored", (stored?.totalTime ?: 0L) >= TWO_SAVES_MS)
            assertEquals("videos under the enforcement date", 1, stored?.reelCount)
        }
    }

    @Test
    fun aSignalFromAnotherAppDoesNotStopTheTimeOfTheVideoInFront() = onOpenVideo { tracker, _ ->
        sendEvent(tracker, "com.android.systemui", comparator = null)

        SystemClock.sleep(PAST_TWO_SAVES_MS)

        assertTrue("stored only ${storedMs()}ms", storedMs() >= TWO_SAVES_MS)
    }

    @Test
    fun timeStopsWhenTheAppIsNoLongerInFrontEvenWithoutASignal() = onOpenVideo { _, service ->
        service.frontPackage = "com.android.launcher3"
        SystemClock.sleep(PAST_TWO_SAVES_MS)
        val afterLeaving = storedMs()

        SystemClock.sleep(PAST_TWO_SAVES_MS)

        assertEquals("short video time stored after the app was left", afterLeaving, storedMs())
    }

    @Test
    fun timeStopsWhenTheSameAppShowsSomethingElse() = onOpenVideo { tracker, _ ->
        sendEvent(tracker, REEL_APP, comparator = null)
        val afterLeaving = storedMs()

        SystemClock.sleep(PAST_TWO_SAVES_MS)

        assertEquals("short video time stored after the video was closed", afterLeaving, storedMs())
    }

    /** Runs [test] with a short video open in the app in front. */
    private fun onOpenVideo(test: (ReelUsageTracker, FrontAppService) -> Unit) {
        val service = FrontAppService(REEL_APP)
        service.attach(context)
        val tracker = ReelUsageTracker()
        tracker.setup(service)
        try {
            sendEvent(tracker, REEL_APP, comparator = "video")
            test(tracker, service)
        } finally {
            tracker.onDestroy()
            deleteRows()
        }
    }

    private fun sendEvent(tracker: ReelUsageTracker, packageName: String, comparator: String?) {
        val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        event.packageName = packageName
        runBlocking { tracker.onEvent(event, comparator) }
        AccessibilityFrameworkTestObjects.releaseEvent(event)
    }

    private fun storedMs(): Long = database.openHelper.readableDatabase
        .query("SELECT COALESCE(SUM(totalTime), 0) FROM reel_usage_stats WHERE packageName = ?", arrayOf(REEL_APP))
        .use {
            it.moveToFirst()
            it.getLong(0)
        }

    private fun deleteRows() = database.openHelper.writableDatabase
        .execSQL("DELETE FROM reel_usage_stats WHERE packageName = ?", arrayOf(REEL_APP))

    /** A service that is not connected and reports [frontPackage] as the app in front. */
    private class FrontAppService(@Volatile var frontPackage: String?) : BaseBlockingService() {
        fun attach(context: Context) = attachBaseContext(context)

        // No window list, so the active window decides what is on screen.
        override fun getWindows() = mutableListOf<AccessibilityWindowInfo>()

        @Suppress("DEPRECATION")
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? =
            frontPackage?.let { name -> AccessibilityNodeInfo.obtain().apply { packageName = name } }
    }

    private companion object {
        const val REEL_APP = "com.myinsta.android"

        /** The tracker saves every 5 seconds. */
        const val TWO_SAVES_MS = 9_500L
        const val PAST_TWO_SAVES_MS = 11_500L
    }
}
