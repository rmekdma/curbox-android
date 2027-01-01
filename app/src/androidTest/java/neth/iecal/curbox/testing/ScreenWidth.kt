package neth.iecal.curbox.testing

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry

/**
 * Lets a test in portrait run on a screen of a given width in dp, and puts the screen back after
 * the test. Open activities only inside [during].
 */
class ScreenWidth(private val timeoutMs: Long = 10_000L) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val configuration get() = instrumentation.targetContext.resources.configuration

    /**
     * Runs [block] on a screen [widthDp] wide with a 16:9 height. Fails when the screen does not
     * reach that width.
     */
    fun during(widthDp: Int, block: () -> Unit) {
        val originalWidthDp = configuration.screenWidthDp
        // A device may already run with an override, which a plain reset would lose.
        val originalOverride = Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))
            ?.groupValues?.get(1)
        // Round up so the width in dp is not one short.
        val widthPx = (widthDp * configuration.densityDpi + 159) / 160
        try {
            shell("wm size ${widthPx}x${widthPx * 16 / 9}")
            awaitWidth(widthDp)
            block()
        } finally {
            shell("wm size ${originalOverride ?: "reset"}")
            awaitWidth(originalWidthDp)
        }
    }

    private fun awaitWidth(widthDp: Int) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (configuration.screenWidthDp != widthDp && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50L)
        }
        check(configuration.screenWidthDp == widthDp) {
            "the screen is ${configuration.screenWidthDp}dp wide, not ${widthDp}dp"
        }
    }

    /** Reads the output to the end so the command has finished before the test goes on. */
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
}
