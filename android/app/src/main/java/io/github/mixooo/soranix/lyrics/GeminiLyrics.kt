package io.github.mixooo.soranix.lyrics

import android.content.ContentResolver
import android.net.Uri
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * Writes time-synced lyrics for a song by having Google's Gemini listen to it, with the user's own API key
 * (a free key from aistudio.google.com). The song file is sent to Google; nothing else is. Blocking: call it
 * off the main thread.
 */
class GeminiLyrics(private val resolver: ContentResolver, private val apiKey: String) {

    /** What went wrong, in words for the screen. */
    class Failure(val kind: Kind, message: String, cause: Throwable? = null) : IOException(message, cause)

    enum class Kind { BAD_KEY, QUOTA, REFUSED, NO_LYRICS_READ, FILE, NETWORK, OTHER }

    enum class Stage { SENDING, LISTENING }

    data class Song(val audio: Uri, val mimeType: String?, val sizeBytes: Long, val title: String, val artist: String?, val durationMs: Long)

    /** Returns the lyrics as LRC text, or null when Gemini heard no singing (an instrumental). */
    fun generate(song: Song, onStage: (Stage) -> Unit = {}): String? {
        // A music video: send only its sound (smaller, faster, and Gemini only needs to hear it).
        val sound = if (song.mimeType?.startsWith("video/") == true) AudioOnly.extract(resolver, song.audio) else null
        try {
            return generateFrom(
                if (sound == null) song else song.copy(audio = Uri.fromFile(sound), mimeType = "audio/mp4", sizeBytes = sound.length()),
                onStage,
            )
        } finally {
            sound?.delete()
        }
    }

    private fun generateFrom(song: Song, onStage: (Stage) -> Unit): String? {
        val mime = audioMime(song.mimeType)
        onStage(Stage.SENDING)
        // (a size Android doesn't know is sent inline: it's almost always a small file)
        val upload = if (song.sizeBytes > INLINE_LIMIT) uploadFile(song, mime) else null
        try {
            onStage(Stage.LISTENING)
            var last: Failure? = null
            for (model in MODELS) {
                try {
                    val answer = ask(model, song, mime, upload)
                    val parsed = LrcWriter.parseModelAnswer(answer)
                        ?: throw Failure(Kind.NO_LYRICS_READ, "Gemini's answer wasn't lyrics")
                    if (parsed.instrumental) return null
                    if (parsed.lines.isEmpty()) throw Failure(Kind.NO_LYRICS_READ, "Gemini wrote no lyrics")
                    return LrcWriter.toLrc(parsed.lines, song.durationMs)
                } catch (e: ModelGone) {
                    last = Failure(Kind.OTHER, "Gemini model $model isn't available", e)
                }
            }
            throw last ?: Failure(Kind.OTHER, "No Gemini model available")
        } finally {
            upload?.let { runCatching { delete(it.name) } }
        }
    }

    private class ModelGone : IOException()

    private class UploadedFile(val name: String, val uri: String)

    private fun ask(model: String, song: Song, mime: String, upload: UploadedFile?): String {
        val conn = open("$BASE/v1beta/models/$model:generateContent", "POST", READ_TIMEOUT_MS)
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setChunkedStreamingMode(64 * 1024)
        try {
            conn.outputStream.use { out -> writeRequest(out, song, mime, upload) }
            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code == 404) throw ModelGone()
            if (code !in 200..299) throw failureFor(code, body)
            return answerText(body)
        } catch (e: Failure) {
            throw e
        } catch (e: ModelGone) {
            throw e
        } catch (e: IOException) {
            throw Failure(Kind.NETWORK, "Couldn't reach Gemini", e)
        } finally {
            conn.disconnect()
        }
    }

    /** The request, with the song streamed in as base64 (no copy of the whole file in memory). */
    private fun writeRequest(out: OutputStream, song: Song, mime: String, upload: UploadedFile?) {
        val config = JSONObject()
            .put("responseMimeType", "application/json")
            .put("responseSchema", SCHEMA)
            .put("maxOutputTokens", 16384)
        val prompt = JSONObject().put("text", prompt(song.title, song.artist))
        if (upload != null) {
            val file = JSONObject().put("fileData", JSONObject().put("mimeType", mime).put("fileUri", upload.uri))
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(file).put(prompt))))
                .put("generationConfig", config)
            out.write(body.toString().toByteArray())
            return
        }
        val head = """{"contents":[{"role":"user","parts":[{"inlineData":{"mimeType":${JSONObject.quote(mime)},"data":""""
        out.write(head.toByteArray())
        openAudio(song).use { input ->
            val b64 = Base64.getEncoder().wrap(NonClosing(out))
            input.copyTo(b64, 64 * 1024)
            b64.close() // writes the padding; the wrapper keeps `out` open
        }
        out.write("\"}},$prompt]}],\"generationConfig\":$config}".toByteArray())
    }

    /** Gemini's Files API, for songs too big to send inline (FLAC, WAV). Removed again right after. */
    private fun uploadFile(song: Song, mime: String): UploadedFile {
        val size = song.sizeBytes.takeIf { it > 0 } ?: throw Failure(Kind.FILE, "Couldn't tell the song file's size")
        val start = open("$BASE/upload/v1beta/files", "POST", CONNECT_TIMEOUT_MS)
        val uploadUrl = try {
            start.setRequestProperty("X-Goog-Upload-Protocol", "resumable")
            start.setRequestProperty("X-Goog-Upload-Command", "start")
            start.setRequestProperty("X-Goog-Upload-Header-Content-Length", size.toString())
            start.setRequestProperty("X-Goog-Upload-Header-Content-Type", mime)
            start.setRequestProperty("Content-Type", "application/json")
            start.outputStream.use { it.write("""{"file":{"display_name":"soranix-song"}}""".toByteArray()) }
            val code = start.responseCode
            if (code !in 200..299) throw failureFor(code, readBody(start, code))
            start.getHeaderField("X-Goog-Upload-URL") ?: throw Failure(Kind.OTHER, "Gemini gave no upload address")
        } catch (e: IOException) {
            throw e as? Failure ?: Failure(Kind.NETWORK, "Couldn't reach Gemini", e)
        } finally {
            start.disconnect()
        }
        val send = URL(uploadUrl).openConnection() as HttpURLConnection
        try {
            send.requestMethod = "POST"
            send.doOutput = true
            send.connectTimeout = CONNECT_TIMEOUT_MS
            send.readTimeout = READ_TIMEOUT_MS
            send.setFixedLengthStreamingMode(size)
            send.setRequestProperty("X-Goog-Upload-Offset", "0")
            send.setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
            send.outputStream.use { out -> openAudio(song).use { it.copyTo(out, 64 * 1024) } }
            val code = send.responseCode
            val body = readBody(send, code)
            if (code !in 200..299) throw failureFor(code, body)
            val file = JSONObject(body).getJSONObject("file")
            val uploaded = UploadedFile(file.getString("name"), file.getString("uri"))
            waitUntilActive(uploaded, file.optString("state"))
            return uploaded
        } catch (e: JSONException) {
            throw Failure(Kind.OTHER, "Unexpected answer from Gemini", e)
        } catch (e: IOException) {
            throw e as? Failure ?: Failure(Kind.NETWORK, "Couldn't send the song to Gemini", e)
        } finally {
            send.disconnect()
        }
    }

    private fun waitUntilActive(file: UploadedFile, firstState: String) {
        var state = firstState
        var waited = 0L
        while (state == "PROCESSING" && waited < 60_000) {
            Thread.sleep(2_000)
            waited += 2_000
            val conn = open("$BASE/v1beta/${file.name}", "GET", CONNECT_TIMEOUT_MS)
            try {
                val code = conn.responseCode
                val body = readBody(conn, code)
                if (code !in 200..299) throw failureFor(code, body)
                state = JSONObject(body).optString("state")
            } finally {
                conn.disconnect()
            }
        }
        if (state == "FAILED") throw Failure(Kind.FILE, "Gemini couldn't read this song file")
    }

    private fun delete(name: String) {
        val conn = open("$BASE/v1beta/$name", "DELETE", CONNECT_TIMEOUT_MS)
        try {
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private fun openAudio(song: Song): InputStream = try {
        resolver.openInputStream(song.audio) ?: throw Failure(Kind.FILE, "Couldn't open the song file")
    } catch (e: SecurityException) {
        throw Failure(Kind.FILE, "No access to the song file", e)
    } catch (e: java.io.FileNotFoundException) {
        throw Failure(Kind.FILE, "The song file is gone", e)
    }

    private fun open(url: String, method: String, readTimeout: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            doOutput = method == "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            this.readTimeout = readTimeout
            // In a header, not the address, so the key never shows up in logs of addresses.
            setRequestProperty("x-goog-api-key", apiKey)
        }

    private fun readBody(conn: HttpURLConnection, code: Int): String =
        (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()

    /** NonClosing: closing the base64 wrapper must not close the request stream. */
    private class NonClosing(private val out: OutputStream) : OutputStream() {
        override fun write(b: Int) = out.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun close() = out.flush()
    }

    companion object {
        private const val BASE = "https://generativelanguage.googleapis.com"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 240_000

        /** Bigger songs go through the Files API (a request may be at most 20 MB, and base64 adds a third). */
        const val INLINE_LIMIT = 14L * 1024 * 1024

        /**
         * Tried in order; the next only when a model no longer exists. On test songs every model placed lines
         * within ~0.4 s (median); gemini-flash-latest broke them into lines most like the published lyrics
         * (about a minute a song; gemini-3.5-flash takes ~15 s but merges more lines).
         */
        val MODELS = listOf("gemini-flash-latest", "gemini-3.5-flash")

        private val SCHEMA: JSONObject = JSONObject(
            """{"type":"OBJECT","properties":{"instrumental":{"type":"BOOLEAN"},"language":{"type":"STRING"},
               "lines":{"type":"ARRAY","items":{"type":"OBJECT","properties":{"start":{"type":"STRING"},
               "end":{"type":"STRING"},"text":{"type":"STRING"}},"required":["start","end","text"]}}},
               "required":["instrumental","lines"]}""",
        )

        /** Times as "m:ss.xx" text: asked for as a number of seconds, a model wrote 1:24 as 124.00. */
        fun prompt(title: String, artist: String?): String {
            val who = if (artist.isNullOrBlank()) "\"$title\"" else "\"$title\" by $artist"
            return """
                Transcribe the sung lyrics of this song as time-synced lyrics (like an LRC file).

                The song is probably $who. Use that only to spell names and words right: write what is actually sung in this recording, with every repeat written out each time it is sung.

                Rules:
                - One entry per sung line, the way lyrics sites break lines: a short phrase, usually 3 to 8 words. Start a new entry wherever the singer pauses, and give a repeated hook (like the song's title sung on its own) its own entry every time.
                - "start": when the first word of the line starts, as minutes:seconds.hundredths from the beginning of the audio, like "0:07.25" or "2:31.80". "end": when its last word ends, the same way.
                - Go through the whole recording to its very end: the last sung line must be in the list.
                - The original language and script. Never translate or transliterate.
                - Only the words that are sung: no section labels, no descriptions like (instrumental), no speaker names.
                - If nothing is sung, return "instrumental": true and no lines.
            """.trimIndent()
        }

        /** The file's type as Gemini knows it (it takes mp3, m4a/aac, ogg/opus, flac, wav, aiff). */
        fun audioMime(mime: String?): String = when (val m = mime?.lowercase()?.substringBefore(';')?.trim()) {
            null, "" -> "audio/mpeg"
            "audio/mp3", "audio/mpeg3", "audio/x-mpeg" -> "audio/mpeg"
            "audio/x-m4a", "audio/m4a" -> "audio/mp4"
            "audio/opus", "application/ogg", "audio/x-ogg", "audio/vorbis" -> "audio/ogg"
            "audio/x-flac" -> "audio/flac"
            "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "audio/wav"
            "audio/x-aiff" -> "audio/aiff"
            else -> m
        }

        /** The text of the first answer, without the model's thoughts. */
        fun answerText(body: String): String {
            val o = try {
                JSONObject(body)
            } catch (e: JSONException) {
                throw Failure(Kind.OTHER, "Unexpected answer from Gemini", e)
            }
            o.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }?.let {
                throw Failure(Kind.REFUSED, "Gemini refused this song ($it)")
            }
            val candidate = o.optJSONArray("candidates")?.optJSONObject(0)
                ?: throw Failure(Kind.OTHER, "Gemini gave no answer")
            when (val reason = candidate.optString("finishReason")) {
                "", "STOP" -> Unit
                "MAX_TOKENS" -> throw Failure(Kind.NO_LYRICS_READ, "The lyrics came out too long; try again")
                "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT" ->
                    throw Failure(Kind.REFUSED, "Gemini wouldn't write these lyrics ($reason)")
                else -> throw Failure(Kind.OTHER, "Gemini stopped early ($reason)")
            }
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            return buildString {
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    if (!p.optBoolean("thought", false)) append(p.optString("text"))
                }
            }
        }

        fun failureFor(code: Int, body: String): Failure {
            val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
            val message = error?.optString("message").orEmpty()
            val status = error?.optString("status").orEmpty()
            return when {
                message.contains("API key", ignoreCase = true) || status == "UNAUTHENTICATED" || code == 401 ->
                    Failure(Kind.BAD_KEY, "Gemini didn't accept the API key")
                code == 429 || status == "RESOURCE_EXHAUSTED" ->
                    Failure(Kind.QUOTA, "Gemini's limit for this key is reached for now; try again later")
                code == 403 -> Failure(Kind.BAD_KEY, "This key isn't allowed to use Gemini" + if (message.isNotEmpty()) ": $message" else "")
                code == 413 -> Failure(Kind.FILE, "The song file is too big for Gemini")
                else -> Failure(Kind.OTHER, "Gemini answered $code" + if (message.isNotEmpty()) ": $message" else "")
            }
        }
    }
}
