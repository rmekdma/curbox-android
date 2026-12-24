package neth.iecal.curbox.trackers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings.Secure
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.blockers.AppRuleBlocker
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.ForegroundSessionEntity
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.UsageResetManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A usage reset that is still running when the decision worker takes over must not leave the
 * tracker holding a session, or shutdown stores time nobody used.
 *
 * The reset writer only uses the app's own database, so these tests write there under package
 * names of their own and delete those rows before and after. Settings have no test store, so the
 * user's settings are saved first and put back afterwards. A killed test process leaves the test
 * settings behind. Curbox's accessibility service must be off.
 */
@RunWith(AndroidJUnit4::class)
class UsageResetAcrossHandoffTest {
    /** The tracker opens no session while the screen is off. */
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val database = AppDatabase.getInstance(context)
    private val service = RecordingService().also { it.attach(context) }
    private val visible = "neth.iecal.curbox.resethandoff.visible"
    private val hidden = "neth.iecal.curbox.resethandoff.hidden"
    private lateinit var original: Settings
    private var tracker: AppUsageTracker? = null

    @Before
    fun setUp() {
        assumeTrue(
            "skipped near midnight: the use day would change during the test",
            LocalTime.now() < LocalTime.of(23, 58)
        )
        val enabled = Secure.getString(
            context.contentResolver,
            Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        check(context.packageName + "/" !in enabled) {
            "turn the Curbox accessibility service off first: $enabled"
        }
        original = runBlocking { store.data.first() }
        deleteTestRows()
        runBlocking {
            store.updateData {
                Settings(
                    isAppUsageTrackingEnabled = true,
                    // The use day is then the calendar date that [today] returns.
                    useDayResetHour = 0,
                    useDayResetMinute = 0
                )
            }
        }
    }

    @After
    fun tearDown() {
        destroyTracker()
        deleteTestRows()
        // Not set when a check in setUp failed. Nothing was changed then.
        if (::original.isInitialized) runBlocking { store.updateData { original } }
    }

    @Test
    fun theResetAppGetsNoUsageForTheTimeAfterTheHandoff() {
        startTrackerShowing(visible)

        val completion = resetWhileTheWorkerTakesOver(visible)
        // An open row counts as used up to now while the service runs.
        assertEquals("session time right after the reset", 0L, sessionMs(visible))
        Thread.sleep(UNUSED_MS)
        destroyTracker()

        assertTrue("the reset failed", completion.getBooleanExtra(UsageResetManager.EXTRA_RESULT_OK, false))
        assertTrue(
            "the worker was not asked to look at the screen again",
            service.sentBroadcasts.any { it.action == AppRuleBlocker.INTENT_ACTION_REFRESH_APP_RULES }
        )
        assertEquals("stored usage after the reset", 0L, storedUsageMs(visible))
        assertEquals("stored session time after the reset", 0L, sessionMs(visible))
    }

    @Test
    fun anotherVisibleAppIsNotChargedAfterTheHandoff() {
        val shownAt = startTrackerShowing(visible)
        Thread.sleep(USED_MS)

        resetWhileTheWorkerTakesOver(hidden)
        val handedOffBy = System.currentTimeMillis()
        Thread.sleep(UNUSED_MS)
        destroyTracker()

        val longestPossible = handedOffBy - shownAt
        val stored = storedUsageMs(visible)
        assertTrue("stored $stored ms, used $USED_MS ms or more", stored >= USED_MS)
        assertTrue("stored $stored ms, at most $longestPossible ms passed", stored <= longestPossible)
        assertEquals(stored, sessionMs(visible))
    }

    /** Returns the wall time right before the tracker saw [packageName]. */
    private fun startTrackerShowing(packageName: String): Long {
        val started = AppUsageTracker()
        var shownAt = 0L
        onMain {
            started.setup(service)
            tracker = started
            val event = AccessibilityFrameworkTestObjects.createEvent(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            )
            event.packageName = packageName
            try {
                shownAt = System.currentTimeMillis()
                started.onEvent(event)
            } finally {
                AccessibilityFrameworkTestObjects.releaseEvent(event)
            }
        }
        check(sessions(packageName).size == 1) { "the tracker opened no session" }
        return shownAt
    }

    /**
     * Delivers the reset request and queues the handoff behind it on the main looper. The
     * tracker's reset writer posts its result there later, so the handoff always runs between
     * them. Returns the completion broadcast.
     */
    private fun resetWhileTheWorkerTakesOver(packageName: String): Intent {
        val receiver = service.receiverFor(UsageResetManager.ACTION_USAGE_RESET_REQUEST)
        val request = Intent(UsageResetManager.ACTION_USAGE_RESET_REQUEST)
            .putStringArrayListExtra(UsageResetManager.EXTRA_PACKAGES, arrayListOf(packageName))
            .putExtra(UsageResetManager.EXTRA_REQUEST_ID, packageName)
        var handoff: Result<Unit>? = null
        onMain {
            receiver.onReceive(context, request)
            // A throw here would kill the process and leave the test settings behind.
            Handler(Looper.getMainLooper()).post {
                handoff = runCatching {
                    checkNotNull(tracker).handoffForegroundOwnershipToDecisionWorker()
                }
            }
        }
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        var completion: Intent? = null
        while (completion == null) {
            check(SystemClock.elapsedRealtime() < deadline) { "the reset did not finish" }
            Thread.sleep(20L)
            completion = service.sentBroadcasts.firstOrNull {
                it.action == UsageResetManager.ACTION_USAGE_RESET
            }
        }
        onMain { } // the handoff and the rest of the completion ran before this
        checkNotNull(handoff) { "the handoff did not run" }.getOrThrow()
        return completion
    }

    private fun destroyTracker() {
        tracker?.let { onMain { it.onDestroy() } }
        tracker = null
    }

    private fun deleteTestRows() {
        val db = database.openHelper.writableDatabase
        listOf("foreground_sessions", "foreground_launch_events", "app_usage_stats").forEach {
            db.execSQL("DELETE FROM $it WHERE packageName IN (?, ?)", arrayOf(visible, hidden))
        }
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun today() = LocalDate.now().toString()

    private fun sessions(packageName: String): List<ForegroundSessionEntity> = runBlocking {
        database.foregroundSessionDao().getForUseDay(today())
            .filter { it.packageName == packageName }
    }

    private fun sessionMs(packageName: String): Long = sessions(packageName).sumOf {
        checkNotNull(it.endedAtMs) { "a session was left open: $it" } - it.startedAtMs
    }

    private fun storedUsageMs(packageName: String): Long = runBlocking {
        database.appUsageDao().getForPackage(packageName).sumOf { it.totalTime }
    }

    private class RecordingService : BaseBlockingService() {
        val sentBroadcasts = CopyOnWriteArrayList<Intent>()
        private val receivers = CopyOnWriteArrayList<Pair<BroadcastReceiver, IntentFilter>>()

        fun attach(context: Context) {
            attachBaseContext(context)
        }

        fun receiverFor(action: String): BroadcastReceiver =
            checkNotNull(receivers.firstOrNull { it.second.hasAction(action) }) {
                "no receiver for $action"
            }.first

        // ContextCompat reaches one of these by API level.
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
            record(receiver, filter)
            return super.registerReceiver(receiver, filter)
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            flags: Int
        ): Intent? {
            record(receiver, filter)
            return super.registerReceiver(receiver, filter, flags)
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: Handler?
        ): Intent? {
            record(receiver, filter)
            return super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: Handler?,
            flags: Int
        ): Intent? {
            record(receiver, filter)
            return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
        }

        private fun record(receiver: BroadcastReceiver?, filter: IntentFilter?) {
            if (receiver != null && filter != null) receivers += receiver to filter
        }

        override fun sendBroadcast(intent: Intent) {
            sentBroadcasts += Intent(intent)
        }

        // A failed window query makes the tracker use the package of the event.
        override fun getWindows(): MutableList<AccessibilityWindowInfo> =
            error("this test has no windows")
    }

    private companion object {
        const val USED_MS = 500L
        const val UNUSED_MS = 1_500L
        const val WAIT_MS = 10_000L
    }
}
