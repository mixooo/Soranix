package io.github.mixooo.soranix.floating

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayGeometryTest {

    // A 1080 x 2400 phone with a 10 px margin and bars already taken off.
    private val area = Box(10, 100, 1070, 2250)

    @Test
    fun `clamp keeps the window inside the area`() {
        assertEquals(Position(10, 100), OverlayGeometry.clamp(-500, -500, 200, 200, area))
        assertEquals(Position(870, 2050), OverlayGeometry.clamp(5000, 5000, 200, 200, area))
        assertEquals(Position(300, 400), OverlayGeometry.clamp(300, 400, 200, 200, area))
    }

    @Test
    fun `a window bigger than the area is pinned to its top left`() {
        assertEquals(Position(10, 100), OverlayGeometry.clamp(400, 400, 2000, 3000, area))
    }

    @Test
    fun `bubble snaps to the half its center is in`() {
        assertEquals(Side.LEFT, OverlayGeometry.snapSide(100, 150, area, 0f, 900f))
        assertEquals(Side.RIGHT, OverlayGeometry.snapSide(700, 150, area, 0f, 900f))
    }

    @Test
    fun `a fling beats the position`() {
        assertEquals(Side.RIGHT, OverlayGeometry.snapSide(100, 150, area, 1500f, 900f))
        assertEquals(Side.LEFT, OverlayGeometry.snapSide(800, 150, area, -1500f, 900f))
        // A slow drift doesn't count as a fling.
        assertEquals(Side.LEFT, OverlayGeometry.snapSide(100, 150, area, 500f, 900f))
    }

    @Test
    fun `edge x rests flush against the chosen side`() {
        assertEquals(10, OverlayGeometry.edgeX(Side.LEFT, 150, area))
        assertEquals(920, OverlayGeometry.edgeX(Side.RIGHT, 150, area))
    }

    @Test
    fun `magnet pulls a nearby edge flush and leaves the middle alone`() {
        assertEquals(Position(10, 100), OverlayGeometry.magnet(25, 115, 300, 200, area, 24))
        assertEquals(Position(770, 2050), OverlayGeometry.magnet(760, 2040, 300, 200, area, 24))
        assertEquals(Position(400, 900), OverlayGeometry.magnet(400, 900, 300, 200, area, 24))
    }

    @Test
    fun `relative position round-trips`() {
        val rel = OverlayGeometry.toRelative(400, 900, 300, 200, area)
        assertEquals(Position(400, 900), OverlayGeometry.fromRelative(rel, 300, 200, area))
    }

    @Test
    fun `relative position survives a rotation`() {
        val portrait = area
        val landscape = Box(10, 60, 2250, 1070)
        // Bubble on the right, a third of the way down.
        val rel = OverlayGeometry.toRelative(920, 800, 150, 150, portrait)
        val p = OverlayGeometry.fromRelative(rel, 150, 150, landscape)
        assertTrue("stays on the right", p.x + 75 > landscape.left + landscape.width / 2)
        assertTrue("stays inside", p.x + 150 <= landscape.right && p.y + 150 <= landscape.bottom)
    }

    @Test
    fun `broken saved positions fall back to the middle`() {
        val p = OverlayGeometry.fromRelative(RelativePosition(Float.NaN, Float.POSITIVE_INFINITY), 100, 100, area)
        assertEquals(Position(490, 1125), p)
    }

    @Test
    fun `dismiss hit test uses a radius`() {
        assertTrue(OverlayGeometry.isOver(540f, 2000f, 540f, 2050f, 80f))
        assertFalse(OverlayGeometry.isOver(540f, 1900f, 540f, 2050f, 80f))
    }

    @Test
    fun `touch slop separates a tap from a drag`() {
        assertFalse(OverlayGeometry.exceedsSlop(3f, 4f, 8))
        assertTrue(OverlayGeometry.exceedsSlop(6f, 7f, 8))
    }
}
