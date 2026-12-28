package neth.iecal.curbox.ui.fragments.main.reducers.blockertools.keywordBlocker

import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.SystemClock
import android.provider.Settings
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.ui.activity.FragmentActivity
import org.junit.After
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Turning the device must not throw away an unsaved keyword list, nor a file being picked for it. */
@RunWith(AndroidJUnit4::class)
class KeywordEditorRotationTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = context.getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
    private var originalSeenVersion = 0
    private var originalAutoRotation = 1
    private var originalRotation = 0

    @Before
    fun setUp() {
        originalSeenVersion = preferences.getInt(SEEN_VERSION, 0)
        preferences.edit().putInt(SEEN_VERSION, BuildConfig.VERSION_CODE).commit()
        originalAutoRotation = Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1)
        originalRotation = Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION, 0)
    }

    @After
    fun tearDown() {
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        shell("settings put system user_rotation $originalRotation")
        shell("settings put system accelerometer_rotation $originalAutoRotation")
        preferences.edit().putInt(SEEN_VERSION, originalSeenVersion).commit()
    }

    @Test
    fun anUnsavedKeywordOutlivesARotation() {
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        ActivityScenario.launch<FragmentActivity>(
            Intent(context, FragmentActivity::class.java).putExtra("fragment", CreateKeywordGroupFragment.FRAGMENT_ID)
        ).use { screen ->
            onView(withId(R.id.et_keyword)).perform(scrollTo(), replaceText("rotated.invalid"))
            onView(withId(R.id.btn_add_keyword)).perform(scrollTo(), click())
            val before = orientationOf(screen)

            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90)
            val deadline = SystemClock.uptimeMillis() + ROTATION_TIMEOUT_MS
            while (orientationOf(screen) == before && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100L)
            assertNotEquals("the screen did not turn", before, orientationOf(screen))

            onView(withText("rotated.invalid")).check(matches(withId(R.id.tv_keyword)))
        }
    }

    private fun orientationOf(screen: ActivityScenario<FragmentActivity>): Int {
        var orientation = Configuration.ORIENTATION_UNDEFINED
        screen.onActivity { orientation = it.resources.configuration.orientation }
        return orientation
    }

    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).close()

    private companion object {
        const val SEEN_VERSION = "lastSeenVersionCode"
        const val ROTATION_TIMEOUT_MS = 5_000L
    }
}
