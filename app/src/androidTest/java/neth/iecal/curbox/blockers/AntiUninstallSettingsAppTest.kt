package neth.iecal.curbox.blockers

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import neth.iecal.curbox.services.AppBlockerService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * With "also block the Settings app" on, an event from the Settings app sends the user Home.
 *
 * The events are made up and handed to [AntiUninstallBlocker]. No screen is opened, and the service
 * records Home presses without performing them. The device admin state is supplied by the test, so
 * this does not cover the real admin check, a real Settings screen, split screen, or whether Back
 * and Home leave Settings without flicker.
 *
 * The settings arrive in the background, so each negative case first sees the block work and then
 * waits for it to stop. The tests write the debug app's tamper protection settings and put them back.
 */
@RunWith(AndroidJUnit4::class)
class AntiUninstallSettingsAppTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val blocking = AntiUninstallConfig(
        isEnabled = true,
        mode = AntiUninstallMode.PASSWORD,
        blockSettingsApp = true
    )

    @Test
    fun openingSettingsSendsTheUserHome() = withBlocker {
        assertEquals("Home presses for one Settings event", 1, homePresses(SETTINGS))
        assertEquals("Home presses for another app", 0, homePresses("com.example.other"))
    }

    @Test
    fun withTheOptionOffSettingsStaysOpen() = assertStopsBlocking(blocking.copy(blockSettingsApp = false))

    @Test
    fun withProtectionOffSettingsStaysOpen() = assertStopsBlocking(blocking.copy(isEnabled = false))

    @Test
    fun aTimedUnlockModeDoesNotBlockSettings() =
        assertStopsBlocking(blocking.copy(mode = AntiUninstallMode.TIMED))

    @Test
    fun aCooldownModeDoesNotBlockSettings() =
        assertStopsBlocking(blocking.copy(mode = AntiUninstallMode.COOLDOWN))

    private fun assertStopsBlocking(config: AntiUninstallConfig) = withBlocker {
        save(config)
        check(waitFor { homePresses(SETTINGS) == 0 }) { "Settings was still blocked with $config" }
    }

    private class Blocking(val homePresses: (packageName: String) -> Int)

    /** Runs [body] once the blocker has loaded the blocking settings. */
    private fun withBlocker(body: Blocking.() -> Unit) {
        val before = runBlocking { store.data.first() }.antiUninstallConfig2
        val blocker = AntiUninstallBlocker(isAdminActive = { true })
        lateinit var service: RecordingService
        try {
            save(blocking)
            onMain {
                service = RecordingService().apply { attach(context) }
                blocker.setupBlocker(service)
            }
            val run = Blocking { packageName ->
                val event = AccessibilityFrameworkTestObjects.createEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                )
                event.packageName = packageName
                val pressesBefore = service.homePresses
                onMain { blocker.doAntiUninstallCheck(event) }
                AccessibilityFrameworkTestObjects.releaseEvent(event)
                service.homePresses - pressesBefore
            }
            check(waitFor { run.homePresses(SETTINGS) == 1 }) { "Settings was never blocked" }
            run.body()
        } finally {
            onMain { blocker.onDestroy() }
            save(before)
        }
    }

    private fun save(config: AntiUninstallConfig) {
        runBlocking { store.updateData { it.copy(antiUninstallConfig2 = config) } }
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

    /** A service that is not connected. It counts Home presses and performs no global action. */
    private class RecordingService : AppBlockerService() {
        var homePresses = 0

        fun attach(context: Context) = attachBaseContext(context)

        override fun pressHome() {
            homePresses++
        }

        override fun pressBack() = Unit
    }

    private companion object {
        const val SETTINGS = "com.android.settings"
    }
}
