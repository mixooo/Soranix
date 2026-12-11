package io.github.mixooo.soranix.floating

import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import io.github.mixooo.soranix.R
import io.github.mixooo.soranix.lyrics.SongInfo
import io.github.mixooo.soranix.playback.RescanResult
import io.github.mixooo.soranix.playback.songLine

/**
 * Connects the floating player's views to the player. It only talks to [Player] (a MediaController),
 * so the floating window is a remote control: the music itself lives in PlaybackService.
 */
class PanelController(
    private val panel: View,
    private val bubble: BubbleView,
    private val prefs: SharedPreferences,
    private val onRescan: ((RescanResult?) -> Unit) -> Unit,
    /** ✨: open the lyrics screen for the playing song (MediaStore id, title, artist, album, length). */
    private val onMakeLyrics: (mediaId: Long, title: String, artist: String?, album: String?, durationMs: Long) -> Unit,
) : Player.Listener {

    private val context = panel.context
    private val time: LcdTimeView = panel.findViewById(R.id.time)
    private val playState: ImageView = panel.findViewById(R.id.play_state)
    private val title: TextView = panel.findViewById(R.id.song_title)
    private val info: TextView = panel.findViewById(R.id.song_info)
    private val seek: SeekBar = panel.findViewById(R.id.seek)
    private val playPause: ImageButton = panel.findViewById(R.id.btn_play_pause)
    private val shuffle: ImageButton = panel.findViewById(R.id.btn_shuffle)
    private val repeat: ImageButton = panel.findViewById(R.id.btn_repeat)
    private val playlistButton: ImageButton = panel.findViewById(R.id.btn_playlist)
    private val playlistBox: View = panel.findViewById(R.id.playlist_box)
    private val playlistCount: TextView = panel.findViewById(R.id.playlist_count)
    private val playlist: ListView = panel.findViewById(R.id.playlist)
    private val rescanButton: View = panel.findViewById(R.id.btn_rescan)
    private val adapter = PlaylistAdapter(context)
    private val tabSongs: TextView = panel.findViewById(R.id.tab_songs)
    private val tabLyrics: TextView = panel.findViewById(R.id.tab_lyrics)
    private val lyricsSearch: View = panel.findViewById(R.id.btn_lyrics_search)
    private val lyricsMake: View = panel.findViewById(R.id.btn_lyrics_make)
    private val lyricsList: ListView = panel.findViewById(R.id.lyrics)
    private var songsCount = ""
    private var lyricsTab = prefs.getBoolean(KEY_LYRICS_TAB, false)
    private val lyrics = LyricsController(
        context,
        lyricsList,
        onStatus = { if (lyricsTab) playlistCount.text = it },
        onSeek = { ms -> player?.run { seekTo(ms); if (!isPlaying) play() } },
    )

    private val tintOn = ColorStateList.valueOf(context.getColor(R.color.sx_accent))
    private val tintOff = ColorStateList.valueOf(context.getColor(R.color.sx_text))

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            player?.let { lyrics.tick(it.currentPosition) }
            if (player?.isPlaying == true) handler.postDelayed(this, TICK_MS)
        }
    }

    private var player: Player? = null
    private var seeking = false
    private var showRemaining = prefs.getBoolean(KEY_REMAINING, false)

    init {
        playlist.adapter = adapter
        playlist.setOnItemClickListener { _, _, position, _ ->
            player?.run {
                seekTo(position, 0L)
                play()
            }
        }
        panel.findViewById<View>(R.id.btn_prev).setOnClickListener { player?.seekToPrevious() }
        panel.findViewById<View>(R.id.btn_next).setOnClickListener { player?.seekToNext() }
        panel.findViewById<View>(R.id.btn_stop).setOnClickListener {
            player?.run {
                pause()
                seekTo(0L)
            }
        }
        playPause.setOnClickListener { player?.let(::togglePlay) }
        shuffle.setOnClickListener { player?.run { shuffleModeEnabled = !shuffleModeEnabled } }
        repeat.setOnClickListener {
            player?.run {
                repeatMode = when (repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
        }
        playlistButton.setOnClickListener { setPlaylistOpen(playlistBox.visibility != View.VISIBLE) }
        rescanButton.setOnClickListener { rescan() }
        tabSongs.setOnClickListener { setTab(lyrics = false) }
        tabLyrics.setOnClickListener { setTab(lyrics = true) }
        lyricsSearch.setOnClickListener { lyrics.search() }
        lyricsMake.setOnClickListener { makeLyrics() }
        time.setOnClickListener {
            showRemaining = !showRemaining
            prefs.edit { putBoolean(KEY_REMAINING, showRemaining) }
            updateProgress()
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                seeking = true
            }

            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) showTime(seekTarget(progress))
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                seeking = false
                val target = seekTarget(bar.progress)
                if (target != C.TIME_UNSET) player?.seekTo(target)
            }
        })
        title.isSelected = true // keeps the marquee scrolling in a window that never takes focus
        setTab(lyricsTab)
        setPlaylistOpen(prefs.getBoolean(KEY_PLAYLIST, false))
        showDisconnected()
    }

    fun attach(newPlayer: Player) {
        detach()
        player = newPlayer
        newPlayer.addListener(this)
        updateAll()
    }

    /** The window is going away for good. */
    fun release() {
        detach()
        lyrics.release()
    }

    fun detach() {
        player?.removeListener(this)
        player = null
        handler.removeCallbacks(ticker)
        showDisconnected()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(Player.EVENT_TIMELINE_CHANGED)) updatePlaylist()
        if (events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_MEDIA_METADATA_CHANGED,
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED,
            )
        ) {
            updateSong()
        }
        if (events.containsAny(
                Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
            )
        ) {
            updatePlayState()
        }
        updateProgress()
    }

    private fun updateAll() {
        updatePlaylist()
        updateSong()
        updatePlayState()
        updateProgress()
    }

    private fun updateSong() {
        val p = player ?: return
        val count = p.mediaItemCount
        val item = p.currentMediaItem
        if (count == 0 || item == null) {
            setTextIfChanged(title, context.getString(R.string.no_music))
            info.text = ""
            adapter.current = -1
            lyrics.setSong(null)
            return
        }
        val meta = item.mediaMetadata
        lyrics.setSong(
            SongInfo(
                title = meta.title?.toString().orEmpty(),
                artist = meta.artist?.toString()?.takeIf { it.isNotBlank() },
                durationMs = meta.durationMs ?: 0L,
            ),
        )
        val index = p.currentMediaItemIndex
        val line = songLine(meta.artist, meta.title)
        val length = meta.durationMs?.let { TimeText.duration(it) }.orEmpty()
        setTextIfChanged(
            title,
            if (length.isEmpty()) "${index + 1}. $line" else "${index + 1}. $line ($length)",
        )

        val parts = mutableListOf(context.getString(R.string.track_position, index + 1, count))
        if (p.shuffleModeEnabled) parts += context.getString(R.string.state_shuffle_on)
        when (p.repeatMode) {
            Player.REPEAT_MODE_ALL -> parts += context.getString(R.string.state_repeat_all)
            Player.REPEAT_MODE_ONE -> parts += context.getString(R.string.state_repeat_one)
            Player.REPEAT_MODE_OFF -> Unit
        }
        info.text = parts.joinToString(" · ")

        shuffle.isActivated = p.shuffleModeEnabled
        shuffle.imageTintList = if (p.shuffleModeEnabled) tintOn else tintOff
        val repeatOn = p.repeatMode != Player.REPEAT_MODE_OFF
        repeat.isActivated = repeatOn
        repeat.imageTintList = if (repeatOn) tintOn else tintOff
        repeat.setImageResource(if (p.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)

        adapter.current = index
    }

    private fun updatePlaylist() {
        val p = player ?: return
        val rows = List(p.mediaItemCount) { i ->
            val meta = p.getMediaItemAt(i).mediaMetadata
            PlaylistAdapter.Row(
                label = songLine(meta.artist, meta.title).let {
                    if (meta.mediaType == MediaMetadata.MEDIA_TYPE_VIDEO) context.getString(R.string.playlist_video, it) else it
                },
                time = meta.durationMs?.let { TimeText.duration(it) }.orEmpty(),
            )
        }
        adapter.submit(rows)
        songsCount = context.resources.getQuantityString(R.plurals.song_count, rows.size, rows.size)
        if (!lyricsTab) playlistCount.text = songsCount
    }

    private fun updatePlayState() {
        val p = player ?: return
        val showPause = isPlayingOrBuffering(p)
        playPause.setImageResource(if (showPause) R.drawable.ic_pause else R.drawable.ic_play)
        playPause.contentDescription = context.getString(if (showPause) R.string.cd_pause else R.string.cd_play)
        playState.setImageResource(
            when {
                p.isPlaying -> R.drawable.ic_play
                p.playbackState == Player.STATE_ENDED -> R.drawable.ic_stop
                p.mediaItemCount > 0 && p.currentPosition > 0 -> R.drawable.ic_pause
                else -> R.drawable.ic_stop
            },
        )
        bubble.playing = p.isPlaying
        handler.removeCallbacks(ticker)
        if (p.isPlaying) handler.post(ticker)
    }

    private fun updateProgress() {
        val p = player ?: return
        val duration = p.duration
        val position = p.currentPosition.coerceAtLeast(0L)
        val known = duration != C.TIME_UNSET && duration > 0
        if (!seeking) {
            seek.progress = if (known) (position * SEEK_MAX / duration).toInt() else 0
            showTime(position)
        }
        seek.isEnabled = known && p.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        bubble.progress = if (known) position.toFloat() / duration else 0f
    }

    private fun showTime(position: Long) {
        val duration = player?.duration ?: C.TIME_UNSET
        if (showRemaining && duration != C.TIME_UNSET && duration > 0) {
            time.setTime(TimeText.lcd(duration - position), remaining = true)
        } else {
            time.setTime(TimeText.lcd(position), remaining = false)
        }
    }

    private fun seekTarget(progress: Int): Long {
        val duration = player?.duration ?: return C.TIME_UNSET
        if (duration == C.TIME_UNSET || duration <= 0) return C.TIME_UNSET
        return duration * progress / SEEK_MAX
    }

    /** ⟳: Android indexes the music folders, the playlist reloads, and the header says what was found. */
    private fun rescan() {
        if (!rescanButton.isEnabled) return
        rescanButton.isEnabled = false
        rescanButton.alpha = 0.5f
        playlistCount.setText(R.string.rescan_scanning)
        onRescan { result ->
            rescanButton.isEnabled = true
            rescanButton.alpha = 1f
            playlistCount.text = if (result == null) {
                context.getString(R.string.rescan_failed)
            } else {
                val songs = context.resources.getQuantityString(R.plurals.song_count, result.songs, result.songs)
                if (result.added > 0) {
                    context.resources.getQuantityString(R.plurals.rescan_new, result.added, songs, result.added)
                } else {
                    context.getString(R.string.rescan_nothing_new, songs)
                }
            }
        }
    }

    private fun makeLyrics() {
        val item = player?.currentMediaItem ?: return
        val id = item.mediaId.toLongOrNull() ?: return
        val meta = item.mediaMetadata
        val title = meta.title?.toString()?.takeIf { it.isNotBlank() } ?: return
        onMakeLyrics(
            id,
            title,
            meta.artist?.toString()?.takeIf { it.isNotBlank() },
            meta.albumTitle?.toString()?.takeIf { it.isNotBlank() },
            meta.durationMs ?: 0L,
        )
    }

    /** SONGS or LYRICS in the box under the player; the choice is kept. */
    private fun setTab(lyrics: Boolean) {
        lyricsTab = lyrics
        prefs.edit { putBoolean(KEY_LYRICS_TAB, lyrics) }
        playlist.visibility = if (lyrics) View.GONE else View.VISIBLE
        lyricsList.visibility = if (lyrics) View.VISIBLE else View.GONE
        rescanButton.visibility = if (lyrics) View.GONE else View.VISIBLE
        lyricsSearch.visibility = if (lyrics) View.VISIBLE else View.GONE
        lyricsMake.visibility = if (lyrics) View.VISIBLE else View.GONE
        tabSongs.isActivated = !lyrics
        tabLyrics.isActivated = lyrics
        tabSongs.setTextColor(if (lyrics) tintOff else tintOn)
        tabLyrics.setTextColor(if (lyrics) tintOn else tintOff)
        playlistCount.text = if (lyrics) this.lyrics.status else songsCount
        this.lyrics.setVisible(lyrics && playlistBox.isVisible)
        if (lyrics) player?.let { this.lyrics.tick(it.currentPosition) }
    }

    private fun setPlaylistOpen(open: Boolean) {
        playlistBox.visibility = if (open) View.VISIBLE else View.GONE
        playlistButton.isActivated = open
        playlistButton.imageTintList = if (open) tintOn else tintOff
        prefs.edit { putBoolean(KEY_PLAYLIST, open) }
        lyrics.setVisible(open && lyricsTab)
        if (open && adapter.current >= 0) playlist.setSelection(adapter.current)
    }

    private fun showDisconnected() {
        setTextIfChanged(title, context.getString(R.string.connecting))
        info.text = ""
        time.setTime(TimeText.lcd(0), remaining = false)
        seek.progress = 0
        seek.isEnabled = false
        bubble.progress = 0f
        bubble.playing = false
    }

    /** Setting the same text again would restart the marquee from the beginning. */
    private fun setTextIfChanged(view: TextView, text: CharSequence) {
        if (view.text.toString() != text.toString()) view.text = text
    }

    private fun togglePlay(p: Player) {
        if (isPlayingOrBuffering(p)) {
            p.pause()
            return
        }
        when (p.playbackState) {
            Player.STATE_IDLE -> p.prepare()
            Player.STATE_ENDED -> p.seekToDefaultPosition()
            Player.STATE_BUFFERING, Player.STATE_READY -> Unit
        }
        p.play()
    }

    private fun isPlayingOrBuffering(p: Player): Boolean =
        p.playWhenReady && p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED

    private companion object {
        const val KEY_REMAINING = "time_remaining"
        const val KEY_PLAYLIST = "playlist_open"
        const val KEY_LYRICS_TAB = "lyrics_tab"
        const val SEEK_MAX = 1000L
        const val TICK_MS = 500L
    }
}
