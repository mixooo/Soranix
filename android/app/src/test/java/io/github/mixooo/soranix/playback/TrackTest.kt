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

    @Test
    fun `songs and music videos sort together by artist, album, track and title`() {
        fun t(id: Long, artist: String?, album: String?, title: String, track: Int = 0, video: Boolean = false) =
            Track(id, title, artist, album, 0, 0, track, video)
        val sorted = listOf(
            t(1, "French 79", "Olympic", "Hometown", track = 2),
            t(2, "alice in videoland", null, "Something New", video = true),
            t(3, null, null, "voice memo"),
            t(4, "French 79", "Olympic", "Diamond Veins", track = 1),
            t(5, "Alice In Videoland", "A Million Thoughts", "Something New", video = true),
        ).sortedWith(Track.ORDER).map { it.id }
        assertEquals(listOf(3L, 2L, 5L, 4L, 1L), sorted)
    }
}
