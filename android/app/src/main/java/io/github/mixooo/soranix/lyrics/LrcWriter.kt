package io.github.mixooo.soranix.lyrics

import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/** A line of generated lyrics: when it starts and ends (ms) and what is sung. */
data class TimedLine(val startMs: Long, val endMs: Long, val text: String)

/** Turns generated lines into LRC text and LRC text into what LRCLIB takes. Plain Kotlin, unit-tested. */
object LrcWriter {

    /** A pause longer than this after a line gets an empty line, so the line being sung goes dark meanwhile. */
    const val GAP_MS = 4_000L

    private val TIME = Regex("""^\s*(?:(\d+):)?(?:(\d+):)?(\d+(?:[.,]\d+)?)\s*$""")
    private val STAMP_LINE = Regex("""^\s*\[(\d+):(\d+(?:\.\d+)?)]""")

    /**
     * "2:31.80", "02:31", "1:02:31.8" or plain seconds "151.8" → milliseconds; null when it isn't a time.
     * (Asked for as text: as a number, a model wrote 1:24 as "124.00".)
     */
    fun parseTime(text: String): Long? {
        val m = TIME.matchEntire(text) ?: return null
        val (a, b, s) = m.destructured
        val seconds = s.replace(',', '.').toDoubleOrNull() ?: return null
        val (hours, minutes) = when {
            b.isNotEmpty() -> a.toLong() to b.toLong()
            a.isNotEmpty() -> 0L to a.toLong()
            else -> 0L to 0L
        }
        if (a.isNotEmpty() && seconds >= 60) return null
        return hours * 3_600_000 + minutes * 60_000 + Math.round(seconds * 1000)
    }

    /** [83450] → "[01:23.45]" */
    fun stamp(ms: Long): String {
        val cs = Math.round(ms.coerceAtLeast(0) / 10.0)
        return String.format(Locale.ROOT, "[%02d:%05.2f]", cs / 6000, (cs % 6000) / 100.0)
    }

    /**
     * Gemini's answer ({"instrumental": bool, "lines": [{"start", "end", "text"}]}) → lines in time order.
     * Lines without words or a readable start are dropped. Returns null when it isn't that JSON at all.
     */
    fun parseModelAnswer(json: String): Parsed? {
        val o = try {
            JSONObject(json.trim().removePrefix("```json").removePrefix("```").removeSuffix("```"))
        } catch (e: JSONException) {
            return null
        }
        val array = o.optJSONArray("lines")
        val lines = ArrayList<TimedLine>()
        if (array != null) {
            for (i in 0 until array.length()) {
                val l = array.optJSONObject(i) ?: continue
                val text = l.optString("text").replace(Regex("\\s+"), " ").trim()
                val start = parseTime(l.optString("start")) ?: continue
                if (text.isEmpty()) continue
                val end = parseTime(l.optString("end"))?.takeIf { it > start } ?: start
                lines += TimedLine(start, end, text)
            }
        }
        return Parsed(o.optBoolean("instrumental", false) && lines.isEmpty(), lines.sortedBy { it.startMs })
    }

    data class Parsed(val instrumental: Boolean, val lines: List<TimedLine>)

    /**
     * LRC text: one "[mm:ss.xx]words" line each, and an empty "[mm:ss.xx]" where a pause of more than
     * [GAP_MS] starts. Times past the song's end ([durationMs], when known) are dropped.
     */
    fun toLrc(lines: List<TimedLine>, durationMs: Long = 0): String {
        val kept = lines
            .filter { it.text.isNotBlank() && (durationMs <= 0 || it.startMs < durationMs) }
            .sortedBy { it.startMs }
        val out = StringBuilder()
        kept.forEachIndexed { i, line ->
            out.append(stamp(line.startMs)).append(line.text.trim()).append('\n')
            val next = kept.getOrNull(i + 1)?.startMs ?: durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE
            val end = line.endMs.coerceAtLeast(line.startMs)
            if (end > line.startMs && next - end > GAP_MS) out.append(stamp(end)).append('\n')
        }
        return out.toString().trimEnd('\n')
    }

    /** True when [text] has time stamps (synced lyrics), false for plain text. */
    fun isSynced(text: String): Boolean = text.lineSequence().any { STAMP_LINE.containsMatchIn(it) }

    /**
     * What LRCLIB takes from what is in the editor: synced text (only the timed lines, cleaned up) and the
     * plain words (stanzas split where the song pauses). Plain text alone gives no synced lyrics.
     */
    fun forUpload(text: String): Upload {
        val clean = text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
        return if (isSynced(clean)) {
            val timed = Lyrics.parseLrc(clean)
            val synced = timed.joinToString("\n") { (stamp(it.timeMs) + it.text).trimEnd() }
            val plain = timed.joinToString("\n") { it.text }
            Upload(synced.ifBlank { null }, tidyPlain(plain).ifBlank { null }, timed.count { it.text.isNotBlank() })
        } else {
            val plain = tidyPlain(clean)
            Upload(null, plain.ifBlank { null }, plain.lines().count { it.isNotBlank() })
        }
    }

    data class Upload(val synced: String?, val plain: String?, val lines: Int)

    /** A line in the lyrics screen: its time (null when it has none) and its words (empty for a pause). */
    data class EditLine(val timeMs: Long?, val text: String) {
        /** [deltaMs] earlier (negative) or later; never before the start. A line without a time stays so. */
        fun shifted(deltaMs: Long): EditLine = if (timeMs == null) this else copy(timeMs = (timeMs + deltaMs).coerceAtLeast(0))
    }

    private val TAG_LINE = Regex("""^\s*\[[a-zA-Z]+:[^\]]*]\s*$""")
    private val STAMPS = Regex("""^\s*((?:\[\d+:\d+(?:\.\d+)?]\s*)+)(.*)$""")

    /**
     * Text (LRC or plain) → lines for the lyrics screen, in the order written. A line with several stamps
     * becomes one line per stamp; [ar:]-style tags and empty lines without a time are left out.
     */
    fun editLines(text: String): List<EditLine> {
        val out = ArrayList<EditLine>()
        for (raw in text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF").lines()) {
            if (TAG_LINE.matches(raw)) continue
            val m = STAMPS.matchEntire(raw)
            if (m == null) {
                if (raw.isNotBlank()) out += EditLine(null, raw.trim())
                continue
            }
            val words = m.groupValues[2].trim()
            for (stamp in Regex("""\[(\d+):(\d+(?:\.\d+)?)]""").findAll(m.groupValues[1])) {
                val ms = stamp.groupValues[1].toLong() * 60_000 + Math.round(stamp.groupValues[2].toDouble() * 1000)
                out += EditLine(ms, words)
            }
        }
        return out
    }

    /** Lines → text: "[mm:ss.xx]words", or just the words for a line without a time. */
    fun editText(lines: List<EditLine>): String =
        lines.joinToString("\n") { l -> if (l.timeMs == null) l.text else stamp(l.timeMs) + l.text }

    /** The line being sung at [positionMs]: the latest start at or before it (lines may be out of order). */
    fun lineAt(lines: List<EditLine>, positionMs: Long): Int {
        var best = -1
        var bestTime = Long.MIN_VALUE
        lines.forEachIndexed { i, l ->
            val t = l.timeMs ?: return@forEachIndexed
            if (t <= positionMs && t >= bestTime) {
                best = i
                bestTime = t
            }
        }
        return best
    }

    private fun tidyPlain(text: String): String =
        text.lines().joinToString("\n") { it.trim() }.replace(Regex("\n{3,}"), "\n\n").trim('\n', ' ')
}
