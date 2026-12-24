package neth.iecal.curbox.ui.fragments.main.reducers.blockertools.appRules

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewAssertion
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.pressBack
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.textfield.TextInputLayout
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.data.models.GuardianAuthConfig
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.ui.activity.FragmentActivity
import neth.iecal.curbox.utils.DataStoreManager
import org.hamcrest.Matcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A rule that still points at a deleted contributor group blocks its apps until the group is
 * taken out in the rule editor. The group window changes the rule only when it is saved.
 */
@RunWith(AndroidJUnit4::class)
class DeletedContributorGroupEditorTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val preferences = context.getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
    private lateinit var originalSettings: Settings
    private var originalSeenVersion = 0

    private val target = AppRuleAppGroup("test_target", "Target", listOf("com.example.target"))
    private val kept = AppRuleAppGroup("test_kept", "Kept", listOf("com.example.kept"))
    private val deletedId = "test_deleted"

    @Before
    fun setUp() {
        originalSettings = runBlocking { store.data.first() }
        originalSeenVersion = preferences.getInt(SEEN_VERSION, 0)
        // Keeps the "What's new" dialog off the editor.
        preferences.edit().putInt(SEEN_VERSION, BuildConfig.VERSION_CODE).commit()
    }

    @After
    fun tearDown() {
        preferences.edit().putInt(SEEN_VERSION, originalSeenVersion).commit()
        runBlocking { store.updateData { originalSettings } }
    }

    @Test
    fun aDeletedGroupCanBeTakenOutOfARule() {
        val rule = rule(contributors = setOf(kept.id, deletedId))
        seed(listOf(target, kept), rule)

        openEditor(rule).use { screen ->
            awaitContributorCount(screen, 2)
            assertEquals(
                setOf(hint(kept.name), hint(context.getString(R.string.app_rules_unknown_contributor_group))),
                conditionHints(screen)
            )

            openContributorDialog(screen)
            checkInDialog(deletedRow(), matches(isChecked()))
            checkInDialog(withText(kept.name), matches(isChecked()))
            tapInDialog(deletedRow())
            tapInDialog(withText(R.string.save))
            awaitContributorCount(screen, 1)

            // Nothing is stored yet, so the same screen can still put the group back.
            openContributorDialog(screen)
            checkInDialog(deletedRow(), matches(isNotChecked()))
            tapInDialog(withText(R.string.cancel))

            saveRule(screen)
        }

        assertEquals(
            rule.copy(
                contributorGroupIds = setOf(kept.id),
                contributorGroupConditionMinutes = mapOf(kept.id to CONDITION_MINUTES)
            ),
            storedRule()
        )
    }

    @Test
    fun aDeletedGroupCanBeTakenOutWhenNoGroupIsLeft() {
        val rule = rule(contributors = setOf(deletedId), scope = AppRuleScope.allApps())
        seed(emptyList(), rule)

        openEditor(rule).use { screen ->
            awaitContributorCount(screen, 1)
            openContributorDialog(screen)
            tapInDialog(deletedRow())
            tapInDialog(withText(R.string.save))
            saveRule(screen)
        }

        assertEquals(
            rule.copy(contributorGroupIds = emptySet(), contributorGroupConditionMinutes = emptyMap()),
            storedRule()
        )
    }

    @Test
    fun savingWithoutAChangeKeepsTheDeletedGroup() {
        val rule = rule(contributors = setOf(kept.id, deletedId))
        seed(listOf(target, kept), rule)

        openEditor(rule).use { screen ->
            awaitContributorCount(screen, 2)
            saveRule(screen)
        }

        assertEquals(rule, storedRule())
    }

    @Test
    fun takingOutADeletedGroupWaitsForTheChangeDelay() {
        val rule = rule(contributors = setOf(kept.id, deletedId))
        seed(listOf(target, kept), rule, SettingsChangeDelayConfig(isEnabled = true, delayMinutes = 60))

        openEditor(rule).use { screen ->
            awaitContributorCount(screen, 2)
            openContributorDialog(screen)
            tapInDialog(deletedRow())
            tapInDialog(withText(R.string.save))
            saveRule(screen)
        }

        assertEquals(rule, storedRule())
        val requested = runBlocking { DataStoreManager(context).settingsForEditing.first() }
        assertEquals(
            setOf(kept.id),
            requested.appRuleSnapshot.appRules.single().contributorGroupIds
        )
    }

    @Test
    fun cancellingTheGroupWindowKeepsTheSelection() =
        leavingTheGroupWindowKeepsTheSelection { tapInDialog(withText(R.string.cancel)) }

    @Test
    fun goingBackFromTheGroupWindowKeepsTheSelection() =
        leavingTheGroupWindowKeepsTheSelection { onView(isRoot()).inRoot(isDialog()).perform(pressBack()) }

    private fun leavingTheGroupWindowKeepsTheSelection(leave: () -> Unit) {
        val rule = rule(contributors = setOf(kept.id))
        seed(listOf(target, kept), rule)

        openEditor(rule).use { screen ->
            awaitContributorCount(screen, 1)
            openContributorDialog(screen)
            tapInDialog(withText(kept.name))
            tapInDialog(withText(target.name))
            leave()

            openContributorDialog(screen)
            checkInDialog(withText(kept.name), matches(isChecked()))
            checkInDialog(withText(target.name), matches(isNotChecked()))
            leave()

            saveRule(screen)
        }

        assertEquals(rule, storedRule())
    }

    private fun rule(
        contributors: Set<String>,
        scope: AppRuleScope = AppRuleScope.forGroup(target.id)
    ) = AppRule(
        id = "test_rule",
        name = "Test rule",
        startMinute = 9 * 60,
        endMinute = 17 * 60,
        allowedMinutes = 30L,
        scope = scope,
        timeRanges = listOf(AppRuleTimeRange(9 * 60, 17 * 60)),
        contributorGroupIds = contributors,
        usageConditionEnabled = true,
        contributorGroupConditionMinutes = contributors.associateWith { CONDITION_MINUTES }
    )

    private fun seed(
        groups: List<AppRuleAppGroup>,
        rule: AppRule,
        delay: SettingsChangeDelayConfig = SettingsChangeDelayConfig()
    ) {
        runBlocking {
            store.updateData {
                it.copy(
                    appRuleSnapshot = AppRuleSnapshot(groups, listOf(rule)),
                    guardianAuthConfig = GuardianAuthConfig(),
                    settingsChangeDelayConfig2 = delay
                )
            }
        }
    }

    private fun storedRule(): AppRule =
        runBlocking { store.data.first() }.appRuleSnapshot.appRules.single()

    private fun openEditor(rule: AppRule): ActivityScenario<FragmentActivity> =
        ActivityScenario.launch(
            Intent(context, FragmentActivity::class.java)
                .putExtra("fragment", CreateAppRuleFragment.FRAGMENT_ID)
                .putExtra("app_rule_id", rule.id)
        )

    /** The editor fills itself after a settings read. */
    private fun awaitContributorCount(screen: ActivityScenario<FragmentActivity>, count: Int) {
        val expected = context.getString(
            R.string.app_rules_selected_count,
            context.getString(R.string.app_rules_contributor_groups),
            count
        )
        var shown: CharSequence? = null
        await("the contributor button did not show \"$expected\"") {
            screen.onActivity {
                shown = it.findViewById<TextView>(R.id.select_contributor_groups_button)?.text
            }
            shown?.toString() == expected
        }
    }

    private fun conditionHints(screen: ActivityScenario<FragmentActivity>): Set<String> {
        val hints = mutableSetOf<String>()
        screen.onActivity {
            val container = it.findViewById<ViewGroup>(R.id.contributor_group_conditions_container)
            for (index in 0 until container.childCount) {
                hints += (container.getChildAt(index) as TextInputLayout).hint.toString()
            }
        }
        return hints
    }

    private fun hint(groupName: String) =
        context.getString(R.string.app_rules_group_condition_minutes_hint, groupName)

    private fun deletedRow(): Matcher<View> = withText(R.string.app_rules_missing_contributor_item)

    private fun openContributorDialog(screen: ActivityScenario<FragmentActivity>) {
        screen.onActivity { it.findViewById<View>(R.id.select_contributor_groups_button).performClick() }
        await("the contributor group window did not open") {
            runCatching { checkInDialog(withText(R.string.cancel), matches(isDisplayed())) }.isSuccess
        }
    }

    private fun checkInDialog(view: Matcher<View>, assertion: ViewAssertion) {
        onView(view).inRoot(isDialog()).check(assertion)
    }

    private fun tapInDialog(view: Matcher<View>) {
        onView(view).inRoot(isDialog()).perform(click())
    }

    private fun saveRule(screen: ActivityScenario<FragmentActivity>) {
        screen.onActivity { it.findViewById<View>(R.id.save_rule_button).performClick() }
        await("the rule editor did not close") { screen.state == Lifecycle.State.DESTROYED }
    }

    private fun await(failure: String, met: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (!met()) {
            assertTrue(failure, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50L)
        }
    }

    private companion object {
        const val SEEN_VERSION = "lastSeenVersionCode"
        const val CONDITION_MINUTES = 10L
        const val TIMEOUT_MS = 5_000L
    }
}
