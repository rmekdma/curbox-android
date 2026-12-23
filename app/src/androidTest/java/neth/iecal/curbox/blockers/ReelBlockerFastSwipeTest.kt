package neth.iecal.curbox.blockers

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.ReelStatsEntity
import neth.iecal.curbox.data.models.ReelBlockerConfig
import neth.iecal.curbox.data.models.ReelCountConfig
import neth.iecal.curbox.data.models.ReelTimeConfig
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.trackers.ReelsCountTracker
import neth.iecal.curbox.ui.activity.WarningActivity
import neth.iecal.curbox.ui.overlay.ReelsOverlayManager
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.TimeTools
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalTime
import java.util.concurrent.CopyOnWriteArrayList
import neth.iecal.curbox.data.models.ReelBlocker as ReelBlockerSettings

/**
 * Counting a swiped video must not postpone the block once the daily video limit is used up.
 *
 * Each swipe is a made up event handed to [ReelsCountTracker] and then [ReelBlocker], the order
 * the accessibility service uses. The events carry a real video app's package name because the
 * tracker only counts known apps. No app is opened.
 *
 * The tests write the debug app's reel blocker settings and today's reel count, and put them back.
 * The settings go straight to the store, because a settings lock could hold back the restore.
 */
@RunWith(AndroidJUnit4::class)
class ReelBlockerFastSwipeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val reelStats = AppDatabase.getInstance(context).reelStatsDao()

    @Before
    fun skipNearMidnight() {
        assumeTrue(
            "skipped near midnight: today's reel count would change during the test",
            LocalTime.now() < LocalTime.of(23, 58)
        )
    }

    @Test
    fun aSwipeThatIsCountedStillShowsTheBlockScreen() = withUsedUpLimit {
        swipe("first clip")
        SystemClock.sleep(PAST_THE_WAIT_MS)
        val shown = service.warnings.size

        swipe("second video")

        check(tracker.getTodayCount() == SEEDED_COUNT + 1) { "the second swipe was not counted" }
        assertEquals("block screens after a counted swipe", shown + 1, service.warnings.size)
    }

    @Test
    fun theWaitAfterBackStays() = assertWaitStays("Back") { pressBack() }

    @Test
    fun theWaitAfterHomeStays() = assertWaitStays("Home") { pressHome() }

    private fun assertWaitStays(name: String, press: BaseBlockingService.() -> Unit) =
        withUsedUpLimit {
            swipe("first clip")
            SystemClock.sleep(PAST_THE_WAIT_MS)
            val shown = service.warnings.size
            onMain { service.press() }

            swipe("second video")

            assertEquals("block screens right after $name", shown, service.warnings.size)
            SystemClock.sleep(PAST_THE_WAIT_MS)
            // The same video again, so nothing is counted.
            swipe("second video")
            assertEquals("block screens once the wait after $name ended", shown + 1, service.warnings.size)
        }

    private class Reels(
        val service: RecordingService,
        val tracker: ReelsCountTracker,
        val swipe: (videoText: String) -> Unit
    )

    /** Runs [body] right after a block screen, with more videos watched today than the limit. */
    private fun withUsedUpLimit(body: Reels.() -> Unit) {
        val settingsBefore = runBlocking { store.data.first() }.reelBlockerConfig
        val today = TimeTools.getCurrentDate()
        val countBefore = runBlocking { reelStats.getCount(today) }
        runBlocking {
            reelStats.upsert(ReelStatsEntity(date = today, count = SEEDED_COUNT))
            store.updateData {
                it.copy(
                    reelBlockerConfig = ReelBlockerSettings(
                        isActive = true,
                        config = ReelBlockerConfig(
                            schedule = ReelTimeConfig.allDay(),
                            reelCount = ReelCountConfig(uniformLimit = 1)
                        )
                    )
                )
            }
        }
        lateinit var service: RecordingService
        val tracker = ReelsCountTracker()
        val blocker = ReelBlocker()
        try {
            onMain {
                service = RecordingService().apply { attach(context) }
                // Marked as visible so the tracker does not add a window from an unconnected service.
                val overlay = ReelsOverlayManager(service).apply { isOverlayVisible = true }
                tracker.setup(service, overlay) {}
                blocker.setupBlocker(service)
                blocker.setupReceivers()
            }
            // A count made before the tracker has read today's row would overwrite that row.
            check(waitFor { tracker.getTodayCount() == SEEDED_COUNT }) { "the tracker did not load today's count" }
            check(waitFor { deliver { blocker.doViewBlockerCheck(it, "probe") }; service.warnings.isNotEmpty() }) {
                "the used up limit never blocked"
            }
            Reels(service, tracker) { videoText ->
                deliver {
                    tracker.onEvent(it, videoText)
                    blocker.doViewBlockerCheck(it, videoText)
                }
            }.body()
        } finally {
            onMain {
                blocker.removeReceivers()
                tracker.onDestroy()
            }
            // The tracker stores its count in the background.
            waitFor { runBlocking { reelStats.getCount(today) } == tracker.getTodayCount() }
            runBlocking {
                if (countBefore == null) {
                    reelStats.deleteByDates(listOf(today))
                } else {
                    reelStats.upsert(ReelStatsEntity(date = today, count = countBefore))
                }
                store.updateData { it.copy(reelBlockerConfig = settingsBefore) }
            }
        }
    }

    private fun deliver(handle: (AccessibilityEvent) -> Unit) {
        val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        event.packageName = VIDEO_APP
        onMain { handle(event) }
        AccessibilityFrameworkTestObjects.releaseEvent(event)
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

    /** A service that is not connected. It records the block screens and opens none. */
    private class RecordingService : BaseBlockingService() {
        val warnings = CopyOnWriteArrayList<Intent>()

        fun attach(context: Context) = attachBaseContext(context)

        override fun startActivity(intent: Intent) {
            if (intent.component?.className == WarningActivity::class.java.name) warnings += intent
        }
    }

    private companion object {
        const val VIDEO_APP = "com.zhiliaoapp.musically"
        const val SEEDED_COUNT = 5

        /** Longer than the three seconds [ReelBlocker] waits after Back, Home or a block. */
        const val PAST_THE_WAIT_MS = 3_200L
    }
}
