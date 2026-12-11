package io.github.mixooo.soranix.floating

import kotlin.math.hypot
import kotlin.math.roundToInt

/** A rectangle in screen pixels. Plain Kotlin (not android.graphics.Rect) so the geometry runs in JVM tests. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** A window's top-left corner in screen pixels. */
data class Position(val x: Int, val y: Int)

/**
 * Where a window's center sits in the usable area, 0..1 each way. Saved instead of pixels, so the
 * floating player lands in the same spot after a rotation, a fold or a resolution change.
 */
data class RelativePosition(val fx: Float, val fy: Float)

enum class Side { LEFT, RIGHT }

/** The maths behind dragging, snapping and dismissing the floating player. */
object OverlayGeometry {

    /** Keeps a [w] x [h] window inside [area]. A window bigger than the area is pinned to its top-left. */
    fun clamp(x: Int, y: Int, w: Int, h: Int, area: Box): Position {
        val maxX = (area.right - w).coerceAtLeast(area.left)
        val maxY = (area.bottom - h).coerceAtLeast(area.top)
        return Position(x.coerceIn(area.left, maxX), y.coerceIn(area.top, maxY))
    }

    /** The side a released bubble goes to: a fling decides, otherwise the half its center is in. */
    fun snapSide(x: Int, w: Int, area: Box, velocityX: Float, flingVelocity: Float): Side = when {
        velocityX >= flingVelocity -> Side.RIGHT
        velocityX <= -flingVelocity -> Side.LEFT
        x + w / 2f < area.left + area.width / 2f -> Side.LEFT
        else -> Side.RIGHT
    }

    /** The x of a [w]-wide window resting against [side]. */
    fun edgeX(side: Side, w: Int, area: Box): Int =
        if (side == Side.LEFT) area.left else (area.right - w).coerceAtLeast(area.left)

    /**
     * Like the desktop app's windows snapping to the screen: an edge closer than [magnet] pixels pulls
     * the window flush against it. The result is always inside [area].
     */
    fun magnet(x: Int, y: Int, w: Int, h: Int, area: Box, magnet: Int): Position {
        val c = clamp(x, y, w, h, area)
        val maxX = (area.right - w).coerceAtLeast(area.left)
        val maxY = (area.bottom - h).coerceAtLeast(area.top)
        val nx = when {
            c.x - area.left <= magnet -> area.left
            maxX - c.x <= magnet -> maxX
            else -> c.x
        }
        val ny = when {
            c.y - area.top <= magnet -> area.top
            maxY - c.y <= magnet -> maxY
            else -> c.y
        }
        return Position(nx, ny)
    }

    fun toRelative(x: Int, y: Int, w: Int, h: Int, area: Box): RelativePosition {
        fun frac(center: Float, start: Int, size: Int) =
            if (size > 0) ((center - start) / size).coerceIn(0f, 1f) else 0.5f
        return RelativePosition(
            frac(x + w / 2f, area.left, area.width),
            frac(y + h / 2f, area.top, area.height),
        )
    }

    fun fromRelative(rel: RelativePosition, w: Int, h: Int, area: Box): Position {
        val fx = rel.fx.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f
        val fy = rel.fy.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f
        val x = (area.left + fx * area.width - w / 2f).roundToInt()
        val y = (area.top + fy * area.height - h / 2f).roundToInt()
        return clamp(x, y, w, h, area)
    }

    /** Whether the finger at ([x], [y]) is close enough to the close target's center to drop on it. */
    fun isOver(x: Float, y: Float, targetX: Float, targetY: Float, radius: Float): Boolean =
        hypot(x - targetX, y - targetY) <= radius

    /** A press becomes a drag once the finger has moved further than the system's touch slop. */
    fun exceedsSlop(dx: Float, dy: Float, slop: Int): Boolean = dx * dx + dy * dy > slop.toFloat() * slop
}
