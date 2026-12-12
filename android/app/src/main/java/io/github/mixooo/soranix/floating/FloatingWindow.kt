package io.github.mixooo.soranix.floating

import android.animation.ValueAnimator
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.core.animation.doOnEnd
import androidx.core.content.edit
import androidx.media3.common.Player
import io.github.mixooo.soranix.R
import io.github.mixooo.soranix.lyrics.LyricsStudioActivity
import io.github.mixooo.soranix.playback.RescanResult
import kotlin.math.min

/**
 * The floating player's window: either the full panel or a bubble, dragged around the screen.
 *
 * - Drag the panel by its title bar; let go near a screen edge and it snaps flush to it.
 * - Minimize turns it into a bubble that sticks to the left or right edge (fling to pick the side).
 * - Tap the bubble to open the panel again, right where the bubble was.
 * - While dragging either one, a ✕ appears at the bottom: drop on it to close the floating player.
 * - The position is saved relative to the screen, so it survives rotation and restarts.
 */
class FloatingWindow(
    private val context: Context,
    private val host: Host,
) {

    interface Host {
        fun onCloseRequested()
        /** Look for music again; [onDone] gets what was found, or null when it failed. */
        fun onRescanRequested(onDone: (RescanResult?) -> Unit)
    }

    private val wm: WindowManager = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val res = context.resources
    private val density = res.displayMetrics.density

    private val bubbleSize = res.getDimensionPixelSize(R.dimen.bubble_size)
    private val panelMaxWidth = res.getDimensionPixelSize(R.dimen.panel_max_width)
    private val edgeMargin = res.getDimensionPixelSize(R.dimen.edge_margin)
    private val magnet = res.getDimensionPixelSize(R.dimen.edge_magnet)
    private val flingVelocity = res.getDimension(R.dimen.fling_velocity)
    private val dismissRadius = res.getDimension(R.dimen.dismiss_hit_radius)

    /** The window's content. It hears about rotation and display changes first-hand. */
    private val root = object : FrameLayout(context) {
        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            onDisplayChanged()
        }
    }
    private val panel: View = LayoutInflater.from(context).inflate(R.layout.overlay_panel, root, false)
    private val bubble = BubbleView(context).apply {
        contentDescription = context.getString(R.string.cd_bubble)
        isClickable = true
        setOnClickListener { setExpanded(true) }
    }
    private val dismiss = DismissTarget(context, wm)
    private val controls = PanelController(
        panel,
        bubble,
        prefs,
        onRescan = host::onRescanRequested,
        onMakeLyrics = { id, title, artist, album, durationMs ->
            // Out of the way while the lyrics screen is open: the bubble brings the player back.
            setExpanded(false)
            val intent = LyricsStudioActivity.intent(context, id, title, artist, album, durationMs)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "Couldn't open the lyrics screen", e)
            }
        },
    )
    private val params = overlayLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { title = "Soranix floating player" }

    private var expanded = prefs.getBoolean(KEY_EXPANDED, true)
    private var area = Box(0, 0, 0, 0)
    private var dragStartX = 0
    private var dragStartY = 0
    private var overDismiss = false
    private var snap: ValueAnimator? = null

    private val drag = object : DragTouchListener.Callbacks {
        override fun onPress() {
            snap?.cancel()
        }

        override fun onDragStart() {
            dragStartX = params.x
            dragStartY = params.y
            overDismiss = false
            dismiss.show(area)
        }

        override fun onDragMove(dx: Int, dy: Int, rawX: Float, rawY: Float) {
            moveTo(OverlayGeometry.clamp(dragStartX + dx, dragStartY + dy, params.width, currentHeight(), area))
            update()
            val over = OverlayGeometry.isOver(rawX, rawY, dismiss.centerX, dismiss.centerY, dismissRadius)
            if (over != overDismiss) {
                overDismiss = over
                dismiss.setHovered(over)
                if (over) root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
        }

        override fun onDragEnd(velocityX: Float, velocityY: Float) {
            dismiss.hide()
            if (overDismiss) {
                overDismiss = false
                host.onCloseRequested()
                return
            }
            if (expanded) {
                moveTo(OverlayGeometry.magnet(params.x, params.y, params.width, currentHeight(), area, magnet))
                update()
                savePosition()
            } else {
                snapBubble(velocityX)
            }
        }
    }

    init {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        panel.findViewById<View>(R.id.title_bar).setOnTouchListener(DragTouchListener(slop, drag))
        bubble.setOnTouchListener(DragTouchListener(slop, drag))
        panel.findViewById<View>(R.id.btn_minimize).setOnClickListener { setExpanded(false) }
        panel.findViewById<View>(R.id.btn_close).setOnClickListener { host.onCloseRequested() }
        // The panel changes size when the playlist opens or closes: keep it on screen.
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) root.post { keepOnScreen() }
        }
    }

    /** Adds the window, as the full player (not the bubble). False when Android refuses (no overlay permission). */
    fun show(): Boolean {
        if (root.isAttachedToWindow) return true
        // Opening the player from the app means wanting to see it, whatever it was when last closed.
        expanded = true
        prefs.edit { putBoolean(KEY_EXPANDED, true) }
        area = usableArea()
        restore()
        // The close target goes in first, so it stays underneath. The player still works without it.
        dismiss.attach()
        return try {
            wm.addView(root, params)
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "Can't draw over other apps", e)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "Can't draw over other apps", e)
            false
        }
    }

    fun attach(player: Player) = controls.attach(player)

    fun detachPlayer() = controls.detach()

    /** Opens the panel (when the app asks to show the floating player while it's a bubble). */
    fun expand() = setExpanded(true)

    fun destroy() {
        snap?.cancel()
        controls.release()
        dismiss.destroy()
        if (root.isAttachedToWindow) {
            try {
                wm.removeViewImmediate(root)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Floating player already removed", e)
            }
        }
    }

    /** Rotation, fold, resolution or density change: put the window back in the same relative spot. */
    fun onDisplayChanged() {
        root.post {
            snap?.cancel()
            area = usableArea()
            restore()
            update()
        }
    }

    private fun setExpanded(expand: Boolean) {
        if (expand == expanded) return
        snap?.cancel()
        val oldX = params.x
        val oldY = params.y
        val oldW = params.width
        expanded = expand
        if (expand) {
            val w = panelWidth()
            installPanel(w)
            // Grow away from the edge the bubble was on.
            val onRight = oldX + oldW / 2f > area.left + area.width / 2f
            val x = if (onRight) oldX + oldW - w else oldX
            moveTo(OverlayGeometry.clamp(x, oldY, w, panelHeight(w), area))
        } else {
            installBubble()
            val side = OverlayGeometry.snapSide(oldX, oldW, area, 0f, flingVelocity)
            moveTo(OverlayGeometry.clamp(OverlayGeometry.edgeX(side, bubbleSize, area), oldY, bubbleSize, bubbleSize, area))
        }
        prefs.edit { putBoolean(KEY_EXPANDED, expand) }
        savePosition()
        update()
    }

    private fun restore() {
        if (expanded) {
            val w = panelWidth()
            installPanel(w)
            val rel = readRelative(KEY_PANEL, RelativePosition(0.5f, 0.3f))
            moveTo(OverlayGeometry.fromRelative(rel, w, panelHeight(w), area))
        } else {
            installBubble()
            val rel = readRelative(KEY_BUBBLE, RelativePosition(1f, 0.35f))
            val y = OverlayGeometry.fromRelative(rel, bubbleSize, bubbleSize, area).y
            val side = if (rel.fx < 0.5f) Side.LEFT else Side.RIGHT
            moveTo(Position(OverlayGeometry.edgeX(side, bubbleSize, area), y))
        }
    }

    private fun installPanel(width: Int) {
        if (panel.parent !== root || panel.layoutParams?.width != width) {
            root.removeAllViews()
            root.addView(panel, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        params.width = width
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    private fun installBubble() {
        if (bubble.parent !== root) {
            root.removeAllViews()
            root.addView(bubble, FrameLayout.LayoutParams(bubbleSize, bubbleSize))
        }
        params.width = bubbleSize
        params.height = bubbleSize
    }

    private fun snapBubble(velocityX: Float) {
        val side = OverlayGeometry.snapSide(params.x, bubbleSize, area, velocityX, flingVelocity)
        val target = OverlayGeometry.edgeX(side, bubbleSize, area)
        if (target == params.x) {
            savePosition()
            return
        }
        snap = ValueAnimator.ofInt(params.x, target).apply {
            duration = SNAP_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                params.x = it.animatedValue as Int
                update()
            }
            doOnEnd { savePosition() }
            start()
        }
    }

    private fun keepOnScreen() {
        if (!root.isAttachedToWindow) return
        val p = OverlayGeometry.clamp(params.x, params.y, params.width, currentHeight(), area)
        if (p.x != params.x || p.y != params.y) {
            moveTo(p)
            update()
            savePosition()
        }
    }

    private fun moveTo(p: Position) {
        params.x = p.x
        params.y = p.y
    }

    private fun update() {
        if (!root.isAttachedToWindow) return
        try {
            wm.updateViewLayout(root, params)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Floating player not attached", e)
        }
    }

    private fun currentHeight(): Int = when {
        !expanded -> bubbleSize
        root.height > 0 && panel.parent === root -> root.height
        else -> panelHeight(params.width)
    }

    private fun panelWidth(): Int = min(panelMaxWidth, area.width).coerceAtLeast(1)

    private fun panelHeight(width: Int): Int {
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return panel.measuredHeight
    }

    private fun savePosition() {
        val rel = OverlayGeometry.toRelative(params.x, params.y, params.width, currentHeight(), area)
        val key = if (expanded) KEY_PANEL else KEY_BUBBLE
        prefs.edit {
            putFloat("${key}_x", rel.fx)
            putFloat("${key}_y", rel.fy)
        }
    }

    private fun readRelative(key: String, default: RelativePosition) = RelativePosition(
        prefs.getFloat("${key}_x", default.fx),
        prefs.getFloat("${key}_y", default.fy),
    )

    /** The part of the screen the player may use: the whole display minus system bars, cutouts and a small margin. */
    private fun usableArea(): Box {
        val full: Box
        val insetLeft: Int
        val insetTop: Int
        val insetRight: Int
        val insetBottom: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val b = metrics.bounds
            full = Box(b.left, b.top, b.right, b.bottom)
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            insetLeft = insets.left
            insetTop = insets.top
            insetRight = insets.right
            insetBottom = insets.bottom
        } else {
            // Before Android 11 a service can't read the bar sizes; use the standard ones.
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            full = Box(0, 0, dm.widthPixels, dm.heightPixels)
            insetLeft = 0
            insetRight = 0
            insetTop = (LEGACY_STATUS_BAR_DP * density).toInt()
            insetBottom = (LEGACY_NAV_BAR_DP * density).toInt()
        }
        return Box(
            full.left + insetLeft + edgeMargin,
            full.top + insetTop + edgeMargin,
            full.right - insetRight - edgeMargin,
            full.bottom - insetBottom - edgeMargin,
        )
    }

    private companion object {
        const val TAG = "SoranixFloating"
        const val PREFS = "floating"
        const val KEY_EXPANDED = "expanded"
        const val KEY_PANEL = "panel"
        const val KEY_BUBBLE = "bubble"
        const val SNAP_MS = 220L
        const val LEGACY_STATUS_BAR_DP = 24
        const val LEGACY_NAV_BAR_DP = 48
    }
}
