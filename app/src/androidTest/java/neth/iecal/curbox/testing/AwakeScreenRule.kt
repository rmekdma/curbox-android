package neth.iecal.curbox.testing

import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource

/**
 * Wakes the screen and dismisses a keyguard without a credential before each test.
 *
 * An activity cannot reach RESUMED while the device sleeps, so a test that launches one fails on
 * an idle device. Fails the test when the screen does not turn on within [timeoutMs]. Changes no
 * device setting: the screen times out again as usual.
 */
class AwakeScreenRule(private val timeoutMs: Long = 5_000L) : ExternalResource() {
    override fun before() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        val power = instrumentation.targetContext.getSystemService(PowerManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!power.isInteractive && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50L)
        }
        check(power.isInteractive) { "the screen did not turn on within ${timeoutMs}ms" }
    }

    private fun shell(command: String) {
        // Read the output to the end so the command has finished before the test goes on.
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command)
            .let { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            }
    }
}
