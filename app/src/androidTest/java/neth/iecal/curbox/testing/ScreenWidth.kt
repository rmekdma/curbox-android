package neth.iecal.curbox.testing

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry

/**
 * Lets a test run in portrait on a screen of a given width in dp, and puts the size and the
 * rotation settings back after the test. Open activities only inside [during].
 */
class ScreenWidth {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val configuration get() = instrumentation.targetContext.resources.configuration

    /**
     * Runs [block] on a screen [widthDp] wide with a 16:9 height. Fails when the screen does not
     * reach that width.
     */
    fun during(widthDp: Int, block: () -> Unit) {
        // Freezing the rotation writes these settings, and unfreezing would turn auto-rotate on.
        val originalRotation = listOf("user_rotation", "accelerometer_rotation")
            .associateWith { shell("settings get system $it").trim() }
        // A device may already run with an override, which a plain reset would lose.
        val originalOverride = Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))
            ?.groupValues?.get(1)
        // Round up so the width in dp is not one short.
        val widthPx = (widthDp * configuration.densityDpi + 159) / 160
        try {
            // A device lying on its side would give this width to the height.
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            shell("wm size ${widthPx}x${widthPx * 16 / 9}")
            awaitWidth(widthDp)
            block()
        } finally {
            shell("wm size ${originalOverride ?: "reset"}")
            originalRotation.forEach { (name, value) ->
                shell(if (value == "null") "settings delete system $name" else "settings put system $name $value")
            }
        }
    }

    private fun awaitWidth(widthDp: Int) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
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

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
