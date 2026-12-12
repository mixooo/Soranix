package io.github.mixooo.soranix.lyrics

import io.github.mixooo.soranix.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.random.Random
import java.util.Locale

/**
 * LRCLIB (lrclib.net), the free, open lyrics database the desktop app uses. Only the song's title,
 * artist and length are sent. Blocking: call it off the main thread.
 */
object Lrclib {

    private const val BASE = "https://lrclib.net/api/"
    private const val TIMEOUT_MS = 15_000
    private const val USER_AGENT = "Soranix Android/${BuildConfig.VERSION_NAME} (https://github.com/mixooo/Soranix)"

    /** Everything LRCLIB finds for [song], ranked best first. Throws IOException when it can't be reached. */
    fun search(song: SongInfo): List<LyricsResult> {
        val found = ArrayList<LyricsResult>()
        var lastError: IOException? = null
        var anyAnswered = false
        for (query in song.queries()) {
            try {
                found += parseArray(get("search?" + encode(query)))
                anyAnswered = true
            } catch (e: IOException) {
                lastError = e
            }
            if (Lyrics.rank(found, song.durationMs).size >= Lyrics.MAX_RESULTS) break
        }
        if (!anyAnswered && lastError != null) throw lastError
        return Lyrics.rank(found, song.durationMs)
    }

    /**
     * The entry LRCLIB has for this song, by its own matching (name, artist, album when given, length within
     * a second or two), or null when it has none. Throws IOException when it can't be reached.
     */
    fun lookUp(track: String, artist: String, album: String?, durationSec: Int): LyricsResult? {
        val query = buildMap {
            put("track_name", track)
            put("artist_name", artist)
            if (!album.isNullOrBlank()) put("album_name", album)
            // LRCLIB keeps answers (also "not found") for hours while they're asked for, so right after an
            // upload the same question would still say "not found". A few thousandths of a second more
            // makes it a new question; LRCLIB matches lengths within ±2 s anyway.
            if (durationSec > 0) put("duration", String.format(Locale.ROOT, "%.4f", durationSec + Random.nextInt(1, 1000) / 100_000.0))
        }
        return try {
            fromJson(JSONObject(get("get?" + encode(query))))
        } catch (e: NotFound) {
            null
        }
    }

    /** The entry's page on lrclib.net. */
    fun pageUrl(id: Long): String = "https://lrclib.net/tracks/$id"

    private class NotFound : IOException("not on lrclib.net")

    private fun encode(query: Map<String, String>): String =
        query.entries.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }

    private fun get(path: String): String {
        var tries = 0
        while (true) {
            val conn = URL(BASE + path).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.setRequestProperty("Accept", "application/json")
                val code = conn.responseCode
                // LRCLIB busy: once more after the wait it asks for (at most 5 s), like the desktop app.
                if (code == 429 && tries++ == 0) {
                    val wait = conn.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1, 5) ?: 2
                    Thread.sleep(wait * 1000)
                    continue
                }
                if (code == 404) throw NotFound()
                if (code !in 200..299) throw IOException("lrclib.net answered $code")
                return conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }

    fun parseArray(json: String): List<LyricsResult> {
        val array = try {
            JSONArray(json)
        } catch (e: org.json.JSONException) {
            throw IOException("Unexpected answer from lrclib.net", e)
        }
        return List(array.length()) { array.optJSONObject(it) }.mapNotNull { it?.let(::fromJson) }
    }

    fun fromJson(o: JSONObject): LyricsResult? {
        val id = o.optLong("id", -1)
        if (id < 0) return null
        return LyricsResult(
            id = id,
            track = o.optString("trackName"),
            artist = o.optString("artistName"),
            album = o.optStringOrNull("albumName"),
            durationSec = o.optDouble("duration", 0.0),
            plain = o.optStringOrNull("plainLyrics"),
            synced = o.optStringOrNull("syncedLyrics"),
            instrumental = o.optBoolean("instrumental", false),
            madeHere = o.optBoolean("soranixMadeHere", false),
        )
    }

    fun toJson(r: LyricsResult): JSONObject = JSONObject()
        .put("id", r.id)
        .put("trackName", r.track)
        .put("artistName", r.artist)
        .put("albumName", r.album ?: JSONObject.NULL)
        .put("duration", r.durationSec)
        .put("plainLyrics", r.plain ?: JSONObject.NULL)
        .put("syncedLyrics", r.synced ?: JSONObject.NULL)
        .put("instrumental", r.instrumental)
        .put("soranixMadeHere", r.madeHere)

    /** optString turns JSON null into the text "null". */
    private fun JSONObject.optStringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }
}
