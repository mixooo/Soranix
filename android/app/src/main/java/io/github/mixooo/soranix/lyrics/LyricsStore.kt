package io.github.mixooo.soranix.lyrics

import android.content.Context
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The lyrics you picked, one small file per song in the app's own storage, so they show up again
 * instantly and without a connection.
 */
class LyricsStore(context: Context) {

    private val dir = File(context.filesDir, "lyrics")

    fun load(song: SongInfo): LyricsResult? {
        val file = fileFor(song)
        if (!file.isFile) return null
        return try {
            Lrclib.fromJson(JSONObject(file.readText()))
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't read saved lyrics", e)
            null
        } catch (e: JSONException) {
            Log.w(TAG, "Saved lyrics are damaged, ignoring them", e)
            null
        }
    }

    fun save(song: SongInfo, lyrics: LyricsResult) {
        try {
            dir.mkdirs()
            // Write a temporary file first, so a crash mid-write never leaves half a file.
            val tmp = File(dir, fileFor(song).name + ".tmp")
            tmp.writeText(Lrclib.toJson(lyrics).toString())
            if (!tmp.renameTo(fileFor(song))) throw IOException("rename failed")
            changed(song)
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't save lyrics", e)
        }
    }

    /** Saves lyrics written on this phone (generated, maybe edited) as the song's lyrics. */
    fun saveMadeHere(song: SongInfo, lrcOrText: String) {
        val synced = LrcWriter.isSynced(lrcOrText)
        val upload = LrcWriter.forUpload(lrcOrText)
        save(
            song,
            LyricsResult(
                id = 0,
                track = song.title,
                artist = song.artist.orEmpty(),
                album = null,
                durationSec = song.durationMs / 1000.0,
                plain = upload.plain,
                synced = if (synced) upload.synced else null,
                instrumental = false,
                madeHere = true,
            ),
        )
    }

    private fun fileFor(song: SongInfo): File {
        val digest = MessageDigest.getInstance("SHA-1").digest(song.key.toByteArray())
        return File(dir, digest.joinToString("") { "%02x".format(it) } + ".json")
    }

    companion object {
        private const val TAG = "SoranixLyrics"
        private val listeners = java.util.concurrent.CopyOnWriteArraySet<(String) -> Unit>()

        /** Told the song's key whenever its saved lyrics change (called on the thread that saved them). */
        fun addListener(listener: (String) -> Unit) {
            listeners += listener
        }

        fun removeListener(listener: (String) -> Unit) {
            listeners -= listener
        }

        private fun changed(song: SongInfo) = listeners.forEach { it(song.key) }
    }
}
