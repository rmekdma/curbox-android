package neth.iecal.curbox.ui.activity

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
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
import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.testing.tapWhenTouchable
import neth.iecal.curbox.ui.fragments.main.reducers.blockertools.keywordBlocker.CreateKeywordGroupFragment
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
 * A file picked in a screen outside Curbox is used only after the guardian signs in again.
 *
 * The picker is stubbed, so it answers before this screen resumes. The user's settings are saved
 * first and put back afterwards. A killed test process leaves the test guardian password, which is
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

    private companion object {
        const val PASSWORD = "test-password"
        const val SEEN_VERSION = "lastSeenVersionCode"
    }
}
