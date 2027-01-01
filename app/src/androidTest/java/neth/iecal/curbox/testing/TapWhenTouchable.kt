package neth.iecal.curbox.testing

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.ViewInteraction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.platform.app.InstrumentationRegistry

/**
 * Clicks the view after its window has finished opening. Use it for a window that has just opened.
 *
 * Android drops a touch on a window that is still fading in, and Espresso does not wait for that
 * animation. The dropped press then stays down, and the system refuses every injected touch after
 * it, in later tests as well.
 *
 * Closes the keyboard first. On a screen lying on its side the keyboard covers the whole screen, so
 * it would take the touch meant for a button of a dialog that has a text field.
 */
fun ViewInteraction.tapWhenTouchable() {
    closeSoftKeyboard()
    val center = IntArray(2)
    check { view, notFound ->
        if (notFound != null) throw notFound
        view.getLocationOnScreen(center)
        center[0] += view.width / 2
        center[1] += view.height / 2
    }
    // Unlike Espresso, UiAutomation waits for window animations before it sends an event. The press
    // is cancelled and the click left to Espresso, because the window can move while this waits.
    val downTime = SystemClock.uptimeMillis()
    val pressed = inject(MotionEvent.ACTION_DOWN, downTime, center)
    inject(MotionEvent.ACTION_CANCEL, downTime, center)
    check(pressed) { "the window did not take a touch" }
    perform(click())
}

private fun inject(action: Int, downTime: Long, at: IntArray): Boolean {
    val event = MotionEvent.obtain(
        downTime, SystemClock.uptimeMillis(), action, at[0].toFloat(), at[1].toFloat(), 0
    )
    event.source = InputDevice.SOURCE_TOUCHSCREEN
    return InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true)
        .also { event.recycle() }
}
