package io.github.mixooo.soranix.floating

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import io.github.mixooo.soranix.R
import kotlin.math.min

/**
 * The player's time in 7-segment digits, like the desktop main window: a minus sign for the
 * remaining time, unlit segments faintly visible behind the lit ones.
 */
class LcdTimeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val lit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.sx_accent) }
    private val unlit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.sx_lcd_ghost) }
    private val rect = RectF()

    private var text = "00:00"
    private var negative = false

    /** [time] is five characters from [TimeText.lcd]; [remaining] draws the minus sign. */
    fun setTime(time: String, remaining: Boolean) {
        if (time == text && remaining == negative) return
        text = time
        negative = remaining
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (w <= 0f || h <= 0f) return

        // Widths in units: sign 0.7, four digits 1 each, the separator 0.5, and 0.2 gaps between cells.
        val u = min(w / TOTAL_UNITS, h / CELL_ASPECT)
        val cellH = u * CELL_ASPECT
        val top = paddingTop + (h - cellH) / 2f
        var x = paddingLeft + (w - TOTAL_UNITS * u) / 2f

        drawSegments(canvas, if (negative) SEG_G else 0, SEG_G, x, top, 0.7f * u, cellH, u)
        x += 0.9f * u
        for ((i, c) in text.withIndex()) {
            if (i == 2) {
                if (c == ':') drawColon(canvas, x, top, 0.5f * u, cellH, u) else drawSegments(canvas, mask(c), 0, x, top, 0.5f * u, cellH, u)
                x += 0.7f * u
            } else {
                drawSegments(canvas, mask(c), ALL, x, top, u, cellH, u)
                x += 1.2f * u
            }
        }
    }

    /** Draws the segments in [on] lit and the rest of [ghost] unlit, in a [cw] x [ch] cell at ([x], [y]). */
    private fun drawSegments(canvas: Canvas, on: Int, ghost: Int, x: Float, y: Float, cw: Float, ch: Float, u: Float) {
        val t = u * 0.2f
        val gap = t * 0.15f
        val mid = y + ch / 2f
        for (seg in 0 until 7) {
            val bit = 1 shl seg
            val paint = when {
                on and bit != 0 -> lit
                ghost and bit != 0 -> unlit
                else -> continue
            }
            when (bit) {
                SEG_A -> rect.set(x + t + gap, y, x + cw - t - gap, y + t)
                SEG_B -> rect.set(x + cw - t, y + t + gap, x + cw, mid - t / 2f - gap)
                SEG_C -> rect.set(x + cw - t, mid + t / 2f + gap, x + cw, y + ch - t - gap)
                SEG_D -> rect.set(x + t + gap, y + ch - t, x + cw - t - gap, y + ch)
                SEG_E -> rect.set(x, mid + t / 2f + gap, x + t, y + ch - t - gap)
                SEG_F -> rect.set(x, y + t + gap, x + t, mid - t / 2f - gap)
                SEG_G -> rect.set(x + t + gap, mid - t / 2f, x + cw - t - gap, mid + t / 2f)
            }
            canvas.drawRect(rect, paint)
        }
    }

    private fun drawColon(canvas: Canvas, x: Float, y: Float, cw: Float, ch: Float, u: Float) {
        val t = u * 0.22f
        val cx = x + cw / 2f
        for (f in floatArrayOf(0.3f, 0.7f)) {
            val cy = y + ch * f
            rect.set(cx - t / 2f, cy - t / 2f, cx + t / 2f, cy + t / 2f)
            canvas.drawRect(rect, lit)
        }
    }

    private companion object {
        const val SEG_A = 1
        const val SEG_B = 1 shl 1
        const val SEG_C = 1 shl 2
        const val SEG_D = 1 shl 3
        const val SEG_E = 1 shl 4
        const val SEG_F = 1 shl 5
        const val SEG_G = 1 shl 6
        const val ALL = 0x7F
        const val TOTAL_UNITS = 6.2f
        const val CELL_ASPECT = 1.8f

        fun mask(c: Char): Int = when (c) {
            '0' -> SEG_A or SEG_B or SEG_C or SEG_D or SEG_E or SEG_F
            '1' -> SEG_B or SEG_C
            '2' -> SEG_A or SEG_B or SEG_G or SEG_E or SEG_D
            '3' -> SEG_A or SEG_B or SEG_G or SEG_C or SEG_D
            '4' -> SEG_F or SEG_G or SEG_B or SEG_C
            '5' -> SEG_A or SEG_F or SEG_G or SEG_C or SEG_D
            '6' -> SEG_A or SEG_F or SEG_G or SEG_E or SEG_C or SEG_D
            '7' -> SEG_A or SEG_B or SEG_C
            '8' -> ALL
            '9' -> SEG_A or SEG_B or SEG_C or SEG_D or SEG_F or SEG_G
            '-' -> SEG_G
            'h' -> SEG_F or SEG_E or SEG_G or SEG_C
            else -> 0
        }
    }
}
