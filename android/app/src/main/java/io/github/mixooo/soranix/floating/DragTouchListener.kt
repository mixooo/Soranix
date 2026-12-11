package io.github.mixooo.soranix.floating

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import kotlin.math.roundToInt

/**
 * Turns touches on a floating window's handle into a drag or a tap. The window moves under the
 * finger, so everything is measured in screen (raw) coordinates, never view coordinates.
 */
class DragTouchListener(
    private val touchSlop: Int,
    private val callbacks: Callbacks,
) : View.OnTouchListener {

    interface Callbacks {
        /** A finger went down: stop anything the window is animating. */
        fun onPress()
        fun onDragStart()
        /** [dx], [dy]: how far the finger moved since it went down. [rawX], [rawY]: where it is now. */
        fun onDragMove(dx: Int, dy: Int, rawX: Float, rawY: Float)
        /** Velocity in pixels per second, to tell a fling from a drop. */
        fun onDragEnd(velocityX: Float, velocityY: Float)
    }

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var velocity: VelocityTracker? = null

    @SuppressLint("ClickableViewAccessibility") // a tap calls performClick() below
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                dragging = false
                velocity?.recycle()
                velocity = VelocityTracker.obtain()
                track(event)
                callbacks.onPress()
            }
            MotionEvent.ACTION_MOVE -> {
                track(event)
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!dragging && OverlayGeometry.exceedsSlop(dx, dy, touchSlop)) {
                    dragging = true
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    callbacks.onDragStart()
                }
                if (dragging) callbacks.onDragMove(dx.roundToInt(), dy.roundToInt(), event.rawX, event.rawY)
            }
            MotionEvent.ACTION_UP -> {
                track(event)
                if (dragging) {
                    val vt = velocity
                    vt?.computeCurrentVelocity(1000)
                    callbacks.onDragEnd(vt?.xVelocity ?: 0f, vt?.yVelocity ?: 0f)
                } else {
                    v.performClick()
                }
                reset()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) callbacks.onDragEnd(0f, 0f)
                reset()
            }
        }
        return true
    }

    private fun track(event: MotionEvent) {
        val vt = velocity ?: return
        val copy = MotionEvent.obtain(event)
        copy.setLocation(event.rawX, event.rawY)
        vt.addMovement(copy)
        copy.recycle()
    }

    private fun reset() {
        dragging = false
        velocity?.recycle()
        velocity = null
    }
}
