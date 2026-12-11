package io.github.mixooo.soranix.floating

import android.content.Context
import android.widget.ListView
import io.github.mixooo.soranix.R
import io.github.mixooo.soranix.lyrics.LyricLine
import io.github.mixooo.soranix.lyrics.Lyrics
import io.github.mixooo.soranix.lyrics.LyricsResult
import io.github.mixooo.soranix.lyrics.LyricsStore
import io.github.mixooo.soranix.lyrics.Lrclib
import io.github.mixooo.soranix.lyrics.SongInfo
import io.github.mixooo.soranix.playback.songLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * The LYRICS tab. A song's lyrics are the ones you picked, saved on the phone. Without a pick, opening
 * the tab searches LRCLIB and lists what it found, best match first, to pick from; 🔍 searches again to
 * pick other ones. Synced lyrics light the line being sung; tapping a line jumps there.
 */
class LyricsController(
    context: Context,
    private val list: ListView,
    private val onStatus: (String) -> Unit,
    private val onSeek: (Long) -> Unit,
) {
    private val res = context.resources
    private val store = LyricsStore(context)
    private val adapter = LyricsAdapter(context)
    private val scope = MainScope()
    private var job: Job? = null

    private var song: SongInfo? = null
    private var visible = false
    private var lines: List<LyricLine> = emptyList()
    private var results: List<LyricsResult> = emptyList()
    private var picking = false
    private var lastLine = -2

    /** Looked on LRCLIB for this song already: opening the tab again doesn't ask again (🔍 does). */
    private var searched = false

    /** What the header says while the tab is open. */
    var status: String = ""
        private set(value) {
            field = value
            if (visible) onStatus(value)
        }

    /** Lyrics saved elsewhere (the lyrics screen) show up here right away. */
    private val storeListener: (String) -> Unit = { key ->
        list.post { if (key == song?.key && !picking) showSaved() }
    }

    init {
        LyricsStore.addListener(storeListener)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            if (picking) {
                results.getOrNull(position)?.let(::pick)
            } else {
                lines.getOrNull(position)?.let { onSeek(it.timeMs) }
            }
        }
    }

    /** The playing song changed (null: nothing to play). */
    fun setSong(info: SongInfo?) {
        if (info == song) return
        song = info
        searched = false
        job?.cancel()
        showSaved()
    }

    /** The tab was opened or closed. Opening it on a song without lyrics looks for some. */
    fun setVisible(open: Boolean) {
        visible = open
        if (open) {
            onStatus(status)
            if (song != null && !searched && !picking && job?.isActive != true && !hasSavedText) search()
        }
    }

    /** 🔍: look for lyrics again and list them to pick from. */
    fun search() {
        val info = song ?: return
        job?.cancel()
        searched = true
        picking = false
        lines = emptyList()
        adapter.submit(emptyList())
        status = res.getString(R.string.lyrics_searching)
        job = scope.launch {
            val found = try {
                withContext(Dispatchers.IO) { Lrclib.search(info) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                status = res.getString(R.string.lyrics_offline)
                message(res.getString(R.string.lyrics_offline_text))
                return@launch
            }
            if (info != song) return@launch
            if (found.isEmpty()) {
                status = res.getString(R.string.lyrics_none_found)
                message(res.getString(R.string.lyrics_none_found_text))
                return@launch
            }
            results = found
            picking = true
            status = res.getQuantityString(R.plurals.lyrics_pick, found.size, found.size)
            adapter.submit(found.map { LyricsAdapter.Row(songLine(it.artist, it.track), detail(it)) })
            list.setSelection(0)
        }
    }

    /** Called every half second while playing: lights the line being sung and keeps it in view. */
    fun tick(positionMs: Long) {
        if (lines.isEmpty() || picking) return
        val i = Lyrics.currentLine(lines, positionMs)
        if (i == lastLine) return
        lastLine = i
        adapter.current = i
        if (visible && i >= 0) list.smoothScrollToPositionFromTop(i, list.height / 3, SCROLL_MS)
    }

    fun release() {
        LyricsStore.removeListener(storeListener)
        scope.cancel()
    }

    private var hasSavedText = false

    private fun showSaved() {
        picking = false
        results = emptyList()
        lines = emptyList()
        lastLine = -2
        hasSavedText = false
        val info = song
        if (info == null) {
            status = ""
            message(res.getString(R.string.lyrics_none_playing))
            return
        }
        adapter.submit(emptyList())
        status = ""
        job = scope.launch {
            val saved = withContext(Dispatchers.IO) { store.load(info) }
            if (info != song) return@launch
            if (saved == null) {
                status = ""
                message(res.getString(R.string.lyrics_not_saved))
                if (visible && !searched) search()
            } else {
                show(saved)
            }
        }
    }

    private fun pick(result: LyricsResult) {
        val info = song ?: return
        job?.cancel()
        job = scope.launch {
            withContext(Dispatchers.IO) { store.save(info, result) }
            if (info == song) show(result)
        }
    }

    private fun show(result: LyricsResult) {
        picking = false
        results = emptyList()
        lastLine = -2
        hasSavedText = true
        val synced = Lyrics.parseLrc(result.synced)
        val kind = when {
            result.instrumental -> null
            synced.isNotEmpty() -> res.getString(R.string.lyrics_status_synced)
            else -> res.getString(R.string.lyrics_status_text)
        }
        val source = res.getString(if (result.madeHere) R.string.lyrics_status_made else R.string.lyrics_status_saved)
        status = listOfNotNull(source, kind).joinToString(" · ")
        when {
            result.instrumental -> {
                lines = emptyList()
                message(res.getString(R.string.lyrics_instrumental))
            }
            synced.isNotEmpty() -> {
                lines = synced
                adapter.submit(synced.map { LyricsAdapter.Row(it.text.ifBlank { "♪" }) })
                list.setSelection(0)
            }
            else -> {
                lines = emptyList()
                adapter.submit(result.plain.orEmpty().lines().map { LyricsAdapter.Row(it) })
                list.setSelection(0)
            }
        }
    }

    private fun message(text: String) {
        lines = emptyList()
        adapter.submit(listOf(LyricsAdapter.Row(text)))
    }

    private fun detail(r: LyricsResult): String {
        val kind = when {
            r.instrumental -> res.getString(R.string.lyrics_result_instrumental)
            !r.synced.isNullOrBlank() -> res.getString(R.string.lyrics_result_synced)
            else -> res.getString(R.string.lyrics_result_text)
        }
        return listOfNotNull(r.album, TimeText.duration((r.durationSec * 1000).toLong()), kind).joinToString(" · ")
    }

    private companion object {
        const val SCROLL_MS = 300
    }
}
