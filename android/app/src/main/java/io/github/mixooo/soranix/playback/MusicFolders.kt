package io.github.mixooo.soranix.playback

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * The usual music folders on every storage (the phone and SD cards): Music, Download, Podcasts and
 * Audiobooks. A rescan asks Android to index them first, so songs that were just copied in (by USB,
 * a file manager or a download) show up without waiting for Android to notice them.
 */
object MusicFolders {

    private const val SCAN_TIMEOUT_MS = 20_000L

    private val names: List<String> = buildList {
        add(Environment.DIRECTORY_MUSIC)
        add(Environment.DIRECTORY_DOWNLOADS)
        add(Environment.DIRECTORY_PODCASTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Environment.DIRECTORY_AUDIOBOOKS)
    }

    fun folders(context: Context): List<File> = storageRoots(context)
        .flatMap { root -> names.map { File(root, it) } }
        .filter { it.isDirectory }

    /**
     * Has Android's media scanner look through [folders] and waits until it's done (at most 20 s).
     * Returns how many folders it scanned; songs it finds then appear in MediaStore.
     */
    suspend fun scan(context: Context): Int {
        val paths = folders(context).map { it.absolutePath }.toTypedArray()
        if (paths.isEmpty()) return 0
        return withTimeoutOrNull(SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val left = AtomicInteger(paths.size)
                MediaScannerConnection.scanFile(context.applicationContext, paths, null) { _, _ ->
                    if (left.decrementAndGet() == 0 && cont.isActive) cont.resume(paths.size)
                }
            }
        } ?: paths.size
    }

    private fun storageRoots(context: Context): List<File> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val volumes = context.getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty()
            return volumes
                .filter { it.state == Environment.MEDIA_MOUNTED || it.state == Environment.MEDIA_MOUNTED_READ_ONLY }
                .mapNotNull { it.directory }
        }
        @Suppress("DEPRECATION")
        return listOf(Environment.getExternalStorageDirectory())
    }
}
