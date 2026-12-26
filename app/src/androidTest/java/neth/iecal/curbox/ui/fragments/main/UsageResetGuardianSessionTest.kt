package neth.iecal.curbox.ui.fragments.main

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.provider.Settings.Secure
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.AppUsageEntity
import neth.iecal.curbox.data.db.ForegroundLaunchEntity
import neth.iecal.curbox.data.db.ForegroundSessionEntity
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.tapWhenTouchable
import neth.iecal.curbox.trackers.AppUsageTracker
import neth.iecal.curbox.ui.activity.FragmentActivity
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.appRules.AppRuleGroupsFragment
import neth.iecal.curbox.ui.fragments.main.usage.AllAppsUsageFragment
import neth.iecal.curbox.ui.fragments.main.usage.AppUsageBreakdown
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.GuardianPassword
import neth.iecal.curbox.utils.GuardianSessionRegistry
import neth.iecal.curbox.utils.UsageResetManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A usage reset confirmed after the guardian session ended does nothing. Each reset is also
 * confirmed in a valid session, so a dialog that resets nothing at all cannot pass.
 *
 * A real [AppUsageTracker] in this process does the reset that the accessibility service would do,
 * so Curbox's accessibility service must be off. The tests write the app's own database under a
 * package name of their own and delete those rows before and after. The user's settings are saved
 * first and put back afterwards. A killed test process leaves the test settings behind, including a
 * guardian password, which is [PASSWORD].
 */
@RunWith(AndroidJUnit4::class)
class UsageResetGuardianSessionTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val database = AppDatabase.getInstance(context)
    private val preferences = context.getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
    private val packageName = "neth.iecal.curbox.resetsession.used"
    private val group = AppRuleAppGroup("test_reset_session", "Reset session", listOf(packageName))
    private val credential = GuardianPassword.createCredential(PASSWORD)
    private val completions = LinkedBlockingQueue<Intent>()
    private val completionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) completions.offer(intent)
        }
    }
    private var originalSettings: Settings? = null
    private var originalSeenVersion = 0
    private var tracker: AppUsageTracker? = null

    @Before
    fun setUp() {
        assumeTrue(
            "skipped near midnight: the seeded usage must belong to the current use day",
            LocalTime.now() > LocalTime.of(0, 15) && LocalTime.now() < LocalTime.of(23, 58)
        )
        val enabled = Secure.getString(
            context.contentResolver,
            Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        check(context.packageName + "/" !in enabled) {
            "turn the Curbox accessibility service off first: $enabled"
        }
        originalSettings = runBlocking { store.data.first() }
        originalSeenVersion = preferences.getInt(SEEN_VERSION, 0)
        // Keeps the "What's new" dialog off the screen.
        preferences.edit().putInt(SEEN_VERSION, BuildConfig.VERSION_CODE).commit()
        deleteTestRows()
        runBlocking {
            store.updateData {
                Settings(
                    isAppUsageTrackingEnabled = true,
                    // The use day is then the calendar date that [today] returns.
                    useDayResetHour = 0,
                    useDayResetMinute = 0,
                    guardianAuthConfig = credential,
                    appRuleSnapshot = AppRuleSnapshot(listOf(group), emptyList())
                )
            }
        }
        seedUsage()
        ContextCompat.registerReceiver(
            context,
            completionReceiver,
            IntentFilter(UsageResetManager.ACTION_USAGE_RESET),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val service = TrackerHostService().also { it.attach(context) }
        onMain { tracker = AppUsageTracker().also { it.setup(service) } }
        GuardianSessionRegistry.resetForTest()
        assertTrue(GuardianSessionRegistry.session.authenticate(PASSWORD, credential))
    }

    @After
    fun tearDown() {
        // Not set when a check in setUp failed. Nothing was changed then.
        val settings = originalSettings ?: return
        runCatching { context.unregisterReceiver(completionReceiver) }
        tracker?.let { onMain { it.onDestroy() } }
        deleteTestRows()
        preferences.edit().putInt(SEEN_VERSION, originalSeenVersion).commit()
        runBlocking { store.updateData { settings } }
        GuardianSessionRegistry.resetForTest()
    }

    @Test
    fun aGroupResetConfirmedInAValidSessionClearsTodaysUsage() {
        openHost().use { screen ->
            openGroupResetDialog(screen)
            confirmInAValidSession()
        }
    }

    @Test
    fun aGroupResetConfirmedAfterTheSessionEndedKeepsTodaysUsage() {
        openHost().use { screen ->
            openGroupResetDialog(screen)
            confirmAfterTheSessionEnded()
        }
    }

    @Test
    fun anAppResetConfirmedInAValidSessionClearsTodaysUsage() {
        openHost().use { screen ->
            openAppResetDialog(screen)
            confirmInAValidSession()
        }
    }

    @Test
    fun anAppResetConfirmedAfterTheSessionEndedKeepsTodaysUsage() {
        openHost().use { screen ->
            openAppResetDialog(screen)
            confirmAfterTheSessionEnded()
        }
    }

    private fun openHost(): ActivityScenario<FragmentActivity> = ActivityScenario.launch(
        Intent(context, FragmentActivity::class.java)
            .putExtra("fragment", AppRuleGroupsFragment.FRAGMENT_ID)
    )

    private fun openGroupResetDialog(screen: ActivityScenario<FragmentActivity>) {
        // Found and pressed in one main thread turn, because the list is rebuilt on every refresh.
        await("the app group was not listed") {
            var pressed = false
            screen.onActivity {
                val card = it.findViewById<ViewGroup>(R.id.groups_container)?.getChildAt(0)
                pressed = card?.performLongClick() == true
            }
            pressed
        }
        awaitInDialog(context.getString(R.string.usage_reset_group_message, group.name, 1))
    }

    /** Puts the app detail screen on top the way the usage list does. */
    private fun openAppResetDialog(screen: ActivityScenario<FragmentActivity>) {
        screen.onActivity {
            it.supportFragmentManager.beginTransaction()
                .replace(
                    R.id.fragment_holder,
                    AppUsageBreakdown(
                        stat = AllAppsUsageFragment.Stat(packageName, USED_MS, 1),
                        resettableUseDayWindow = Long.MIN_VALUE..Long.MAX_VALUE
                    )
                )
                .addToBackStack(null)
                .commit()
        }
        await("the reset button did not show") {
            var pressed = false
            screen.onActivity {
                val button = it.findViewById<View>(R.id.reset_usage_button)
                pressed = button?.isShown == true && button.performClick()
            }
            pressed
        }
        awaitInDialog(context.getString(R.string.usage_reset_app_message))
    }

    private fun confirmInAValidSession() {
        assertTrue(GuardianSessionRegistry.session.isAuthenticated(hasPassword = true))

        tapConfirm()

        val completion = completions.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        assertTrue(
            "the reset did not succeed",
            completion?.getBooleanExtra(UsageResetManager.EXTRA_RESULT_OK, false) == true
        )
        assertEquals(TodaysUsage(timeMs = 0L, sessionMs = 0L, launches = 0), todaysUsage())
    }

    private fun confirmAfterTheSessionEnded() {
        onMain { GuardianSessionRegistry.markExternalSystemScreen() }
        assertFalse(GuardianSessionRegistry.session.isAuthenticated(hasPassword = true))

        tapConfirm()

        // The screen asks for the password again once the confirm dialog is gone.
        awaitInDialog(context.getString(R.string.guardian_auth_message))
        assertNull("a reset ran", completions.poll(QUIET_MS, TimeUnit.MILLISECONDS))
        assertEquals(TodaysUsage(timeMs = USED_MS, sessionMs = USED_MS, launches = 1), todaysUsage())
    }

    private fun tapConfirm() {
        onView(withId(android.R.id.button1)).inRoot(isDialog()).tapWhenTouchable()
    }

    private fun awaitInDialog(text: String) {
        await("no dialog showed \"$text\"") {
            runCatching {
                onView(withText(text)).inRoot(isDialog()).check(matches(isDisplayed()))
            }.isSuccess
        }
    }

    private fun await(failure: String, met: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (!met()) {
            assertTrue(failure, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50L)
        }
    }

    private fun seedUsage() {
        val startedAtMs = System.currentTimeMillis() - 2 * USED_MS
        runBlocking {
            database.foregroundSessionDao().insert(
                ForegroundSessionEntity(
                    useDayId = today(),
                    packageName = packageName,
                    startedAtMs = startedAtMs,
                    endedAtMs = startedAtMs + USED_MS
                )
            )
            database.foregroundLaunchDao().insert(
                ForegroundLaunchEntity(
                    useDayId = today(),
                    packageName = packageName,
                    launchedAtMs = startedAtMs
                )
            )
            database.appUsageDao().upsert(
                AppUsageEntity(
                    date = today(),
                    packageName = packageName,
                    totalTime = USED_MS,
                    launchCount = 1,
                    lastUsed = startedAtMs + USED_MS
                )
            )
        }
    }

    private fun todaysUsage(): TodaysUsage = runBlocking {
        val stored = database.appUsageDao().get(today(), packageName)
        val sessions = database.foregroundSessionDao().getForUseDay(today())
            .filter { it.packageName == packageName }
        TodaysUsage(
            timeMs = stored?.totalTime ?: 0L,
            sessionMs = sessions.sumOf { checkNotNull(it.endedAtMs) - it.startedAtMs },
            launches = stored?.launchCount ?: 0
        )
    }

    private fun deleteTestRows() {
        val db = database.openHelper.writableDatabase
        listOf("foreground_sessions", "foreground_launch_events", "app_usage_stats").forEach {
            db.execSQL("DELETE FROM $it WHERE packageName = ?", arrayOf(packageName))
        }
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun today() = LocalDate.now().toString()

    private data class TodaysUsage(val timeMs: Long, val sessionMs: Long, val launches: Int)

    /** Gives the tracker a context that receives the reset request from the screen. */
    private class TrackerHostService : BaseBlockingService() {
        fun attach(context: Context) {
            attachBaseContext(context)
        }

        // A service that is not connected has no windows to ask for.
        override fun getWindows(): MutableList<AccessibilityWindowInfo> =
            error("this test has no windows")
    }

    private companion object {
        const val PASSWORD = "reset-session-test"
        const val SEEN_VERSION = "lastSeenVersionCode"
        const val USED_MS = 5 * 60_000L
        const val TIMEOUT_MS = 10_000L
        const val QUIET_MS = 3_000L
    }
}
