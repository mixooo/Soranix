package io.github.mixooo.soranix.floating

import android.content.Context
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import io.github.mixooo.soranix.R

/**
 * The ✕ circle at the bottom of the screen that appears while dragging: drop the player on it to
 * close it.
 *
 * Its window is added once, invisible and untouchable, before the player's own window: windows of
 * the same type stack in the order they were added, so the dragged player always passes over it.
 */
class DismissTarget(context: Context, private val wm: WindowManager) {

    private val size = context.resources.getDimensionPixelSize(R.dimen.dismiss_size)
    private val marginBottom = context.resources.getDimensionPixelSize(R.dimen.dismiss_margin_bottom)

    /** Room around the circle so its hover zoom isn't clipped by the window. */
    private val box = (size * 1.5f).toInt()

    private val circle = ImageView(context).apply {
        setImageResource(R.drawable.ic_close)
        setColorFilter(context.getColor(R.color.sx_text))
        setBackgroundResource(R.drawable.sx_dismiss)
        val pad = size / 4
        setPadding(pad, pad, pad, pad)
        contentDescription = context.getString(R.string.cd_dismiss)
    }

    private val view = FrameLayout(context).apply {
        addView(circle, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        visibility = View.INVISIBLE
    }

    private val params = overlayLayoutParams(box, box, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).apply {
        // At most 0.8 opaque: Android 12+ lets touches pass through such a window, so it can never
        // block the app underneath, visible or not.
        alpha = 0.8f
        title = "Soranix close target"
    }

    private var hovered = false

    val centerX: Float get() = params.x + box / 2f
    val centerY: Float get() = params.y + box / 2f

    /** Adds the hidden window. Call before adding the player's window. False if Android refuses. */
    fun attach(): Boolean {
        if (view.isAttachedToWindow) return true
        return try {
            wm.addView(view, params)
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "Can't add the close target", e)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "Can't add the close target", e)
            false
        }
    }

    fun show(area: Box) {
        if (!view.isAttachedToWindow) return
        params.x = area.left + (area.width - box) / 2
        // The circle's bottom edge sits marginBottom above the usable area's bottom.
        params.y = area.bottom - marginBottom - size - (box - size) / 2
        try {
            wm.updateViewLayout(view, params)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Close target not attached", e)
            return
        }
        hovered = false
        circle.animate().cancel()
        circle.scaleX = 1f
        circle.scaleY = 1f
        circle.alpha = 0f
        view.visibility = View.VISIBLE
        circle.animate().alpha(1f).setDuration(FADE_MS).start()
    }

    fun setHovered(over: Boolean) {
        if (over == hovered) return
        hovered = over
        val scale = if (over) HOVER_SCALE else 1f
        circle.animate().scaleX(scale).scaleY(scale).setDuration(FADE_MS).start()
    }

    fun hide() {
        circle.animate().cancel()
        view.visibility = View.INVISIBLE
    }

    fun destroy() {
        hide()
        if (view.isAttachedToWindow) {
            try {
                wm.removeViewImmediate(view)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Close target already gone", e)
            }
        }
    }

    private companion object {
        const val TAG = "SoranixDismiss"
        const val FADE_MS = 150L
        const val HOVER_SCALE = 1.3f
    }
}
