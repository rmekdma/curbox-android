package neth.iecal.curbox.ui.activity

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.R
import neth.iecal.curbox.blockers.AppRuleBlocker
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.ui.fragments.main.usage.AllAppsUsageFragment
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The screens while settings.json cannot be read.
 *
 * A live process keeps the last value it read, so the file must already be broken when the test
 * process starts. A run without `-e brokenSettings true` skips. Run ONE method per process:
 *
 * ```
 * printf '{"todoAwardLedger":5}' > broken.json
 * adb push broken.json /data/local/tmp/broken.json
 * adb shell run-as neth.iecal.curbox.debug cp /data/local/tmp/broken.json files/datastore/settings.json
 * adb shell am instrument -w -e brokenSettings true \
 *   -e class neth.iecal.curbox.ui.activity.SettingsUnreadableScreensTest#<method> \
 *   neth.iecal.curbox.debug.test/neth.iecal.curbox.testing.CurboxTestRunner
 * ```
 *
 * The `mainScreen` methods overwrite the file with `{}`. Back up the device settings first.
 */
@RunWith(AndroidJUnit4::class)
class SettingsUnreadableScreensTest {
    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settingsFile = File(context.filesDir, "datastore/settings.json")

    @Before
    fun requireABrokenFileThatThisProcessHasNotRead() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("brokenSettings") == "true")
        assertThrows(
            "Break settings.json before the test process starts",
            IOException::class.java
        ) { runBlocking { DataStoreManager(context).settings.first() } }
    }

    @Test
    fun mainScreenShowsNoContentUntilTheFileCanBeReadAgain() {
        val broken = settingsFile.readBytes()
        ActivityScenario.launch<FragmentActivity>(mainScreen()).use { scenario ->
            fun assertUnreadable() = scenario.onActivity {
                assertNotNull(it.findViewById<View>(R.id.settings_unreadable_retry))
                assertNull(it.findViewById<View>(R.id.fragment_holder))
                assertTrue(it.supportFragmentManager.fragments.isEmpty())
            }
            assertUnreadable()

            scenario.recreate()
            assertUnreadable()

            scenario.onActivity { it.findViewById<View>(R.id.settings_unreadable_retry).performClick() }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            SystemClock.sleep(1_000L)
            assertUnreadable()
            assertArrayEquals(broken, settingsFile.readBytes())

            settingsFile.writeText("{}")
            scenario.onActivity { it.findViewById<View>(R.id.settings_unreadable_retry).performClick() }
            awaitTabs(scenario)
        }
    }

    @Test
    fun mainScreenRecreatedAfterTheFileIsFixedOpensTheTabs() {
        ActivityScenario.launch<FragmentActivity>(mainScreen()).use { scenario ->
            scenario.onActivity {
                assertNotNull(it.findViewById<View>(R.id.settings_unreadable_retry))
            }
            settingsFile.writeText("{}")
            // Not scenario.recreate(): it waits for RESUMED, and the usage tab opens the
            // onboarding screen on top while accessibility is off, as it is in a test run.
            scenario.onActivity { it.recreate() }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            awaitTabs(scenario)
        }
    }

    @Test
    fun approvalScreenOffersNoApprovalAndSaysWhy() {
        val broken = settingsFile.readBytes()
        val open = AppRuleBlocker.createGuardianApprovalIntent(
            context = context,
            packageName = context.packageName,
            denials = listOf(AppRuleGuardianDenial("test_rule", "Test Rule", "Daily limit reached"))
        )
        ActivityScenario.launch<GuardianApprovalActivity>(open).use { scenario ->
            val expected = context.getString(R.string.settings_unreadable_title)
            await { done ->
                scenario.onActivity {
                    val message = it.findViewById<TextView>(R.id.approval_confirmation_message)
                    done(message.visibility == View.VISIBLE && message.text.toString() == expected)
                }
            }
            scenario.onActivity {
                listOf(
                    R.id.approval_add_time,
                    R.id.approval_use_accumulated_time,
                    R.id.approval_skip_rule,
                    R.id.approval_confirmation_retry,
                    R.id.approval_contributor_apps
                ).forEach { id -> assertEquals(View.GONE, it.findViewById<View>(id).visibility) }
            }
            assertArrayEquals(broken, settingsFile.readBytes())
        }
    }

    @Test
    fun appPickerClosesInsteadOfCrashing() {
        val broken = settingsFile.readBytes()
        ActivityScenario.launch<SelectAppsActivity>(
            Intent(context, SelectAppsActivity::class.java)
        ).use { scenario ->
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            while (scenario.state != Lifecycle.State.DESTROYED &&
                SystemClock.elapsedRealtime() < deadline
            ) SystemClock.sleep(50L)
            assertEquals(Lifecycle.State.DESTROYED, scenario.state)
            assertArrayEquals(broken, settingsFile.readBytes())
        }
    }

    private fun mainScreen() = Intent(context, FragmentActivity::class.java)
        .putExtra("fragment", AllAppsUsageFragment.FRAGMENT_ID)

    private fun awaitTabs(scenario: ActivityScenario<FragmentActivity>) = await { done ->
        scenario.onActivity {
            done(
                it.findViewById<View>(R.id.bottom_nav) != null &&
                    it.supportFragmentManager.fragments.isNotEmpty() &&
                    it.findViewById<View>(R.id.guardian_content_gate).visibility == View.GONE
            )
        }
    }

    private fun await(check: ((Boolean) -> Unit) -> Unit) {
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        var met = false
        while (!met && SystemClock.elapsedRealtime() < deadline) {
            check { met = it }
            if (!met) SystemClock.sleep(50L)
        }
        assertTrue("The screen did not reach the expected state", met)
    }
}
