package io.github.mixooo.soranix

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.mixooo.soranix.floating.FloatingPlayerService
import io.github.mixooo.soranix.playback.LocalLibrary
import kotlinx.coroutines.launch

/**
 * The setup screen: asks for what the floating player needs, then starts it. Everything else
 * happens in the floating window.
 */
class MainActivity : ComponentActivity() {

    private class Row(root: View) {
        val title: TextView = root.findViewById(R.id.perm_title)
        val text: TextView = root.findViewById(R.id.perm_text)
        val action: Button = root.findViewById(R.id.perm_action)
        val view: View = root
    }

    private lateinit var music: Row
    private lateinit var videos: Row
    private lateinit var overlay: Row
    private lateinit var notifications: Row
    private lateinit var start: Button
    private lateinit var stop: Button

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private val askMusic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        rememberRefusal(KEY_MUSIC_REFUSED, granted, LocalLibrary.audioPermission())
        refresh()
    }

    private val askVideos = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        // All videos, or (Android 14+) only the ones picked: either way some can play.
        val granted = results.values.any { it }
        rememberRefusal(KEY_VIDEOS_REFUSED, granted, LocalLibrary.videoPermission())
        // A player that's already running reads the library again, now with the videos.
        if (granted) LocalLibrary.reloadRequests.tryEmit(Unit)
        refresh()
    }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            rememberRefusal(KEY_NOTIFICATIONS_REFUSED, granted, Manifest.permission.POST_NOTIFICATIONS)
        }
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The screen is always dark, so the system bar icons are always light.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        music = Row(findViewById(R.id.row_music))
        videos = Row(findViewById(R.id.row_videos))
        overlay = Row(findViewById(R.id.row_overlay))
        notifications = Row(findViewById(R.id.row_notifications))
        start = findViewById(R.id.btn_start)
        stop = findViewById(R.id.btn_stop)

        music.title.setText(R.string.perm_music_title)
        music.text.setText(R.string.perm_music_text)
        videos.title.setText(R.string.perm_videos_title)
        videos.text.setText(R.string.perm_videos_text)
        overlay.title.setText(R.string.perm_overlay_title)
        overlay.text.setText(R.string.perm_overlay_text)
        notifications.title.setText(R.string.perm_notifications_title)
        notifications.text.setText(R.string.perm_notifications_text)

        music.action.setOnClickListener {
            if (prefs.getBoolean(KEY_MUSIC_REFUSED, false)) openAppSettings() else askMusic.launch(LocalLibrary.audioPermission())
        }
        videos.action.setOnClickListener {
            if (prefs.getBoolean(KEY_VIDEOS_REFUSED, false)) openAppSettings() else askVideos.launch(LocalLibrary.videoPermissions())
        }
        overlay.action.setOnClickListener { openOverlaySettings() }
        notifications.action.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !prefs.getBoolean(KEY_NOTIFICATIONS_REFUSED, false)) {
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openAppSettings()
            }
        }
        start.setOnClickListener {
            FloatingPlayerService.show(this)
            // Step aside so the player floats over whatever was open before.
            moveTaskToBack(true)
        }
        stop.setOnClickListener { FloatingPlayerService.close(this) }

        // Opened from its icon with everything allowed: straight to the floating player, no setup screen.
        // (From the player's notification, or with something still to allow, this screen shows as before.)
        if (savedInstanceState == null && launchedFromIcon() && requiredAllowed()) {
            FloatingPlayerService.show(this)
            finish()
            return
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                FloatingPlayerService.isRunning.collect { refresh() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the system settings: the permissions may have changed.
        refresh()
    }

    private fun launchedFromIcon(): Boolean =
        intent?.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    /** Music, drawing over other apps and (Android 13+) notifications; music videos are optional. */
    private fun requiredAllowed(): Boolean = musicOk() && Settings.canDrawOverlays(this) && notificationsOk()

    private fun musicOk() = granted(LocalLibrary.audioPermission())

    private fun notificationsOk() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        granted(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        true
    }

    private fun refresh() {
        val musicOk = musicOk()
        val overlayOk = Settings.canDrawOverlays(this)
        val notificationsOk = notificationsOk()

        showRow(music, musicOk, prefs.getBoolean(KEY_MUSIC_REFUSED, false))
        showRow(videos, LocalLibrary(this).hasVideoPermission(), prefs.getBoolean(KEY_VIDEOS_REFUSED, false))
        // Before Android 13 the music permission covers videos as well.
        videos.view.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) View.VISIBLE else View.GONE
        showRow(overlay, overlayOk, settingsOnly = false)
        showRow(notifications, notificationsOk, prefs.getBoolean(KEY_NOTIFICATIONS_REFUSED, false))
        // Before Android 13 notifications need no permission.
        notifications.view.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) View.VISIBLE else View.GONE

        val running = FloatingPlayerService.isRunning.value
        start.isEnabled = overlayOk
        start.visibility = if (running) View.GONE else View.VISIBLE
        stop.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun showRow(row: Row, ok: Boolean, settingsOnly: Boolean) {
        row.action.isEnabled = !ok
        row.action.setText(
            when {
                ok -> R.string.perm_granted
                settingsOnly -> R.string.perm_open_settings
                else -> R.string.perm_allow
            },
        )
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * After a second "Don't allow", Android stops showing the prompt; from then on the button opens
     * the app's settings instead of doing nothing.
     */
    private fun rememberRefusal(key: String, granted: Boolean, permission: String) {
        val refused = !granted && !shouldShowRequestPermissionRationale(permission)
        prefs.edit { putBoolean(key, refused) }
    }

    private fun openOverlaySettings() {
        val exact = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri())
        if (!tryStart(exact) && !tryStart(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))) {
            Toast.makeText(this, R.string.overlay_settings_missing, Toast.LENGTH_LONG).show()
        }
    }

    private fun openAppSettings() {
        tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
    }

    private fun tryStart(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }

    private companion object {
        const val PREFS = "setup"
        const val KEY_MUSIC_REFUSED = "music_refused"
        const val KEY_NOTIFICATIONS_REFUSED = "notifications_refused"
        const val KEY_VIDEOS_REFUSED = "videos_refused"
    }
}
