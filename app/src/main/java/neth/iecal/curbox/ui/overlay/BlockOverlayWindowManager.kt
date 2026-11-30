package neth.iecal.curbox.ui.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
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
 * Main thread only.
 */
class BlockOverlayWindowManager(
    private val context: Context,
    private val boundsFor: (String) -> Rect?,
    private val onOpenRequested: (String) -> Unit
) : BlockOverlayWindows {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val views = mutableMapOf<String, View>()

    override fun show(packageName: String) {
        val params = layoutParams(boundsFor(packageName))
        val existing = views[packageName]
        if (existing != null) {
            windowManager.updateViewLayout(existing, params)
            return
        }
        val view = BlockOverlayView(context) { onOpenRequested(packageName) }
        windowManager.addView(view, params)
        views[packageName] = view
    }

    override fun hide(packageName: String) {
        val view = views.remove(packageName) ?: return
        windowManager.removeView(view)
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

private class BlockOverlayView(context: Context, onOpenTap: () -> Unit) : FrameLayout(context) {
    init {
        setBackgroundColor(Color.parseColor("#202020"))
        isClickable = true
        addView(
            TextView(context).apply {
                setText(R.string.block_overlay_message)
                textSize = 24f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 48)
            },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        addView(
            Button(context).apply {
                setText(R.string.block_overlay_open_guardian)
                setOnClickListener { onOpenTap() }
            },
            LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = 160 }
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        BlockOverlaySpec.consumesKey(event.keyCode) || super.dispatchKeyEvent(event)
}
