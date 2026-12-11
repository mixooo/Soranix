package io.github.mixooo.soranix.playback

import android.app.PendingIntent
import android.database.ContentObserver
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import io.github.mixooo.soranix.MainActivity
import io.github.mixooo.soranix.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the player. The floating window, the notification, the lock screen and Bluetooth/headset
 * buttons all control it through its MediaSession.
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private lateinit var library: LocalLibrary
    private lateinit var resume: ResumeStore
    private val scope = MainScope()
    private val loadLock = Mutex()

    /** Reloads the library when Android's media index changes (songs added, deleted or edited). */
    private val libraryObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            // A scan or a copy changes many rows at once: wait for it to settle.
            pendingReload?.cancel()
            pendingReload = scope.launch {
                delay(LIBRARY_SETTLE_MS)
                reload()
            }
        }
    }
    private var pendingReload: Job? = null

    /** Songs that failed to play in a row; past [MAX_SKIPS] we stop instead of skipping through everything. */
    private var failedInARow = 0

    @OptIn(UnstableApi::class) // DefaultMediaNotificationProvider.setSmallIcon
    override fun onCreate() {
        super.onCreate()
        library = LocalLibrary(this)
        resume = ResumeStore(this)

        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        // Music videos play as sound: their picture is never decoded (no battery spent on it).
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()
        player.addListener(PlayerEvents(player))

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(openApp)
            .setCallback(SessionCallback())
            .build()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_stat_soranix)
            },
        )
        contentResolver.registerContentObserver(library.collection, true, libraryObserver)
        contentResolver.registerContentObserver(library.videoCollection, true, libraryObserver)
        scope.launch { LocalLibrary.reloadRequests.collect { reload() } }
        reload()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Swiping Soranix away from Recents keeps the music going only while it's playing. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(libraryObserver)
        session?.run {
            resume.save(player)
            player.release()
            release()
        }
        session = null
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Reads the library again and puts it in the player, without interrupting the song that's playing.
     * With [scanFirst], Android indexes the music folders first. The result is the number of songs and
     * how many of them are new.
     */
    private fun reload(scanFirst: Boolean = false): Deferred<RescanResult> = scope.async {
        if (scanFirst) MusicFolders.scan(this@PlaybackService)
        loadLock.withLock {
            val items = withContext(Dispatchers.IO) { library.load() }
            val player = session?.player ?: return@withLock RescanResult(items.size, 0)
            val before = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }.toHashSet()
            applyLibrary(player, items)
            RescanResult(items.size, items.count { it.mediaId !in before })
        }
    }

    private fun applyLibrary(player: Player, items: List<MediaItem>) {
        val oldIds = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
        val newIds = items.map { it.mediaId }
        if (oldIds == newIds) return

        // The playing song is still there: swap everything around it, so the music doesn't stop.
        val keep = player.currentMediaItem?.mediaId?.let { newIds.indexOf(it) } ?: -1
        if (keep >= 0) {
            val at = player.currentMediaItemIndex
            player.replaceMediaItems(at + 1, player.mediaItemCount, items.subList(keep + 1, items.size))
            player.replaceMediaItems(0, at, items.subList(0, keep))
            return
        }

        if (items.isEmpty()) {
            player.clearMediaItems()
            return
        }
        // First load: continue where the last session stopped.
        val saved = if (player.mediaItemCount == 0) resume.read() else null
        val (index, position) = ResumeStore.resolve(newIds, saved)
        player.setMediaItems(items, index, position)
        player.prepare()
    }

    private inner class PlayerEvents(private val player: Player) : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) failedInARow = 0 else resume.save(player)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            resume.save(player)
        }

        /** A deleted or broken file shouldn't stop the whole playlist: skip it, like the desktop app. */
        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Can't play ${player.currentMediaItem?.mediaId}: ${error.errorCodeName}", error)
            failedInARow++
            if (failedInARow <= MAX_SKIPS && player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
            }
        }
    }

    // Custom session commands (the rescan) are built with Media3 APIs that are still marked unstable.
    @OptIn(UnstableApi::class)
    private inner class SessionCallback : MediaSession.Callback {

        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): ConnectionResult {
            val result = ConnectionResult.AcceptedResultBuilder(session)
            // Only Soranix's own floating player may ask for a rescan.
            if (controller.packageName == packageName) {
                result.setAvailableSessionCommands(
                    ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(CMD_RESCAN, Bundle.EMPTY))
                        .build(),
                )
            }
            return result.build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == CMD_RESCAN) {
                val future = SettableFuture.create<SessionResult>()
                scope.launch {
                    try {
                        val result = reload(scanFirst = true).await()
                        future.set(SessionResult(SessionResult.RESULT_SUCCESS, result.toBundle()))
                    } catch (e: CancellationException) {
                        future.cancel(false)
                        throw e
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "Rescan failed", e)
                        future.set(SessionResult(SessionError.ERROR_UNKNOWN))
                    }
                }
                return future
            }
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }

        /** A headset or Bluetooth Play after the app was closed: start the last song where it stopped. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaItemsWithStartPosition>()
            scope.launch {
                try {
                    val items = loadLock.withLock { withContext(Dispatchers.IO) { library.load() } }
                    if (items.isEmpty()) {
                        future.set(MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET))
                    } else {
                        val (index, position) = ResumeStore.resolve(items.map { it.mediaId }, resume.read())
                        future.set(MediaItemsWithStartPosition(items, index, position))
                    }
                } catch (e: CancellationException) {
                    future.cancel(false)
                    throw e
                } catch (e: RuntimeException) {
                    future.setException(e)
                }
            }
            return future
        }
    }

    companion object {
        /** Custom session command: read the music library again. */
        const val CMD_RESCAN = "io.github.mixooo.soranix.RESCAN"
        private const val TAG = "SoranixPlayback"
        private const val MAX_SKIPS = 5
        private const val LIBRARY_SETTLE_MS = 1500L
    }
}
