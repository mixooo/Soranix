package io.github.mixooo.soranix.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTest {

    private fun result(id: Long, sec: Double, synced: String? = null, plain: String? = "words", instrumental: Boolean = false) =
        LyricsResult(id, "Song", "Artist", null, sec, plain, synced, instrumental)

    @Test fun `LRC lines come out in time order, one per stamp`() {
        val lines = Lyrics.parseLrc("[ar:French 79]\n[00:12.50]You should meet me\n[01:02.00][00:05.00]Colors collide\nno stamp here\n[00:20.00]")
        assertEquals(
            listOf(LyricLine(5_000, "Colors collide"), LyricLine(12_500, "You should meet me"), LyricLine(20_000, ""), LyricLine(62_000, "Colors collide")),
            lines,
        )
        assertTrue(Lyrics.parseLrc(null).isEmpty())
        assertTrue(Lyrics.parseLrc("just text\nno timing").isEmpty())
    }

    @Test fun `the current line is the last one that has started`() {
        val lines = listOf(LyricLine(1_000, "a"), LyricLine(5_000, "b"), LyricLine(9_000, "c"))
        assertEquals(-1, Lyrics.currentLine(lines, 0))
        assertEquals(0, Lyrics.currentLine(lines, 1_000))
        assertEquals(1, Lyrics.currentLine(lines, 8_999))
        assertEquals(2, Lyrics.currentLine(lines, 600_000))
        assertEquals(-1, Lyrics.currentLine(emptyList(), 5_000))
    }

    @Test fun `results are ranked by length, synced first, without empties or repeats`() {
        val ranked = Lyrics.rank(
            listOf(
                result(1, 250.0),
                result(2, 215.0, synced = "[00:01.00]x"),
                result(3, 216.0),
                result(4, 215.0, plain = null),          // no lyrics at all
                result(2, 215.0, synced = "[00:01.00]x"), // the same one twice
                result(5, 300.0, plain = null, instrumental = true),
            ),
            durationMs = 215_249,
        )
        assertEquals(listOf(2L, 3L, 1L, 5L), ranked.map { it.id })
    }

    @Test fun `without a known length, synced lyrics come first`() {
        val ranked = Lyrics.rank(listOf(result(1, 100.0), result(2, 300.0, synced = "[00:01.00]x")), durationMs = 0)
        assertEquals(listOf(2L, 1L), ranked.map { it.id })
    }

    @Test fun `at most fifteen results`() {
        assertEquals(Lyrics.MAX_RESULTS, Lyrics.rank((1L..40L).map { result(it, 200.0) }, 200_000).size)
    }

    @Test fun `titles lose remaster and featuring parts`() {
        assertEquals("Colors Collide", Lyrics.cleanTitle("Colors Collide - 2019 Remaster"))
        assertEquals("Song", Lyrics.cleanTitle("Song (feat. Someone Else)"))
        assertEquals("Live Forever", Lyrics.cleanTitle("Live Forever"))
    }

    @Test fun `queries are title and artist, then words, and an untagged Artist - Title file is split`() {
        assertEquals(
            listOf(mapOf("track_name" to "Colors Collide", "artist_name" to "French 79"), mapOf("q" to "French 79 Colors Collide")),
            SongInfo("Colors Collide", "French 79", 215_000).queries(),
        )
        assertEquals(
            listOf(mapOf("track_name" to "לבחור בחיים", "artist_name" to "זושא ועקיבא"), mapOf("q" to "זושא ועקיבא - לבחור בחיים")),
            SongInfo("זושא ועקיבא - לבחור בחיים", null, 190_000).queries(),
        )
        assertEquals(listOf(mapOf("q" to "טאטה בטטה")), SongInfo("טאטה בטטה", null, 0).queries())
    }

    @Test fun `a pick is kept per song, whatever the case or spacing`() {
        assertEquals(SongInfo(" Colors Collide", "French 79 ", 1).key, SongInfo("colors collide", "FRENCH 79", 2).key)
    }
}
