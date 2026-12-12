package io.github.mixooo.soranix.lyrics

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.mixooo.soranix.R
import io.github.mixooo.soranix.floating.TimeText
import io.github.mixooo.soranix.playback.LocalLibrary
import io.github.mixooo.soranix.playback.PlaybackService
import io.github.mixooo.soranix.playback.songLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.ExecutionException

/**
 * The lyrics screen for one song (opened with ✎ in the floating player's LYRICS tab): Gemini writes time-synced
 * lyrics; you play the song here and fix each line's timing (half a second at a time) and words; keep them on the
 * phone; and can upload them to LRCLIB for everyone.
 */
class LyricsStudioActivity : ComponentActivity(), Player.Listener {

    private lateinit var song: SongInfo
    private var mediaId = -1L
    private var album = ""
    private val store by lazy { LyricsStore(this) }
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private lateinit var keyBox: View
    private lateinit var keyInput: EditText
    private lateinit var changeKey: Button
    private lateinit var generate: Button
    private lateinit var save: Button
    private lateinit var upload: Button
    private lateinit var progress: View
    private lateinit var status: TextView
    private lateinit var uploadProgress: View
    private lateinit var uploadStatus: TextView
    private lateinit var lineBox: LinearLayout
    private lateinit var editor: EditText
    private lateinit var kind: TextView
    private lateinit var rawToggle: Button
    private lateinit var play: ImageButton
    private lateinit var playTime: TextView
    private lateinit var allEarlier: View
    private lateinit var allLater: View
    private lateinit var upTrack: EditText
    private lateinit var upArtist: EditText
    private lateinit var upAlbum: EditText
    private lateinit var upLength: EditText
    private lateinit var lrclibLink: TextView
    private lateinit var restart: View
    private lateinit var back10: View
    private lateinit var forward10: View
    private var linkJob: Job? = null

    /** The lyrics being edited, one entry per row; the text editor ("Edit as text") replaces them while open. */
    private val lines = ArrayList<LrcWriter.EditLine>()
    private val rows = ArrayList<Row>()
    private var rawMode = false
    private var dirty = false
    private var lit = -1

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updatePlayer()
            if (controller?.isPlaying == true) handler.postDelayed(this, TICK_MS)
        }
    }

    private class Row(val view: View, val time: TextView, val text: EditText)

    private val apiKey: String get() = prefs.getString(KEY_GEMINI, null).orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val title = intent.getStringExtra(EXTRA_TITLE)
        mediaId = intent.getLongExtra(EXTRA_MEDIA_ID, -1)
        if (title.isNullOrBlank() || mediaId < 0) {
            finish()
            return
        }
        song = SongInfo(title, intent.getStringExtra(EXTRA_ARTIST), intent.getLongExtra(EXTRA_DURATION, 0))
        album = intent.getStringExtra(EXTRA_ALBUM).orEmpty()
        setContentView(R.layout.activity_lyrics_studio)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        bindViews()
        val length = song.durationMs.takeIf { it > 0 }?.let { TimeText.duration(it) }
        findViewById<TextView>(R.id.studio_song).text =
            if (length != null) getString(R.string.studio_song_length, songLine(song.artist, song.title), length) else songLine(song.artist, song.title)

        if (savedInstanceState == null) {
            upTrack.setText(song.title)
            upArtist.setText(song.artist.orEmpty())
            upAlbum.setText(album)
            upLength.setText(length.orEmpty())
            lifecycleScope.launch {
                val folder = withContext(Dispatchers.IO) { folderName() }
                // Without an album tag Android uses the folder's name ("Music", "WhatsApp"): not the album.
                if (folder != null && album.equals(folder, ignoreCase = true) && upAlbum.text.toString() == album) {
                    upAlbum.setText("")
                    upAlbum.hint = getString(R.string.studio_album_hint, folder)
                }
                val saved = withContext(Dispatchers.IO) { store.load(song) }
                if (saved != null && lines.isEmpty() && !rawMode) setText(saved.synced ?: saved.plain.orEmpty(), dirty = false)
                // (after the album check, so a folder name isn't looked up as the album)
                if (saved != null) refreshLink(saved.id)
            }
        } else {
            setText(savedInstanceState.getString(STATE_TEXT).orEmpty(), savedInstanceState.getBoolean(STATE_DIRTY))
            if (savedInstanceState.getBoolean(STATE_RAW)) setRawMode(true)
            if (currentText().isNotBlank()) refreshLink()
        }
        showKeyBox(apiKey.isEmpty())
        updateKind()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LyricsWork.state.collect { show(it) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        connect()
    }

    override fun onStop() {
        // Leaving the screen keeps what was changed (the floating player shows it right away).
        if (dirty && currentText().isNotBlank()) {
            LyricsWork.saveInBackground(this, song, currentText())
            dirty = false
        }
        handler.removeCallbacks(ticker)
        controller?.removeListener(this)
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::song.isInitialized) return
        outState.putString(STATE_TEXT, currentText())
        outState.putBoolean(STATE_RAW, rawMode)
        outState.putBoolean(STATE_DIRTY, dirty)
    }

    private fun bindViews() {
        keyBox = findViewById(R.id.key_box)
        keyInput = findViewById(R.id.key_input)
        changeKey = findViewById(R.id.btn_change_key)
        generate = findViewById(R.id.btn_generate)
        save = findViewById(R.id.btn_save)
        upload = findViewById(R.id.btn_upload)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.studio_status)
        uploadProgress = findViewById(R.id.upload_progress)
        uploadStatus = findViewById(R.id.upload_status)
        lineBox = findViewById(R.id.lines)
        editor = findViewById(R.id.editor)
        kind = findViewById(R.id.editor_kind)
        rawToggle = findViewById(R.id.btn_raw)
        play = findViewById(R.id.btn_play)
        playTime = findViewById(R.id.play_time)
        allEarlier = findViewById(R.id.btn_all_earlier)
        allLater = findViewById(R.id.btn_all_later)
        upTrack = findViewById(R.id.up_track)
        upArtist = findViewById(R.id.up_artist)
        upAlbum = findViewById(R.id.up_album)
        upLength = findViewById(R.id.up_runtime)
        lrclibLink = findViewById(R.id.lrclib_link)
        lrclibLink.paintFlags = lrclibLink.paintFlags or Paint.UNDERLINE_TEXT_FLAG

        findViewById<Button>(R.id.btn_get_key).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, KEY_PAGE.toUri()))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, KEY_PAGE, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btn_save_key).setOnClickListener { saveKey() }
        changeKey.setOnClickListener { showKeyBox(true) }
        generate.setOnClickListener { onGenerate() }
        save.setOnClickListener { onSave() }
        upload.setOnClickListener { onUpload() }
        rawToggle.setOnClickListener { setRawMode(!rawMode) }
        play.setOnClickListener { onPlay() }
        allEarlier.setOnClickListener { shiftAll(-SHIFT_MS) }
        allLater.setOnClickListener { shiftAll(SHIFT_MS) }
        restart = findViewById(R.id.btn_restart)
        back10 = findViewById(R.id.btn_back10)
        forward10 = findViewById(R.id.btn_forward10)
        restart.setOnClickListener { playThisSong(0) }
        back10.setOnClickListener { seekBy(-SEEK_MS) }
        forward10.setOnClickListener { seekBy(SEEK_MS) }
        editor.addTextChangedListener(watcher {
            if (rawMode) {
                dirty = true
                updateKind()
            }
        })
    }

    // ---------------------------------------------------------------- the lines

    private fun currentText(): String = if (rawMode) editor.text.toString() else LrcWriter.editText(lines)

    /** Shows [text] (LRC or plain) as rows. */
    private fun setText(text: String, dirty: Boolean) {
        lines.clear()
        lines += LrcWriter.editLines(text)
        if (rawMode) editor.setText(text)
        buildRows()
        this.dirty = dirty
        updateKind()
    }

    private fun buildRows() {
        lineBox.removeAllViews()
        rows.clear()
        lit = -1
        val inflater = layoutInflater
        lines.forEachIndexed { i, line ->
            val view = inflater.inflate(R.layout.item_studio_line, lineBox, false)
            val row = Row(view, view.findViewById(R.id.line_time), view.findViewById(R.id.line_text))
            row.text.setText(line.text)
            // One line of lyrics, but long ones wrap instead of scrolling sideways.
            row.text.setHorizontallyScrolling(false)
            row.text.maxLines = 4
            row.text.addTextChangedListener(watcher { s ->
                if (lines.getOrNull(i)?.text != s) {
                    lines[i] = lines[i].copy(text = s)
                    dirty = true
                    updateKind()
                }
            })
            view.findViewById<View>(R.id.line_earlier).setOnClickListener { shift(i, -SHIFT_MS) }
            view.findViewById<View>(R.id.line_later).setOnClickListener { shift(i, SHIFT_MS) }
            row.time.setOnClickListener { jumpTo(i) }
            row.time.setOnLongClickListener {
                setToNow(i)
                true
            }
            showTime(row, line)
            lineBox.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            rows += row
        }
        updatePlayer()
    }

    private fun showTime(row: Row, line: LrcWriter.EditLine) {
        row.time.text = line.timeMs?.let { LrcWriter.stamp(it).removeSurrounding("[", "]") } ?: getString(R.string.studio_no_time)
    }

    /** One line, half a second earlier or later. */
    private fun shift(i: Int, deltaMs: Long) {
        val line = lines.getOrNull(i) ?: return
        lines[i] = line.shifted(deltaMs)
        rows.getOrNull(i)?.let { showTime(it, lines[i]) }
        dirty = true
        updatePlayer()
    }

    private fun shiftAll(deltaMs: Long) {
        if (rawMode) setRawMode(false)
        for (i in lines.indices) {
            lines[i] = lines[i].shifted(deltaMs)
            rows.getOrNull(i)?.let { showTime(it, lines[i]) }
        }
        if (lines.isNotEmpty()) dirty = true
        updatePlayer()
    }

    /** Tap a time: the song plays from there. */
    private fun jumpTo(i: Int) {
        val t = lines.getOrNull(i)?.timeMs ?: return
        playThisSong(t)
    }

    /** Hold a time: the line starts at the moment playing now. */
    private fun setToNow(i: Int) {
        val c = controller ?: return
        if (!isThisSong(c) || i !in lines.indices) return
        val now = c.currentPosition.coerceAtLeast(0)
        lines[i] = lines[i].copy(timeMs = now)
        rows.getOrNull(i)?.let { showTime(it, lines[i]) }
        dirty = true
        Toast.makeText(this, getString(R.string.studio_time_set, LrcWriter.stamp(now).removeSurrounding("[", "]")), Toast.LENGTH_SHORT).show()
        updatePlayer()
    }

    private fun setRawMode(raw: Boolean) {
        if (raw == rawMode) return
        if (raw) {
            editor.setText(LrcWriter.editText(lines))
            rawMode = true
        } else {
            rawMode = false
            val text = editor.text.toString()
            lines.clear()
            lines += LrcWriter.editLines(text)
            buildRows()
        }
        editor.isVisible = raw
        lineBox.isVisible = !raw
        rawToggle.setText(if (raw) R.string.studio_edit_lines else R.string.studio_edit_text)
        updateKind()
    }

    // ---------------------------------------------------------------- listening

    private fun connect() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) return@addListener
            val c = try {
                future.get()
            } catch (e: ExecutionException) {
                Log.w(TAG, "Can't connect to the player", e)
                return@addListener
            } catch (e: java.util.concurrent.CancellationException) {
                return@addListener
            }
            controller = c
            c.addListener(this)
            updatePlayer()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onEvents(player: Player, events: Player.Events) = updatePlayer()

    private fun isThisSong(c: Player): Boolean = c.currentMediaItem?.mediaId == mediaId.toString()

    private fun onPlay() {
        val c = controller ?: return
        when {
            !isThisSong(c) -> playThisSong(0)
            c.isPlaying -> c.pause()
            else -> {
                if (c.playbackState == Player.STATE_ENDED) c.seekTo(0)
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                c.play()
            }
        }
    }

    /** 10 seconds back or forward in this song (starting it first if another one is on). */
    private fun seekBy(deltaMs: Long) {
        val c = controller ?: return
        if (!isThisSong(c)) {
            playThisSong(deltaMs.coerceAtLeast(0))
            return
        }
        val length = c.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: song.durationMs
        var to = (c.currentPosition + deltaMs).coerceAtLeast(0)
        if (length > 0) to = to.coerceAtMost(length - 1)
        c.seekTo(to)
        updatePlayer()
    }

    /** Plays this song from [positionMs], switching to it if another one is on. */
    private fun playThisSong(positionMs: Long) {
        val c = controller ?: return
        if (isThisSong(c)) {
            c.seekTo(positionMs)
        } else {
            val index = (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == mediaId.toString() } ?: return
            c.seekTo(index, positionMs)
        }
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    /** The play button, the clock, and the line being sung lit. */
    private fun updatePlayer() {
        val c = controller
        val mine = c != null && isThisSong(c)
        val playing = mine && c.isPlaying
        play.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = getString(if (playing) R.string.cd_pause else R.string.cd_play)
        play.isEnabled = c != null
        for (b in listOf(restart, back10, forward10)) b.isEnabled = c != null
        playTime.text = if (mine) {
            val dur = c.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: song.durationMs
            TimeText.duration(c.currentPosition.coerceAtLeast(0)) + " / " + TimeText.duration(dur)
        } else {
            ""
        }
        highlight(if (mine && !rawMode) LrcWriter.lineAt(lines, c.currentPosition) else -1)
        handler.removeCallbacks(ticker)
        if (playing) handler.postDelayed(ticker, TICK_MS)
    }

    private fun highlight(index: Int) {
        if (index == lit) return
        rows.getOrNull(lit)?.let { style(it, false) }
        lit = index
        rows.getOrNull(index)?.let { style(it, true) }
    }

    private fun style(row: Row, on: Boolean) {
        val color = getColor(if (on) R.color.sx_text else R.color.sx_accent)
        row.time.setTextColor(color)
        row.text.setTextColor(color)
        row.text.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
        row.view.setBackgroundColor(if (on) getColor(R.color.sx_accent_dim) else Color.TRANSPARENT)
    }

    // ---------------------------------------------------------------- key, generate, save, upload

    private fun showKeyBox(show: Boolean) {
        keyBox.isVisible = show
        changeKey.isVisible = !show
        if (show) keyInput.setText(apiKey)
    }

    private fun saveKey(): Boolean {
        val key = keyInput.text.toString().trim()
        if (key.isEmpty()) {
            setStatus(getString(R.string.studio_key_needed), bad = true)
            keyInput.requestFocus()
            return false
        }
        prefs.edit { putString(KEY_GEMINI, key) }
        showKeyBox(false)
        setStatus(getString(R.string.studio_key_saved))
        return true
    }

    private fun onGenerate() {
        if (keyBox.isVisible && !saveKey()) return
        if (apiKey.isEmpty()) {
            showKeyBox(true)
            setStatus(getString(R.string.studio_key_needed), bad = true)
            return
        }
        if (LyricsWork.busy) {
            setStatus(getString(R.string.studio_busy), bad = true)
            return
        }
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) { store.load(song) }
            if (saved == null && currentText().isBlank()) {
                startGenerating()
            } else {
                AlertDialog.Builder(this@LyricsStudioActivity)
                    .setTitle(R.string.studio_replace_title)
                    .setMessage(R.string.studio_replace_text)
                    .setPositiveButton(R.string.studio_replace_ok) { _, _ -> startGenerating() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun startGenerating() {
        lifecycleScope.launch {
            val audio = withContext(Dispatchers.IO) { audioFile() }
            if (audio == null) {
                setStatus(getString(R.string.studio_no_song), bad = true)
                return@launch
            }
            LyricsWork.generate(this@LyricsStudioActivity, song, audio, apiKey)
        }
    }

    /** The song file (or music video), its type and size, from MediaStore. */
    private fun audioFile(): GeminiLyrics.Song? {
        val uri = LocalLibrary(this).uriOf(mediaId) ?: return null
        val columns = arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE)
        return try {
            contentResolver.query(uri, columns, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                GeminiLyrics.Song(uri, c.getString(0), c.getLong(1), song.title, song.artist, song.durationMs)
            }
        } catch (e: SecurityException) {
            null
        }
    }

    /** The name of the folder the song file is in. */
    private fun folderName(): String? {
        val uri = LocalLibrary(this).uriOf(mediaId) ?: return null
        // RELATIVE_PATH is Android 10+; before that the file path is readable.
        @Suppress("DEPRECATION")
        val column = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        return try {
            contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val path = c.getString(0)?.trimEnd('/') ?: return null
                @Suppress("DEPRECATION")
                val folder = if (column == MediaStore.MediaColumns.DATA) path.substringBeforeLast('/') else path
                folder.substringAfterLast('/').takeIf { it.isNotEmpty() }
            }
        } catch (e: RuntimeException) {
            null
        }
    }

    private fun onSave() {
        val text = currentText()
        if (text.isBlank()) {
            setStatus(getString(R.string.studio_nothing_to_save), bad = true)
            return
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { store.saveMadeHere(song, text) }
            dirty = false
            setStatus(getString(R.string.studio_saved))
            // The status line is at the top; the Save button is far below it.
            Toast.makeText(this@LyricsStudioActivity, R.string.studio_saved, Toast.LENGTH_SHORT).show()
            refreshLink()
        }
    }

    /**
     * Shows the song's LRCLIB entry under Save, when it has one: [knownId] for lyrics picked from LRCLIB,
     * otherwise LRCLIB is asked with the details in the upload form (after an upload: exactly what went up).
     */
    private fun refreshLink(knownId: Long = 0) {
        linkJob?.cancel()
        if (knownId > 0) {
            showLink(knownId)
            return
        }
        val track = upTrack.text.toString().trim().ifEmpty { song.title }
        val artist = upArtist.text.toString().trim().ifEmpty { song.artist.orEmpty() }
        if (artist.isEmpty()) {
            showLink(null)
            return
        }
        val album = upAlbum.text.toString().trim()
        val seconds = parseLength(upLength.text.toString()).takeIf { it > 0 } ?: (song.durationMs / 1000).toInt()
        linkJob = lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                try {
                    Lrclib.lookUp(track, artist, album, seconds)
                } catch (e: IOException) {
                    null // offline or LRCLIB down: just no link
                } catch (e: JSONException) {
                    null
                }
            }
            showLink(found?.id)
        }
    }

    private fun showLink(id: Long?) {
        if (id == null || id <= 0) {
            lrclibLink.isVisible = false
            return
        }
        val url = Lrclib.pageUrl(id)
        lrclibLink.text = getString(R.string.studio_on_lrclib, url.removePrefix("https://"))
        lrclibLink.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, url, Toast.LENGTH_LONG).show()
            }
        }
        lrclibLink.isVisible = true
    }

    private fun onUpload() {
        val text = currentText()
        val lyrics = LrcWriter.forUpload(text)
        val meta = LrclibPublisher.Song(
            track = upTrack.text.toString().trim(),
            artist = upArtist.text.toString().trim(),
            album = upAlbum.text.toString().trim(),
            durationSec = parseLength(upLength.text.toString()),
        )
        LrclibPublisher.problem(meta, lyrics)?.let {
            setStatus(getString(R.string.studio_upload_missing, it), bad = true, view = uploadStatus)
            return
        }
        if (LyricsWork.busy) {
            setStatus(getString(R.string.studio_busy), bad = true, view = uploadStatus)
            return
        }
        val kindWord = getString(if (lyrics.synced != null) R.string.studio_kind_word_synced else R.string.studio_kind_word_plain)
        val length = TimeText.duration(meta.durationSec * 1000L)
        upload.isEnabled = false
        lifecycleScope.launch {
            // LRCLIB adds an upload to the entry with the same details (name, artist, album, length ±2 s),
            // or makes a new entry: say which before anything goes up.
            var checked = true
            val existing = withContext(Dispatchers.IO) {
                try {
                    Lrclib.lookUp(meta.track, meta.artist, meta.album, meta.durationSec)
                } catch (e: IOException) {
                    checked = false // can't tell: the plain question below
                    null
                } catch (e: JSONException) {
                    checked = false
                    null
                }
            }
            upload.isEnabled = !LyricsWork.busy
            val go = DialogInterface.OnClickListener { _, _ ->
                // What goes up is what the phone shows.
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { store.saveMadeHere(song, text) }
                    dirty = false
                    LyricsWork.upload(song.key, meta, lyrics)
                }
            }
            val dialog = AlertDialog.Builder(this@LyricsStudioActivity)
            if (existing != null && existing.id > 0) {
                dialog.setTitle(R.string.studio_upload_existing_title)
                    .setMessage(
                        getString(
                            R.string.studio_upload_existing_text,
                            meta.track,
                            meta.artist,
                            meta.album,
                            length,
                            Lrclib.pageUrl(existing.id).removePrefix("https://"),
                            kindWord,
                        ),
                    )
                    .setPositiveButton(R.string.studio_upload_add, go)
                    .setNeutralButton(R.string.studio_upload_new) { _, _ ->
                        setStatus(getString(R.string.studio_upload_new_how), view = uploadStatus)
                        upAlbum.requestFocus()
                        upAlbum.setSelection(upAlbum.text.length)
                    }
            } else {
                val whatHappens = if (checked) "\n\n" + getString(R.string.studio_upload_new_entry) else ""
                dialog.setTitle(R.string.studio_upload_confirm_title)
                    .setMessage(
                        getString(R.string.studio_upload_confirm_text, kindWord, meta.track, meta.artist, meta.album, length, whatHappens),
                    )
                    .setPositiveButton(R.string.studio_upload_ok, go)
            }
            dialog.setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun show(state: LyricsWork.State?) {
        val mine = state != null && state.songKey == song.key
        val working = LyricsWork.isWorking(state)
        progress.isVisible = mine && working && state !is LyricsWork.State.Uploading
        uploadProgress.isVisible = mine && working && state is LyricsWork.State.Uploading
        for (b in listOf(generate, save, upload)) b.isEnabled = !working
        if (!mine) return
        when (state) {
            is LyricsWork.State.Generating -> setStatus(
                getString(if (state.stage == GeminiLyrics.Stage.SENDING) R.string.studio_sending else R.string.studio_listening),
            )
            is LyricsWork.State.Generated -> {
                if (state.lrc == null) {
                    setStatus(getString(R.string.studio_instrumental))
                } else {
                    if (rawMode) setRawMode(false)
                    setText(state.lrc, dirty = false) // already saved on the phone
                    val n = lines.count { it.text.isNotBlank() }
                    setStatus(getString(R.string.studio_generated, resources.getQuantityString(R.plurals.studio_lines, n, n)))
                }
                LyricsWork.clear(song.key)
            }
            is LyricsWork.State.Uploading -> setStatus(
                getString(if (state.stage == LrclibPublisher.Stage.CHECK) R.string.studio_checking else R.string.studio_uploading),
                view = uploadStatus,
            )
            is LyricsWork.State.Uploaded -> {
                setStatus(getString(R.string.studio_uploaded), view = uploadStatus)
                LyricsWork.clear(song.key)
                refreshLink()
            }
            is LyricsWork.State.Failed -> {
                if (state.badKey) {
                    showKeyBox(true)
                    setStatus(getString(R.string.studio_key_bad), bad = true)
                } else {
                    setStatus(getString(R.string.studio_failed, state.message), bad = true, view = if (state.upload) uploadStatus else status)
                }
                LyricsWork.clear(song.key)
            }
        }
    }

    /** A message by the button it's about: generating at the top, uploading at the bottom. */
    private fun setStatus(text: String, bad: Boolean = false, view: TextView = status) {
        view.text = text
        view.setTextColor(getColor(if (bad) R.color.sx_bad else R.color.sx_text))
    }

    /** "synced: 27 lines", "plain text: 30 lines, no times" … under the lines. */
    private fun updateKind() {
        val text = currentText()
        val upload = LrcWriter.forUpload(text)
        val count = { n: Int -> resources.getQuantityString(R.plurals.studio_lines, n, n) }
        kind.text = when {
            text.isBlank() -> getString(R.string.studio_kind_empty)
            upload.synced != null -> {
                val untimed = LrcWriter.editLines(text).count { it.timeMs == null }
                getString(R.string.studio_kind_synced, count(upload.lines)) +
                    if (untimed > 0) " · " + getString(R.string.studio_kind_untimed, count(untimed)) else ""
            }
            else -> getString(R.string.studio_kind_plain, count(upload.lines))
        }
        val canShift = !rawMode && lines.any { it.timeMs != null }
        allEarlier.isEnabled = canShift
        allLater.isEnabled = canShift
        allEarlier.alpha = if (canShift) 1f else 0.4f
        allLater.alpha = if (canShift) 1f else 0.4f
    }

    private fun watcher(onChange: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
    }

    companion object {
        private const val TAG = "SoranixLyrics"
        private const val PREFS = "lyrics_ai"
        private const val KEY_GEMINI = "gemini_api_key"
        private const val KEY_PAGE = "https://aistudio.google.com/apikey"
        private const val EXTRA_MEDIA_ID = "media_id"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_ARTIST = "artist"
        private const val EXTRA_ALBUM = "album"
        private const val EXTRA_DURATION = "duration_ms"
        private const val STATE_TEXT = "text"
        private const val STATE_RAW = "raw"
        private const val STATE_DIRTY = "dirty"
        private const val TICK_MS = 150L

        /** −0.5 / +0.5. */
        const val SHIFT_MS = 500L
        const val SEEK_MS = 10_000L

        fun intent(context: Context, mediaId: Long, title: String, artist: String?, album: String?, durationMs: Long): Intent =
            Intent(context, LyricsStudioActivity::class.java)
                .putExtra(EXTRA_MEDIA_ID, mediaId)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_ARTIST, artist)
                .putExtra(EXTRA_ALBUM, album)
                .putExtra(EXTRA_DURATION, durationMs)

        /** "3:35", "1:02:03" or "215" (seconds) → seconds; 0 when it isn't a length. */
        fun parseLength(text: String): Int = ((LrcWriter.parseTime(text.trim()) ?: 0L) / 1000).toInt()
    }
}
