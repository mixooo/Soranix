package io.github.mixooo.soranix.playback

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.flow.MutableSharedFlow

/** The music on the phone, read from MediaStore. Nothing is copied: songs play from where they are. */
class LocalLibrary(private val context: Context) {

    fun hasPermission(): Boolean = granted(audioPermission())

    /** Videos are a permission of their own from Android 13 (all of them, or the ones the user picked). */
    fun hasVideoPermission(): Boolean = granted(videoPermission()) ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** The collection to query and to watch for changes. */
    val collection: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

    /** Where music videos are. */
    val videoCollection: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

    /** The content URI of a library item (a song or a music video), or null when it's gone. Off the main thread. */
    fun uriOf(id: Long): Uri? = listOf(collection, videoCollection)
        .map { ContentUris.withAppendedId(it, id) }
        .firstOrNull { uri ->
            try {
                context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                    ?.use { it.moveToFirst() } == true
            } catch (e: RuntimeException) {
                false
            }
        }

    /**
     * Every song outside apps' own folders, and the music videos (when allowed), sorted by artist, album
     * and track number. Empty without permission. Call off the main thread.
     */
    fun load(): List<MediaItem> {
        val tracks = loadSongs() + loadVideos()
        return tracks.sortedWith(compareBy(Track.ORDER) { it.first }).map { (track, uri) -> track.toMediaItem(uri) }
    }

    private fun loadSongs(): List<Pair<Track, Uri>> {
        if (!hasPermission()) return emptyList()
        val collection = collection
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.AudioColumns.TITLE,
            MediaStore.Audio.AudioColumns.ARTIST,
            MediaStore.Audio.AudioColumns.ALBUM,
            MediaStore.Audio.AudioColumns.ALBUM_ID,
            MediaStore.Audio.AudioColumns.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.AudioColumns.TRACK,
        )
        // Apps' own folders (Android/media/com.whatsapp/…, Slack, …) hold voice notes and sounds, not music.
        val selection = "${MediaStore.Audio.AudioColumns.IS_MUSIC} != 0 AND ${notInAppFolders()}"
        val order = "${MediaStore.Audio.AudioColumns.ARTIST} COLLATE NOCASE, " +
            "${MediaStore.Audio.AudioColumns.ALBUM} COLLATE NOCASE, " +
            "${MediaStore.Audio.AudioColumns.TRACK}, " +
            "${MediaStore.Audio.AudioColumns.TITLE} COLLATE NOCASE"

        val items = ArrayList<Pair<Track, Uri>>()
        try {
            context.contentResolver.query(collection, projection, selection, null, order)?.use { c ->
                val id = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val title = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.TITLE)
                val artist = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ARTIST)
                val album = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ALBUM)
                val albumId = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ALBUM_ID)
                val duration = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.DURATION)
                val name = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val trackNo = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.TRACK)
                while (c.moveToNext()) {
                    val track = Track.fromColumns(
                        id = c.getLong(id),
                        title = c.getString(title),
                        artist = c.getString(artist),
                        album = c.getString(album),
                        albumId = c.getLong(albumId),
                        durationMs = c.getLong(duration),
                        displayName = c.getString(name),
                        track = c.getInt(trackNo),
                    )
                    items += track to ContentUris.withAppendedId(collection, track.id)
                }
            }
        } catch (e: SecurityException) {
            // Permission taken away between the check and the query.
            Log.w(TAG, "No access to the music library", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Unexpected MediaStore columns", e)
        }
        return items
    }

    /**
     * Videos that are songs: tagged with an artist (a song saved as a video, like YouTube music downloads),
     * or kept in a Music folder. Camera clips and other videos have no artist and stay out.
     */
    private fun loadVideos(): List<Pair<Track, Uri>> {
        if (!hasVideoPermission()) return emptyList()
        val collection = videoCollection
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.VideoColumns.TITLE,
            MediaStore.Video.VideoColumns.ARTIST,
            MediaStore.Video.VideoColumns.ALBUM,
            MediaStore.Video.VideoColumns.DURATION,
            MediaStore.Video.Media.DISPLAY_NAME,
        )
        val artist = MediaStore.Video.VideoColumns.ARTIST
        val tagged = "($artist IS NOT NULL AND $artist != '' AND $artist != '$UNKNOWN')"
        val inMusic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE 'Music/%'"
        } else {
            @Suppress("DEPRECATION")
            "${MediaStore.MediaColumns.DATA} LIKE '%/Music/%'"
        }
        val selection = "($tagged OR $inMusic) AND ${notInAppFolders()}"
        val items = ArrayList<Pair<Track, Uri>>()
        try {
            context.contentResolver.query(collection, projection, selection, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val track = Track.fromColumns(
                        id = c.getLong(0),
                        title = c.getString(1),
                        artist = c.getString(2),
                        album = c.getString(3),
                        albumId = 0,
                        durationMs = c.getLong(4),
                        displayName = c.getString(5),
                        video = true,
                    )
                    items += track to ContentUris.withAppendedId(collection, track.id)
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "No access to videos", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Unexpected MediaStore columns", e)
        }
        return items
    }

    /** Apps' own folders (Android/media/com.whatsapp/…, Slack, …) hold voice notes and sounds, not music. */
    private fun notInAppFolders(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        "(${MediaStore.MediaColumns.RELATIVE_PATH} IS NULL OR ${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE 'Android/%')"
    } else {
        @Suppress("DEPRECATION")
        "${MediaStore.MediaColumns.DATA} NOT LIKE '%/Android/%'"
    }

    private fun Track.toMediaItem(uri: Uri): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setDurationMs(durationMs.takeIf { it > 0 })
            .setArtworkUri(if (albumId > 0) ContentUris.withAppendedId(ALBUM_ART, albumId) else null)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(if (video) MediaMetadata.MEDIA_TYPE_VIDEO else MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        return MediaItem.Builder()
            .setMediaId(id.toString())
            .setUri(uri)
            .setMediaMetadata(metadata)
            .build()
    }

    companion object {
        private const val TAG = "SoranixLibrary"
        private val ALBUM_ART: Uri = "content://media/external/audio/albumart".toUri()

        /** MediaStore's word for a missing tag (MediaStore.UNKNOWN_STRING). */
        private const val UNKNOWN = "<unknown>"

        /** READ_MEDIA_AUDIO from Android 13, the storage permission before. */
        fun audioPermission(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

        /** READ_MEDIA_VIDEO from Android 13; before, the storage permission covers videos too. */
        fun videoPermission(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

        /** What to ask for: on Android 14+ also "only the videos I pick", which Android offers next to "all". */
        fun videoPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        } else {
            arrayOf(videoPermission())
        }

        /** Asks a running player to read the library again (after a permission was granted). */
        val reloadRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    }
}
