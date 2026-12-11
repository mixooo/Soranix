package io.github.mixooo.soranix.lyrics

import io.github.mixooo.soranix.BuildConfig
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Uploads lyrics to LRCLIB (lrclib.net), as the desktop app's "Upload lyrics" does. Uploads are public for
 * everyone and can't be edited or deleted afterwards. Blocking: call it off the main thread.
 */
object LrclibPublisher {

    private const val BASE = "https://lrclib.net/api/"
    private const val TIMEOUT_MS = 30_000
    private const val USER_AGENT = "Soranix Android/${BuildConfig.VERSION_NAME} (https://github.com/mixooo/Soranix)"

    data class Song(val track: String, val artist: String, val album: String, val durationSec: Int)

    enum class Stage { CHECK, SENDING }

    /** What's missing before an upload can go: null when it can. */
    fun problem(song: Song, lyrics: LrcWriter.Upload): String? = when {
        song.track.isBlank() -> "the song's name"
        song.artist.isBlank() -> "the artist"
        song.album.isBlank() -> "the album"
        song.durationSec <= 0 -> "the song's length"
        lyrics.synced == null && lyrics.plain == null -> "the lyrics"
        else -> null
    }

    fun publish(song: Song, lyrics: LrcWriter.Upload, onStage: (Stage) -> Unit = {}, cancelled: () -> Boolean = { false }) {
        problem(song, lyrics)?.let { throw IOException("Missing $it") }
        onStage(Stage.CHECK)
        val challenge = JSONObject(call("request-challenge", null, null))
        val prefix = challenge.optString("prefix")
        val target = challenge.optString("target")
        if (!prefix.matches(Regex("[\\w-]+")) || !target.matches(Regex("[0-9a-fA-F]{64}"))) {
            throw IOException("LRCLIB sent an unexpected check")
        }
        val nonce = ProofOfWork.solve(prefix, target, cancelled = cancelled) ?: throw IOException("Cancelled")
        onStage(Stage.SENDING)
        val body = JSONObject()
            .put("trackName", song.track.trim())
            .put("artistName", song.artist.trim())
            .put("albumName", song.album.trim())
            .put("duration", song.durationSec)
        lyrics.plain?.let { body.put("plainLyrics", it) }
        lyrics.synced?.let { body.put("syncedLyrics", it) }
        call("publish", body.toString(), "$prefix:$nonce")
    }

    private fun call(path: String, json: String?, token: String?): String {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("User-Agent", USER_AGENT)
            token?.let { conn.setRequestProperty("X-Publish-Token", it) }
            if (json != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(json.toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val message = try {
                    JSONObject(text).optString("message")
                } catch (e: JSONException) {
                    ""
                }
                throw IOException(message.ifEmpty { "LRCLIB answered $code" })
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
