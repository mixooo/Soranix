package io.github.mixooo.soranix.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class GeneratedLyricsTest {

    @Test fun `times are read as minutes and seconds, never as a run-together number`() {
        assertEquals(7_250L, LrcWriter.parseTime("0:07.25"))
        assertEquals(151_800L, LrcWriter.parseTime("2:31.80"))
        assertEquals(151_800L, LrcWriter.parseTime("02:31,8"))
        assertEquals(3_751_000L, LrcWriter.parseTime("1:02:31"))
        assertEquals(84_000L, LrcWriter.parseTime("84"))
        assertNull(LrcWriter.parseTime("1:75"))
        assertNull(LrcWriter.parseTime("soon"))
        assertNull(LrcWriter.parseTime(""))
    }

    @Test fun `stamps are LRC style`() {
        assertEquals("[01:23.45]", LrcWriter.stamp(83_450))
        assertEquals("[00:00.00]", LrcWriter.stamp(-5))
        assertEquals("[03:00.00]", LrcWriter.stamp(179_999))
    }

    @Test fun `Gemini's answer becomes lines in time order, without empty or untimed ones`() {
        val parsed = LrcWriter.parseModelAnswer(
            """{"instrumental":false,"language":"en","lines":[
                {"start":"0:28.10","end":"0:32.30","text":"Where the music is  the only thing real"},
                {"start":"0:23.70","end":"0:27.80","text":"You should meet me at the edge of the night"},
                {"start":"soon","end":"","text":"no time"},
                {"start":"0:40.00","end":"0:41.00","text":"  "}]}""",
        )!!
        assertFalse(parsed.instrumental)
        assertEquals(
            listOf(
                TimedLine(23_700, 27_800, "You should meet me at the edge of the night"),
                TimedLine(28_100, 32_300, "Where the music is the only thing real"),
            ),
            parsed.lines,
        )
        assertNull(LrcWriter.parseModelAnswer("I can't help with that"))
        assertTrue(LrcWriter.parseModelAnswer("""{"instrumental":true,"lines":[]}""")!!.instrumental)
    }

    @Test fun `LRC gets an empty line where the singing pauses, and nothing past the end`() {
        val lrc = LrcWriter.toLrc(
            listOf(
                TimedLine(55_200, 58_700, "Colors collide"),
                TimedLine(51_300, 54_600, "Colors collide"),
                TimedLine(84_200, 88_000, "It's a feeling taking over me"),
                TimedLine(300_000, 301_000, "after the end"),
            ),
            durationMs = 215_000,
        )
        assertEquals(
            "[00:51.30]Colors collide\n[00:55.20]Colors collide\n[00:58.70]\n[01:24.20]It's a feeling taking over me\n[01:28.00]",
            lrc,
        )
    }

    @Test fun `for upload, synced text gives synced and plain lyrics, plain text only plain`() {
        val synced = LrcWriter.forUpload("[00:51.30] Colors collide\r\nstray words\n[00:58.70]\n[01:24.20]It's a feeling")
        assertEquals("[00:51.30]Colors collide\n[00:58.70]\n[01:24.20]It's a feeling", synced.synced)
        assertEquals("Colors collide\n\nIt's a feeling", synced.plain)
        assertEquals(2, synced.lines)
        val plain = LrcWriter.forUpload("  Line one\n\n\n\nLine two  \n")
        assertNull(plain.synced)
        assertEquals("Line one\n\nLine two", plain.plain)
        val empty = LrcWriter.forUpload(" \n ")
        assertNull(empty.synced)
        assertNull(empty.plain)
    }

    @Test fun `the proof of work finds a number the server accepts`() {
        val target = "00ff" + "f".repeat(60)
        val nonce = ProofOfWork.solve("test-prefix", target, threads = 3)!!
        val hash = MessageDigest.getInstance("SHA-256").digest("test-prefix$nonce".toByteArray())
        assertTrue(ProofOfWork.atOrBelow(hash, ProofOfWork.hexToBytes(target)))
        assertNull(ProofOfWork.solve("x", "0".repeat(64), threads = 2, cancelled = { true }))
    }

    @Test fun `a hash is compared as one big number`() {
        val t = ProofOfWork.hexToBytes("0010" + "0".repeat(60))
        assertTrue(ProofOfWork.atOrBelow(ProofOfWork.hexToBytes("000f" + "f".repeat(60)), t))
        assertTrue(ProofOfWork.atOrBelow(t.copyOf(), t))
        assertFalse(ProofOfWork.atOrBelow(ProofOfWork.hexToBytes("0010" + "0".repeat(59) + "1"), t))
    }

    @Test fun `audio types are named the way Gemini knows them`() {
        assertEquals("audio/mpeg", GeminiLyrics.audioMime(null))
        assertEquals("audio/mpeg", GeminiLyrics.audioMime("audio/mp3"))
        assertEquals("audio/mp4", GeminiLyrics.audioMime("audio/x-m4a"))
        assertEquals("audio/ogg", GeminiLyrics.audioMime("audio/opus"))
        assertEquals("audio/flac", GeminiLyrics.audioMime("AUDIO/X-FLAC"))
        assertEquals("audio/aac", GeminiLyrics.audioMime("audio/aac"))
    }

    @Test fun `the answer text skips thoughts, and a cut-off or refused answer is an error`() {
        val ok = """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"hmm","thought":true},{"text":"{\"lines\":[]}"}]}}]}"""
        assertEquals("{\"lines\":[]}", GeminiLyrics.answerText(ok))
        val cut = """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"{"}]}}]}"""
        assertEquals(GeminiLyrics.Kind.NO_LYRICS_READ, runCatching { GeminiLyrics.answerText(cut) }.exceptionOrNull().let { (it as GeminiLyrics.Failure).kind })
        val blocked = """{"promptFeedback":{"blockReason":"OTHER"}}"""
        assertEquals(GeminiLyrics.Kind.REFUSED, (runCatching { GeminiLyrics.answerText(blocked) }.exceptionOrNull() as GeminiLyrics.Failure).kind)
    }

    @Test fun `errors say what to do`() {
        val badKey = """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT"}}"""
        assertEquals(GeminiLyrics.Kind.BAD_KEY, GeminiLyrics.failureFor(400, badKey).kind)
        assertEquals(GeminiLyrics.Kind.QUOTA, GeminiLyrics.failureFor(429, """{"error":{"status":"RESOURCE_EXHAUSTED"}}""").kind)
        assertEquals(GeminiLyrics.Kind.OTHER, GeminiLyrics.failureFor(500, "<html>").kind)
    }

    @Test fun `the prompt names the song and asks for minutes and seconds`() {
        val p = GeminiLyrics.prompt("Colors Collide", "French 79")
        assertTrue(p.contains("\"Colors Collide\" by French 79"))
        assertTrue(p.contains("\"2:31.80\""))
        assertTrue(GeminiLyrics.prompt("לבחור בחיים", null).contains("\"לבחור בחיים\"."))
    }

    @Test fun `upload needs every detail`() {
        val lyrics = LrcWriter.forUpload("[00:01.00]hi")
        assertNull(LrclibPublisher.problem(LrclibPublisher.Song("S", "A", "Al", 215), lyrics))
        assertEquals("the album", LrclibPublisher.problem(LrclibPublisher.Song("S", "A", " ", 215), lyrics))
        assertEquals("the song's length", LrclibPublisher.problem(LrclibPublisher.Song("S", "A", "Al", 0), lyrics))
        assertEquals("the lyrics", LrclibPublisher.problem(LrclibPublisher.Song("S", "A", "Al", 215), LrcWriter.forUpload("")))
    }

    @Test fun `saved lyrics keep whether they were made here`() {
        val r = LyricsResult(0, "Song", "Artist", null, 215.0, "a", "[00:01.00]a", false, madeHere = true)
        assertEquals(r, Lrclib.fromJson(Lrclib.toJson(r)))
        assertFalse(Lrclib.fromJson(org.json.JSONObject("""{"id":5,"trackName":"x","plainLyrics":null}"""))!!.madeHere)
    }

    @Test fun `the length field takes m-ss`() {
        assertEquals(215, LyricsStudioActivity.parseLength(" 3:35 "))
        assertEquals(0, LyricsStudioActivity.parseLength("abc"))
    }
}

class EditLinesTest {

    @Test fun `text becomes editable lines and back, without tags`() {
        val lines = LrcWriter.editLines("[ar:French 79]\n[00:51.30] Colors collide\nno time here\n\n[00:58.70]\n[01:02.00][01:30.00]Twice")
        assertEquals(
            listOf(
                LrcWriter.EditLine(51_300, "Colors collide"),
                LrcWriter.EditLine(null, "no time here"),
                LrcWriter.EditLine(58_700, ""),
                LrcWriter.EditLine(62_000, "Twice"),
                LrcWriter.EditLine(90_000, "Twice"),
            ),
            lines,
        )
        assertEquals("[00:51.30]Colors collide\nno time here\n[00:58.70]\n[01:02.00]Twice\n[01:30.00]Twice", LrcWriter.editText(lines))
    }

    @Test fun `a line moves half a second at a time, never before the start`() {
        val l = LrcWriter.EditLine(300, "x")
        assertEquals(800L, l.shifted(500).timeMs)
        assertEquals(0L, l.shifted(-500).timeMs)
        assertNull(LrcWriter.EditLine(null, "x").shifted(500).timeMs)
    }

    @Test fun `the lit line is the latest one started, even when lines are out of order`() {
        val lines = listOf(LrcWriter.EditLine(10_000, "b"), LrcWriter.EditLine(5_000, "a"), LrcWriter.EditLine(null, "c"), LrcWriter.EditLine(20_000, "d"))
        assertEquals(-1, LrcWriter.lineAt(lines, 4_999))
        assertEquals(1, LrcWriter.lineAt(lines, 7_000))
        assertEquals(0, LrcWriter.lineAt(lines, 19_999))
        assertEquals(3, LrcWriter.lineAt(lines, 60_000))
    }
}

class LyricsWorkStateTest {
    @org.junit.Test
    fun `only generating and uploading count as busy, so a finished job frees the buttons`() {
        val k = "artist|song"
        org.junit.Assert.assertTrue(LyricsWork.isWorking(LyricsWork.State.Generating(k, GeminiLyrics.Stage.LISTENING)))
        org.junit.Assert.assertTrue(LyricsWork.isWorking(LyricsWork.State.Uploading(k, LrclibPublisher.Stage.SENDING)))
        org.junit.Assert.assertFalse(LyricsWork.isWorking(LyricsWork.State.Generated(k, "[00:01.00]hi")))
        org.junit.Assert.assertFalse(LyricsWork.isWorking(LyricsWork.State.Uploaded(k)))
        org.junit.Assert.assertFalse(LyricsWork.isWorking(LyricsWork.State.Failed(k, "no")))
        org.junit.Assert.assertFalse(LyricsWork.isWorking(null))
    }
}
