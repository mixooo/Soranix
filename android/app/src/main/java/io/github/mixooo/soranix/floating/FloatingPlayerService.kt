package io.github.mixooo.soranix.floating

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.mixooo.soranix.MainActivity
import io.github.mixooo.soranix.R
import io.github.mixooo.soranix.playback.PlaybackService
import io.github.mixooo.soranix.playback.RescanResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException

/**
 * Keeps the floating player on screen while other apps are open. It's a foreground service with its
 * own quiet notification (with a Close button), and a MediaController client of [PlaybackService].
 */
class FloatingPlayerService : Service(), FloatingWindow.Host {

    private var window: FloatingWindow? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var reconnects = 0
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        running.value = true
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.floating_channel_name))
                .setDescription(getString(R.string.floating_channel_description))
                .setShowBadge(false)
                .build(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Go foreground first: a service started with startForegroundService() must, even if it then stops.
        if (!enterForeground() || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val existing = window
        if (existing != null) {
            existing.expand()
            controller?.let { if (it.mediaItemCount == 0) rescan(it) }
        } else if (!openWindow()) {
            stopSelf()
            return START_NOT_STICKY
        } else {
            connect()
        }
        // Not sticky: after the system kills the app, the player shouldn't pop up again on its own.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running.value = false
        handler.removeCallbacksAndMessages(null)
        window?.destroy()
        window = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
        super.onDestroy()
    }

    override fun onCloseRequested() = stopSelf()

    override fun onRescanRequested(onDone: (RescanResult?) -> Unit) {
        val c = controller
        if (c == null) onDone(null) else rescan(c, onDone)
    }

    private fun enterForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            },
        )
        true
    } catch (e: RuntimeException) {
        // ForegroundServiceStartNotAllowedException (started from the background) or a type mismatch.
        Log.w(TAG, "Can't start the floating player in the foreground", e)
        false
    }

    private fun openWindow(): Boolean {
        // From Android 11, overlay views should live in a window context, which reports the right
        // display metrics and configuration (rotation, folds) for the window.
        val base: Context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                ?: return false
            createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            this
        }
        val created = FloatingWindow(ContextThemeWrapper(base, R.style.Theme_Soranix_Overlay), this)
        if (!created.show()) {
            created.destroy()
            return false
        }
        window = created
        return true
    }

    private fun connect() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) = onControllerLost()
            })
            .buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) return@addListener // closed or reconnected meanwhile
            val connected = try {
                future.get()
            } catch (e: ExecutionException) {
                Log.w(TAG, "Can't connect to the player", e)
                onControllerLost()
                return@addListener
            } catch (e: CancellationException) {
                return@addListener
            }
            reconnects = 0
            controller = connected
            window?.attach(connected)
            if (connected.mediaItemCount == 0) rescan(connected)
        }, ContextCompat.getMainExecutor(this))
    }

    /** The player service went away (crash, or killed for memory): reconnect a few times, then give up. */
    private fun onControllerLost() {
        window?.detachPlayer()
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        if (window == null) return
        if (reconnects++ < MAX_RECONNECTS) {
            handler.postDelayed({ if (window != null && controllerFuture == null) connect() }, RECONNECT_DELAY_MS)
        } else {
            Log.w(TAG, "Player service keeps disconnecting; closing the floating player")
            stopSelf()
        }
    }

    private fun rescan(controller: MediaController, onDone: (RescanResult?) -> Unit = {}) {
        val future = controller.sendCustomCommand(SessionCommand(PlaybackService.CMD_RESCAN, Bundle.EMPTY), Bundle.EMPTY)
        future.addListener({
            val result = try {
                future.get().takeIf { it.resultCode == SessionResult.RESULT_SUCCESS }?.extras?.let(RescanResult::fromBundle)
            } catch (e: ExecutionException) {
                Log.w(TAG, "Rescan failed", e)
                null
            } catch (e: CancellationException) {
                null
            }
            onDone(result)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_soranix)
        .setContentTitle(getString(R.string.floating_notification_title))
        .setContentText(getString(R.string.floating_notification_text))
        .setOngoing(true)
        .setSilent(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .addAction(
            0,
            getString(R.string.floating_notification_close),
            PendingIntent.getService(
                this,
                1,
                Intent(this, FloatingPlayerService::class.java).setAction(ACTION_CLOSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    companion object {
        private const val TAG = "SoranixFloating"
        private const val CHANNEL_ID = "floating_player"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_SHOW = "io.github.mixooo.soranix.action.SHOW_FLOATING"
        private const val ACTION_CLOSE = "io.github.mixooo.soranix.action.CLOSE_FLOATING"
        private const val MAX_RECONNECTS = 3
        private const val RECONNECT_DELAY_MS = 1000L

        private val running = MutableStateFlow(false)

        /** Whether the floating player is on screen. */
        val isRunning: StateFlow<Boolean> = running.asStateFlow()

        /** Shows the floating player (or opens the panel if it's already a bubble). Needs the overlay permission. */
        fun show(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FloatingPlayerService::class.java).setAction(ACTION_SHOW),
            )
        }

        // Lint mistakes the Intent for a listener instance ("stopService will not remove anything").
        @SuppressLint("ImplicitSamInstance")
        fun close(context: Context) {
            context.stopService(Intent(context, FloatingPlayerService::class.java))
        }
    }
}
