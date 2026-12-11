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

/** The music on the phone, read from MediaStore. Nothing is copied: songs play from where they are. */
class LocalLibrary(private val context: Context) {

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, audioPermission()) == PackageManager.PERMISSION_GRANTED

    /** The collection to query and to watch for changes. */
    val collection: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

    /**
     * Every song outside apps' own folders, sorted by artist, album and track number. Empty without
     * permission. Call off the main thread.
     */
    fun load(): List<MediaItem> {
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
        )
        // Apps' own folders (Android/media/com.whatsapp/…, Slack, …) hold voice notes and sounds, not music.
        val notInAppFolders = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "(${MediaStore.MediaColumns.RELATIVE_PATH} IS NULL OR ${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE 'Android/%')"
        } else {
            @Suppress("DEPRECATION")
            "${MediaStore.MediaColumns.DATA} NOT LIKE '%/Android/%'"
        }
        val selection = "${MediaStore.Audio.AudioColumns.IS_MUSIC} != 0 AND $notInAppFolders"
        val order = "${MediaStore.Audio.AudioColumns.ARTIST} COLLATE NOCASE, " +
            "${MediaStore.Audio.AudioColumns.ALBUM} COLLATE NOCASE, " +
            "${MediaStore.Audio.AudioColumns.TRACK}, " +
            "${MediaStore.Audio.AudioColumns.TITLE} COLLATE NOCASE"

        val items = ArrayList<MediaItem>()
        try {
            context.contentResolver.query(collection, projection, selection, null, order)?.use { c ->
                val id = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val title = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.TITLE)
                val artist = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ARTIST)
                val album = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ALBUM)
                val albumId = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.ALBUM_ID)
                val duration = c.getColumnIndexOrThrow(MediaStore.Audio.AudioColumns.DURATION)
                val name = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val track = Track.fromColumns(
                        id = c.getLong(id),
                        title = c.getString(title),
                        artist = c.getString(artist),
                        album = c.getString(album),
                        albumId = c.getLong(albumId),
                        durationMs = c.getLong(duration),
                        displayName = c.getString(name),
                    )
                    items += track.toMediaItem(ContentUris.withAppendedId(collection, track.id))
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

    private fun Track.toMediaItem(uri: Uri): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setDurationMs(durationMs.takeIf { it > 0 })
            .setArtworkUri(if (albumId > 0) ContentUris.withAppendedId(ALBUM_ART, albumId) else null)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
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

        /** READ_MEDIA_AUDIO from Android 13, the storage permission before. */
        fun audioPermission(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }
}
