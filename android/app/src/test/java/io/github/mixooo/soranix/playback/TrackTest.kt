package io.github.mixooo.soranix.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackTest {

    @Test
    fun `tags are trimmed`() {
        val t = Track.fromColumns(7, " Neon Highway ", " Demo Tapes ", " Night Drive ", 3, 214_000, "x.mp3")
        assertEquals("Neon Highway", t.title)
        assertEquals("Demo Tapes", t.artist)
        assertEquals("Night Drive", t.album)
    }

    @Test
    fun `missing title falls back to the file name`() {
        assertEquals("01 Intro", Track.fromColumns(1, null, null, null, 0, 0, "01 Intro.flac").title)
        assertEquals("01 Intro", Track.fromColumns(1, "  ", null, null, 0, 0, "01 Intro.flac").title)
        assertEquals("song.v2", Track.fromColumns(1, null, null, null, 0, 0, "song.v2.mp3").title)
    }

    @Test
    fun `no title and no file name still gives a label`() {
        assertEquals("#42", Track.fromColumns(42, null, null, null, 0, 0, null).title)
    }

    @Test
    fun `unknown artist and album become null`() {
        val t = Track.fromColumns(1, "a", "<unknown>", "", 0, 0, null)
        assertNull(t.artist)
        assertNull(t.album)
    }

    @Test
    fun `negative durations are clamped`() {
        assertEquals(0L, Track.fromColumns(1, "a", null, null, 0, -5, null).durationMs)
    }

    @Test
    fun `song line like the desktop playlist`() {
        assertEquals("Demo Tapes - Neon Highway", songLine("Demo Tapes", "Neon Highway"))
        assertEquals("Neon Highway", songLine(null, "Neon Highway"))
        assertEquals("Neon Highway", songLine(" ", "Neon Highway"))
        assertEquals("Demo Tapes", songLine("Demo Tapes", null))
    }
}
