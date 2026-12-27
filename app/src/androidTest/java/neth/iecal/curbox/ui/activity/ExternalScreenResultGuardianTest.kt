package neth.iecal.curbox.ui.activity

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withHint
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.gson.Gson
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.CaptureActivity
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.AppBlockerWarningScreenConfig
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.tapWhenTouchable
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.keywordBlocker.CreateKeywordGroupFragment
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.shared.WarningConfigFragment
import neth.iecal.curbox.ui.fragments.main.reducers.sync.SyncFragment
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.GuardianPassword
import neth.iecal.curbox.utils.GuardianSessionRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A result from another screen is used only while the guardian session covers it: a picked file
 * waits for the next sign-in, and a scan works in its own session only.
 *
 * The picker is stubbed, so it answers before this screen resumes. The scan screens are the real
 * ones. The user's settings are saved first and put back afterwards. A killed test process leaves the test guardian password, which is
 * [PASSWORD].
 */
@RunWith(AndroidJUnit4::class)
class ExternalScreenResultGuardianTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val preferences = context.getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
    private val credential = GuardianPassword.createCredential(PASSWORD)
    private val exported = File(context.cacheDir, "guardian_export_test.txt")
    private var originalSettings: Settings? = null
    private var originalSeenVersion = 0
    private var monitor: Instrumentation.ActivityMonitor? = null

    @Before
    fun setUp() {
        // A rotation recreates the host, which then opens its first screen again after the sign-in.
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        originalSettings = runBlocking { store.data.first() }
        originalSeenVersion = preferences.getInt(SEEN_VERSION, 0)
        // Keeps the "What's new" dialog off the screen.
        preferences.edit().putInt(SEEN_VERSION, BuildConfig.VERSION_CODE).commit()
        runBlocking { store.updateData { Settings(guardianAuthConfig = credential) } }
        exported.delete()
        GuardianSessionRegistry.resetForTest()
        assertTrue(GuardianSessionRegistry.session.authenticate(PASSWORD, credential))
    }

    @After
    fun tearDown() {
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        monitor?.let(instrumentation::removeMonitor)
        exported.delete()
        val settings = originalSettings ?: return
        preferences.edit().putInt(SEEN_VERSION, originalSeenVersion).commit()
        runBlocking { store.updateData { settings } }
        GuardianSessionRegistry.resetForTest()
    }

    @Test
    fun anExportChosenOutsideCurboxIsWrittenAfterTheGuardianSignsInAgain() {
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
                // What onUserLeaveHint does when a real picker covers the screen.
                GuardianSessionRegistry.markExternalSystemScreen()
                return Instrumentation.ActivityResult(
                    android.app.Activity.RESULT_OK,
                    Intent().setData(Uri.fromFile(exported))
                )
            }
        }
        monitor = picker
        instrumentation.addMonitor(picker)

        val host = Intent(context, FragmentActivity::class.java)
            .putExtra("fragment", CreateKeywordGroupFragment.FRAGMENT_ID)
        ActivityScenario.launch<FragmentActivity>(host).use {
            onView(withId(R.id.et_keyword)).perform(replaceText("exportedword"), closeSoftKeyboard())
            onView(withId(R.id.btn_add_keyword)).perform(click())
            onView(withId(R.id.btn_more_options)).perform(click())
            onView(withText(R.string.export_keywords)).inRoot(isPlatformPopup()).perform(click())

            onView(withHint(R.string.guardian_password_hint))
                .inRoot(isDialog())
                .perform(replaceText(PASSWORD), closeSoftKeyboard())
            assertEquals("the stub picker was not used", 1, picker.hits)
            assertFalse("exported without a guardian session", exported.exists())

            onView(withId(android.R.id.button1)).inRoot(isDialog()).tapWhenTouchable()

            val deadline = SystemClock.elapsedRealtime() + 5_000L
            while (!(exported.exists() && "exportedword" in exported.readText())) {
                assertTrue("the export never ran", SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(50L)
            }
        }
    }

    @Test
    fun aScanLongerThanTheNavigationTokenIsKeptWithoutSigningInAgain() {
        launchHost(SyncFragment.FRAGMENT_ID).use { host ->
            openWarningScanner(host)
            SystemClock.sleep(LONGER_THAN_A_NAVIGATION_TOKEN_MS)
            finishScanner("scanned-code")

            waitUntil("the scan was not saved") { warningConfig(host)?.let(::savedCodes) == 1 }
            assertSignedInAndUncovered(host)
        }
    }

    @Test
    fun comingBackFromThePairingScannerDoesNotAskForThePassword() {
        launchHost(SyncFragment.FRAGMENT_ID).use { host ->
            host.onActivity { it.findViewById<View>(R.id.btn_scan).callOnClick() }
            waitUntil("the scanner did not open") { scanner() != null }
            SystemClock.sleep(LONGER_THAN_A_NAVIGATION_TOKEN_MS)
            // A cancelled scan does not contact the sync server.
            finishScanner(null)

            waitUntil("the host did not resume") { host.state == Lifecycle.State.RESUMED }
            assertSignedInAndUncovered(host)
        }
    }

    @Test
    fun aScanLeftWithHomeEndsTheSessionAndItsResultIsDropped() {
        launchHost(SyncFragment.FRAGMENT_ID).use { host ->
            openWarningScanner(host)
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            waitUntil("the session outlived Curbox leaving the screen") { !signedIn() }

            finishScanner("scanned-by-someone-else")
            val tasks = context.getSystemService(ActivityManager::class.java).appTasks
            tasks.first().moveToFront()

            onView(withHint(R.string.guardian_password_hint))
                .inRoot(isDialog())
                .perform(replaceText(PASSWORD), closeSoftKeyboard())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).tapWhenTouchable()
            waitUntil("signing in did not work") { signedIn() }
            instrumentation.waitForIdleSync()
            assertEquals(0, savedCodes(checkNotNull(warningConfig(host))))
        }
    }

    private fun launchHost(fragmentId: String): ActivityScenario<FragmentActivity> {
        instrumentation.uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.CAMERA
        )
        return ActivityScenario.launch(
            Intent(context, FragmentActivity::class.java).putExtra("fragment", fragmentId)
        )
    }

    private fun openWarningScanner(host: ActivityScenario<FragmentActivity>) {
        host.onActivity {
            it.supportFragmentManager.beginTransaction()
                .replace(
                    R.id.fragment_holder,
                    WarningConfigFragment.newInstance(AppBlockerWarningScreenConfig())
                )
                .commitNow()
            it.findViewById<View>(R.id.btn_scan_existing_qr).callOnClick()
        }
        onView(withId(android.R.id.button1)).inRoot(isDialog()).tapWhenTouchable()
        waitUntil("the scanner did not open") { scanner() != null }
    }

    /** The scan screen, on screen or left behind. */
    private fun scanner(): CaptureActivity? {
        var found: CaptureActivity? = null
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            found = listOf(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                .flatMap(monitor::getActivitiesInStage)
                .filterIsInstance<CaptureActivity>()
                .firstOrNull { !it.isFinishing }
        }
        return found
    }

    private fun finishScanner(contents: String?) {
        val scanner = checkNotNull(scanner())
        instrumentation.runOnMainSync {
            if (contents != null) {
                scanner.setResult(
                    android.app.Activity.RESULT_OK,
                    Intent().putExtra(Intents.Scan.RESULT, contents)
                )
            }
            scanner.finish()
        }
    }

    private fun warningConfig(host: ActivityScenario<FragmentActivity>): WarningConfigFragment? {
        var fragment: WarningConfigFragment? = null
        host.onActivity {
            fragment = it.supportFragmentManager.findFragmentById(R.id.fragment_holder)
                as? WarningConfigFragment
        }
        return fragment
    }

    private fun savedCodes(fragment: WarningConfigFragment): Int =
        fragment.requireView().findViewById<ViewGroup>(R.id.qr_list_container).childCount

    private fun signedIn() = GuardianSessionRegistry.session.isAuthenticated(hasPassword = true)

    private fun assertSignedInAndUncovered(host: ActivityScenario<FragmentActivity>) {
        instrumentation.waitForIdleSync()
        assertTrue("the guardian session ended", signedIn())
        host.onActivity {
            assertEquals(View.GONE, it.findViewById<View>(R.id.guardian_content_gate).visibility)
        }
    }

    private fun waitUntil(failure: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (!condition()) {
            assertTrue(failure, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50L)
        }
    }

    private companion object {
        const val LONGER_THAN_A_NAVIGATION_TOKEN_MS = 11_000L
        const val PASSWORD = "test-password"
        const val SEEN_VERSION = "lastSeenVersionCode"
    }
}
