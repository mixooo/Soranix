package io.github.mixooo.soranix.lyrics

import android.content.ContentResolver
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Generating and uploading lyrics run here, outside any screen, so they carry on when the lyrics screen
 * rotates or is left. One job at a time; the screen shows [state] when it is for its song.
 */
object LyricsWork {

    sealed interface State {
        val songKey: String

        data class Generating(override val songKey: String, val stage: GeminiLyrics.Stage) : State
        data class Generated(override val songKey: String, val lrc: String?) : State
        data class Uploading(override val songKey: String, val stage: LrclibPublisher.Stage) : State
        data class Uploaded(override val songKey: String) : State
        data class Failed(
            override val songKey: String,
            val message: String,
            val badKey: Boolean = false,
            val upload: Boolean = false,
        ) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()
    private var job: Job? = null

    /**
     * Generating or uploading. Read from the state, not the coroutine: the final state is published while
     * the job is still finishing, and a screen asking the job then saw "busy" and kept its buttons off.
     */
    val busy: Boolean get() = isWorking(_state.value)

    fun isWorking(state: State?): Boolean = state is State.Generating || state is State.Uploading

    /** A job that ends without a result (cancelled) mustn't leave "busy" behind. */
    private fun Job.clearWhenStuck(): Job = apply {
        invokeOnCompletion { if (isWorking(_state.value)) _state.value = null }
    }

    /** Has Gemini listen to the song; the result is saved as the song's lyrics on the phone right away. */
    fun generate(context: Context, song: SongInfo, audio: GeminiLyrics.Song, apiKey: String) {
        if (busy) return
        val app = context.applicationContext
        val resolver: ContentResolver = app.contentResolver
        job = scope.launch {
            _state.value = State.Generating(song.key, GeminiLyrics.Stage.SENDING)
            _state.value = try {
                val lrc = withContext(Dispatchers.IO) {
                    GeminiLyrics(resolver, apiKey).generate(audio) { stage ->
                        _state.value = State.Generating(song.key, stage)
                    }
                }
                if (lrc != null) withContext(Dispatchers.IO) { LyricsStore(app).saveMadeHere(song, lrc) }
                State.Generated(song.key, lrc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiLyrics.Failure) {
                State.Failed(song.key, e.message.orEmpty(), badKey = e.kind == GeminiLyrics.Kind.BAD_KEY)
            } catch (e: IOException) {
                State.Failed(song.key, e.message ?: "Couldn't reach Gemini")
            }
        }.clearWhenStuck()
    }

    /** Uploads to LRCLIB (public, permanent: the screen asks first). */
    fun upload(songKey: String, song: LrclibPublisher.Song, lyrics: LrcWriter.Upload) {
        if (busy) return
        job = scope.launch {
            _state.value = State.Uploading(songKey, LrclibPublisher.Stage.CHECK)
            _state.value = try {
                withContext(Dispatchers.IO) {
                    val work = coroutineContext
                    LrclibPublisher.publish(
                        song,
                        lyrics,
                        onStage = { _state.value = State.Uploading(songKey, it) },
                        cancelled = { !work.isActive },
                    )
                    ensureActive()
                }
                State.Uploaded(songKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                State.Failed(songKey, e.message ?: "Couldn't reach lrclib.net", upload = true)
            } catch (e: org.json.JSONException) {
                State.Failed(songKey, "Unexpected answer from lrclib.net", upload = true)
            }
        }.clearWhenStuck()
    }

    /** Saves lyrics written on the phone without holding up the screen (also when it is closing). */
    fun saveInBackground(context: Context, song: SongInfo, text: String) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) { LyricsStore(app).saveMadeHere(song, text) }
    }

    /** Forget a finished result (the screen showed it). */
    fun clear(songKey: String) {
        val s = _state.value
        if (s != null && s.songKey == songKey && !busy) _state.value = null
    }
}
