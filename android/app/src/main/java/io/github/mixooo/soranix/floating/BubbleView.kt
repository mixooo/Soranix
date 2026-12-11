package io.github.mixooo.soranix.floating

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import io.github.mixooo.soranix.R
import kotlin.math.min

/** The collapsed player: the Soranix logo in a circle, ringed by the song's progress. */
class BubbleView(context: Context) : View(context) {

    private val logo: Bitmap? = BitmapFactory.decodeResource(resources, R.drawable.sx_logo)
    private val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.sx_background) }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = context.getColor(R.color.sx_accent_dim)
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = context.getColor(R.color.sx_accent)
    }
    private val arc = RectF()
    private val dst = Rect()

    /** 0..1 through the song. */
    var progress: Float = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v != field) {
                field = v
                invalidate()
            }
        }

    /** A paused player shows a dimmed logo. */
    var playing: Boolean = false
        set(value) {
            if (value != field) {
                field = value
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val stroke = size * 0.07f
        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f

        canvas.drawCircle(cx, cy, r, fill)
        track.strokeWidth = stroke
        ring.strokeWidth = stroke
        arc.set(cx - r + stroke / 2f, cy - r + stroke / 2f, cx + r - stroke / 2f, cy + r - stroke / 2f)
        canvas.drawOval(arc, track)
        if (progress > 0f) canvas.drawArc(arc, -90f, 360f * progress, false, ring)

        logo?.let {
            val half = (size * 0.31f).toInt()
            dst.set((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            logoPaint.alpha = if (playing) 255 else 150
            canvas.drawBitmap(it, null, dst, logoPaint)
        }
    }

    // Taps arrive through DragTouchListener, which calls performClick() for accessibility.
    override fun performClick(): Boolean = super.performClick()
}
