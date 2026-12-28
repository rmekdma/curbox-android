package neth.iecal.curbox.blockers

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.models.ReelBlockerConfig
import neth.iecal.curbox.data.models.ReelTimeConfig
import neth.iecal.curbox.data.models.ReelUsageConfig
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.ShiftedEnforcementClock
import neth.iecal.curbox.testing.ShiftedEnforcementClock.DAY_MS
import neth.iecal.curbox.trackers.ReelUsageTracker
import neth.iecal.curbox.ui.activity.WarningActivity
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.TimeTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import neth.iecal.curbox.data.models.ReelBlocker as ReelBlockerSettings

/**
 * A short video that repeats sends no signal, so its time limit must hold without one.
 *
 * The test uses a supported app that is not installed, deletes that app's rows and puts the short
 * video settings back. No video is opened.
 */
@RunWith(AndroidJUnit4::class)
class ReelLimitTest {
    @get:Rule
    val awake = AwakeScreenRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val dataStore = DataStoreManager(context)
    private val database = AppDatabase.getInstance(context)

    @After
    fun restoreTheClock() = ShiftedEnforcementClock.restore(context)

    /** The child moved the device clock a day ahead to get a new day. */
    @Test
    fun aLimitUsedUpOnTheEnforcementDayStillBlocksWithTheDeviceClockADayAhead() {
        ShiftedEnforcementClock.install(-DAY_MS)
        withLimit(leftMs = 0L, seedEnforcementDay = true) { service, openVideo ->
            service.lastBackPressTimeStamp = 0L
            openVideo()
            SystemClock.sleep(PAST_ONE_SAVE_MS)

            assertTrue("the moved device clock gave the used time back", service.warnings.isNotEmpty())
        }
    }

    @Test
    fun aRepeatingVideoIsBlockedWhenTheTimeLimitIsUsedUp() = withLimit(leftMs = LEFT_MS) { service, openVideo ->
        openVideo()
        assertEquals("block screens before the limit", 0, service.warnings.size)

        SystemClock.sleep(PAST_THREE_SAVES_MS)

        assertTrue("no block screen although the limit was used up", service.warnings.isNotEmpty())
    }

    @Test
    fun aUsedUpLimitStillBlocksAfterTheLanguageChanges() = withLimit(leftMs = 0L) { service, openVideo ->
        val before = Locale.getDefault()
        try {
            Locale.setDefault(if (before.language == "ko") Locale.ENGLISH else Locale.KOREA)
            openVideo()
            SystemClock.sleep(PAST_ONE_SAVE_MS)

            assertTrue("a language change gave the used time back", service.warnings.isNotEmpty())
        } finally {
            Locale.setDefault(before)
        }
    }

    /** Back goes to the focused app, so it must not be pressed for a video beside that app. */
    @Test
    fun aVideoBesideTheFocusedAppIsClosedWithHomeAndNoBack() = withLimit(leftMs = 0L) { service, openVideo ->
        service.frontPackage = "neth.iecal.curbox.reellimit.calculator"

        // The blocker waits 3 seconds after the service starts.
        service.lastBackPressTimeStamp = 0L

        openVideo()

        assertEquals("Home presses", 1, service.homes.get())
        assertEquals("Back would reach the other app", 0, service.backs.get())
    }

    private fun withLimit(
        leftMs: Long,
        // Seeds the used time under the enforcement day, whatever day the code under test reads.
        seedEnforcementDay: Boolean = false,
        act: (RecordingService, openVideo: () -> Unit) -> Unit
    ) {
        assumeTrue("$REEL_APP is installed", context.packageManager.getLaunchIntentForPackage(REEL_APP) == null)
        assumeTrue("skipped near midnight", LocalTime.now() < LocalTime.of(23, 58))
        val before = runBlocking { dataStore.settings.first() }.reelBlockerConfig
        // The limit covers every short video app, so time already used on the device counts too.
        val seedDay = if (seedEnforcementDay) EnforcementClock.today().toString() else TimeTools.getCurrentDate()
        // Above what the device clock's day holds too, so that reading that day cannot block.
        val deviceDayMs = if (seedEnforcementDay) usedOn(LocalDate.now().toString()) else 0L
        // Two minutes, so that the device day's time stays clear of the limit while the test runs.
        val spareMinutes = if (seedEnforcementDay) 2 else 1
        val limitMinutes = maxOf(usedOn(seedDay), deviceDayMs) / 60_000L + spareMinutes
        val service = RecordingService()
        val tracker = ReelUsageTracker()
        val blocker = ReelBlocker()
        runBlocking {
            val fill = limitMinutes * 60_000L - usedOn(seedDay) - leftMs
            database.reelUsageStatsDao()
                .addTime(seedDay, REEL_APP, fill, System.currentTimeMillis())
            dataStore.updateReelBlockerConfig(
                ReelBlockerSettings(
                    isActive = true,
                    config = ReelBlockerConfig(
                        schedule = ReelTimeConfig.allDay(),
                        usage = ReelUsageConfig(uniformLimit = limitMinutes)
                    )
                )
            )
        }
        try {
            instrumentation.runOnMainSync {
                service.attach(context)
                blocker.setupBlocker(service)
                blocker.setupReceivers()
            }
            SystemClock.sleep(1_000L)
            tracker.setup(service, blocker::onReelOpen)
            act(service) { openVideo(tracker, blocker) }
        } finally {
            tracker.onDestroy()
            instrumentation.runOnMainSync { blocker.removeReceivers() }
            ShiftedEnforcementClock.restore(context)
            database.openHelper.writableDatabase
                .execSQL("DELETE FROM reel_usage_stats WHERE packageName = ?", arrayOf(REEL_APP))
            runBlocking { dataStore.updateReelBlockerConfig(before) }
        }
    }

    private fun openVideo(tracker: ReelUsageTracker, blocker: ReelBlocker) {
        val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        event.packageName = REEL_APP
        runBlocking { tracker.onEvent(event, "video") }
        blocker.doViewBlockerCheck(event, "video")
        AccessibilityFrameworkTestObjects.releaseEvent(event)
    }

    private fun usedOn(date: String): Long = runBlocking {
        database.reelUsageStatsDao().getForDate(date).sumOf { it.totalTime }
    }

    /** A service that is not connected, with the video app in front. It records the block screens and opens none. */
    private class RecordingService : BaseBlockingService() {
        val warnings = CopyOnWriteArrayList<Intent>()
        val homes = AtomicInteger()
        val backs = AtomicInteger()

        @Volatile var frontPackage = REEL_APP

        override fun pressHome() {
            homes.incrementAndGet()
            super.pressHome()
        }

        override fun pressBack() {
            backs.incrementAndGet()
            super.pressBack()
        }

        fun attach(context: Context) = attachBaseContext(context)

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
        const val REEL_APP = "com.myinsta.android"
        const val LEFT_MS = 3_000L

        /** The tracker saves every 5 seconds. */
        const val PAST_THREE_SAVES_MS = 17_000L
        const val PAST_ONE_SAVE_MS = 8_000L
    }
}
