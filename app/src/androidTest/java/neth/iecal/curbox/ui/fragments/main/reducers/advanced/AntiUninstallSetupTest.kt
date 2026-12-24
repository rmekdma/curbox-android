package neth.iecal.curbox.ui.fragments.main.reducers.advanced

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.ui.activity.FragmentActivity
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Setting up tamper protection. The "also block the Settings app" choice is offered only with the
 * password mode, and what the user picked outlives a recreated screen, such as after a rotation.
 */
@RunWith(AndroidJUnit4::class)
class AntiUninstallSetupTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = context.getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
    private var originalSeenVersion = 0

    @Before
    fun setUp() {
        originalSeenVersion = preferences.getInt(SEEN_VERSION, 0)
        // Keeps the "What's new" dialog off the screen.
        preferences.edit().putInt(SEEN_VERSION, BuildConfig.VERSION_CODE).commit()
    }

    @After
    fun tearDown() {
        preferences.edit().putInt(SEEN_VERSION, originalSeenVersion).commit()
    }

    @Test
    fun theChoiceIsOffAndShownOnlyWithThePasswordMode() {
        openScreen().use {
            choice().perform(scrollTo()).check(matches(isDisplayed())).check(matches(isNotChecked()))

            for (waitingMode in listOf(R.id.card_mode_timed, R.id.card_mode_cooldown)) {
                onView(withId(waitingMode)).perform(scrollTo(), click())
                choice().check(matches(withEffectiveVisibility(Visibility.GONE)))
            }

            onView(withId(R.id.card_mode_password)).perform(scrollTo(), click())
            choice().perform(scrollTo()).check(matches(isDisplayed()))
        }
    }

    @Test
    fun aRecreatedScreenKeepsTheChoice() {
        openScreen().use { screen ->
            choice().perform(scrollTo(), click())

            screen.recreate()

            choice().perform(scrollTo()).check(matches(isDisplayed())).check(matches(isChecked()))
        }
    }

    @Test
    fun aRecreatedScreenKeepsTheModeAndItsDays() {
        openScreen().use { screen ->
            onView(withId(R.id.card_mode_timed)).perform(scrollTo(), click())
            onView(withId(R.id.input_days)).perform(scrollTo(), replaceText("12"))

            screen.recreate()

            onView(withId(R.id.radio_mode_timed)).perform(scrollTo()).check(matches(isChecked()))
            onView(withId(R.id.radio_mode_password)).check(matches(isNotChecked()))
            onView(withId(R.id.input_days)).perform(scrollTo()).check(matches(isDisplayed())).check(matches(withText("12")))
        }
    }

    private fun openScreen(): ActivityScenario<FragmentActivity> = ActivityScenario.launch(
        Intent(context, FragmentActivity::class.java).putExtra("fragment", AntiUninstallFragment.FRAGMENT_ID)
    )

    private fun choice() = onView(withId(R.id.check_block_settings))

    private companion object {
        const val SEEN_VERSION = "lastSeenVersionCode"
    }
}
