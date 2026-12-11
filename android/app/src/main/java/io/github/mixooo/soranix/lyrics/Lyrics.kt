package io.github.mixooo.soranix.lyrics

/** One set of lyrics from LRCLIB: a search result, and what is saved once you pick it. */
data class LyricsResult(
    val id: Long,
    val track: String,
    val artist: String,
    val album: String?,
    val durationSec: Double,
    val plain: String?,
    val synced: String?,
    val instrumental: Boolean,
    /** Made on this phone (generated with Gemini, maybe edited), not picked from LRCLIB. */
    val madeHere: Boolean = false,
) {
    val hasLyrics: Boolean get() = instrumental || !synced.isNullOrBlank() || !plain.isNullOrBlank()
}

/** A line of time-synced lyrics. */
data class LyricLine(val timeMs: Long, val text: String)

/** The song the lyrics are for, as the player knows it. */
data class SongInfo(val title: String, val artist: String?, val durationMs: Long) {

    /** The key a pick is saved under: the same song keeps its lyrics even if Android re-indexes the file. */
    val key: String get() = "${artist.orEmpty().trim().lowercase()}|${title.trim().lowercase()}"

    /**
     * What to ask LRCLIB, best first. A song without an artist tag is often named "Artist - Title"
     * (a downloaded file), so that is tried split up too.
     */
    fun queries(): List<Map<String, String>> {
        val title = Lyrics.cleanTitle(title)
        val out = mutableListOf<Map<String, String>>()
        val artist = artist?.trim().orEmpty()
        if (artist.isNotEmpty()) {
            out += mapOf("track_name" to title, "artist_name" to artist)
            out += mapOf("q" to "$artist $title")
        } else {
            val split = title.split(" - ", " – ", limit = 2)
            if (split.size == 2 && split.all { it.isNotBlank() }) {
                out += mapOf("track_name" to split[1].trim(), "artist_name" to split[0].trim())
            }
            out += mapOf("q" to title)
        }
        return out
    }
}

object Lyrics {

    /** At most this many results are shown to pick from. */
    const val MAX_RESULTS = 15

    private val STAMP = Regex("""\[(\d+):(\d+(?:\.\d+)?)]""")
    private val TAG = Regex("""\[[^\]]*]""")
    private val SUFFIX = Regex(
        """\s*[-–]\s*(\d{4}\s*)?(remaster|remastered|live|mono|stereo|radio edit|single version|edit)\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT = Regex("""\s*[(\[](feat|ft|with)\.?\s[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)

    /** "Song - 2011 Remaster (feat. X)" → "Song", the way the desktop app searches. */
    fun cleanTitle(name: String): String = name.replace(SUFFIX, "").replace(FEAT, "").trim()

    /** LRC text → lines in time order; a line with several time stamps appears at each of them. */
    fun parseLrc(text: String?): List<LyricLine> {
        if (text.isNullOrBlank()) return emptyList()
        val out = ArrayList<LyricLine>()
        for (raw in text.lineSequence()) {
            val stamps = STAMP.findAll(raw).toList()
            if (stamps.isEmpty()) continue
            val words = raw.replace(TAG, "").trim()
            for (m in stamps) {
                val ms = (m.groupValues[1].toLong() * 60_000 + m.groupValues[2].toDouble() * 1000).toLong()
                out += LyricLine(ms, words)
            }
        }
        return out.sortedBy { it.timeMs }
    }

    /** The index of the line being sung at [positionMs], or -1 before the first one. */
    fun currentLine(lines: List<LyricLine>, positionMs: Long): Int {
        var lo = 0
        var hi = lines.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }

    /**
     * Results to pick from: the ones with lyrics, each only once, closest in length to the song first
     * (when its length is known), synced before plain text.
     */
    fun rank(results: List<LyricsResult>, durationMs: Long): List<LyricsResult> {
        val sec = durationMs / 1000.0
        return results
            .filter { it.hasLyrics }
            .distinctBy { it.id }
            .sortedWith(
                compareBy<LyricsResult> { if (durationMs > 0) Math.round(kotlin.math.abs(it.durationSec - sec) / 2) else 0L }
                    .thenBy { if (it.synced.isNullOrBlank()) 1 else 0 },
            )
            .take(MAX_RESULTS)
    }
}
