package io.github.mixooo.soranix.floating

import org.junit.Assert.assertEquals
import org.junit.Test

class TimeTextTest {

    @Test
    fun `list durations`() {
        assertEquals("0:00", TimeText.duration(0))
        assertEquals("3:07", TimeText.duration(187_000))
        assertEquals("3:07", TimeText.duration(187_999))
        assertEquals("1:02:45", TimeText.duration(3_765_000))
        assertEquals("", TimeText.duration(-1))
    }

    @Test
    fun `lcd shows minutes and seconds`() {
        assertEquals("00:00", TimeText.lcd(0))
        assertEquals("01:52", TimeText.lcd(112_000))
        assertEquals("99:59", TimeText.lcd(5_999_000))
    }

    @Test
    fun `lcd switches to hours past 99 minutes`() {
        assertEquals("01h40", TimeText.lcd(6_000_000))
        assertEquals("12h05", TimeText.lcd((12 * 3600 + 5 * 60) * 1000L))
        assertEquals("99h59", TimeText.lcd(1_000 * 3600 * 1000L))
    }

    @Test
    fun `lcd never shows negative times`() {
        assertEquals("00:00", TimeText.lcd(-5_000))
    }
}
