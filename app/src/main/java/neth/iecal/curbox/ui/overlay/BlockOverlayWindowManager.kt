package neth.iecal.curbox.ui.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import neth.iecal.curbox.R
import neth.iecal.curbox.domain.apprules.BlockOverlayWindows

/**
 * Window and key rules of the block overlay, kept apart from the view so they can be tested
 * without a device.
 */
internal object BlockOverlaySpec {
    /**
     * Not NOT_FOCUSABLE: the overlay must hold input focus, otherwise Back and keyboard keys go
     * to the denied app underneath. NOT_TOUCH_MODAL keeps touches outside the overlay, for
     * example on the other half of a split screen, going to the app that is shown there.
     * ALT_FOCUSABLE_IM keeps the overlay from pulling the keyboard onto itself.
     */
    const val WINDOW_FLAGS: Int =
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM

    /**
     * Back is swallowed so the child cannot use it to move around the blocked app. Volume keys
     * are left to the system: with focus on the overlay they never reach the app, and the
     * system still changes the volume. Everything else is also left alone.
     */
    fun consumesKey(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_BACK
}

/**
 * Draws one TYPE_ACCESSIBILITY_OVERLAY window per covered package. The window has no task, so
 * covering an app never starts an activity that the OEM window manager could displace.
 *
 * [boundsFor] returns the area of the app's own window, or null when the app fills the screen
 * or its bounds cannot be read. Null covers the whole screen, which fails closed.
 *
 * [reasonFor] returns why the app is denied, or null for none. It is read on every show, so a
 * refreshed cover follows the latest denial. A throwing provider costs the text, never the cover.
 *
 * [onHidden] runs after a cover is hidden, even if removing its window failed.
 * A [show] that fails while refreshing drops the old window and rethrows, so the next [show] adds a new one.
 * Main thread only.
 */
class BlockOverlayWindowManager(
    private val context: Context,
    private val boundsFor: (String) -> Rect?,
    private val reasonFor: (String) -> CharSequence?,
    private val onHidden: (String) -> Unit = {}
) : BlockOverlayWindows {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val views = mutableMapOf<String, BlockOverlayView>()

    override fun show(packageName: String) {
        val params = layoutParams(boundsFor(packageName))
        val reason = reasonFor(packageName)
        val existing = views[packageName]
        if (existing != null) {
            try {
                existing.setReason(reason)
                windowManager.updateViewLayout(existing, params)
            } catch (error: Throwable) {
                // The window may be gone already. Keeping the entry would make every later show
                // refresh a view that is not on screen, so the cover would never come back.
                views.remove(packageName)
                try {
                    windowManager.removeView(existing)
                } catch (_: Throwable) {
                }
                throw error
            }
            return
        }
        val view = BlockOverlayView(context)
        view.setReason(reason)
        windowManager.addView(view, params)
        views[packageName] = view
    }

    override fun hide(packageName: String) {
        val view = views.remove(packageName) ?: return
        try {
            windowManager.removeView(view)
        } finally {
            onHidden(packageName)
        }
    }

    private fun layoutParams(bounds: Rect?): WindowManager.LayoutParams {
        val width = bounds?.width()?.takeIf { it > 0 } ?: WindowManager.LayoutParams.MATCH_PARENT
        val height = bounds?.height()?.takeIf { it > 0 } ?: WindowManager.LayoutParams.MATCH_PARENT
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            BlockOverlaySpec.WINDOW_FLAGS,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (bounds != null) {
                x = bounds.left
                y = bounds.top
            }
        }
    }
}

private class BlockOverlayView(context: Context) : FrameLayout(context) {
    private val reasonView = TextView(context).apply {
        textSize = 18f
        setTextColor(Color.WHITE)
        gravity = Gravity.START
        setPadding(0, dp(12), 0, 0)
        visibility = View.GONE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    fun setReason(reason: CharSequence?) {
        reasonView.text = reason
        reasonView.visibility = if (reason.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    init {
        setBackgroundColor(Color.parseColor("#202020"))
        isClickable = true
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(
                    TextView(context).apply {
                        setText(R.string.block_overlay_message)
                        textSize = 24f
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                    }
                )
                addView(reasonView)
            },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        BlockOverlaySpec.consumesKey(event.keyCode) || super.dispatchKeyEvent(event)
}
