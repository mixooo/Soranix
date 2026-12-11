package io.github.mixooo.soranix.playback

import android.content.Context
import androidx.core.content.edit
import androidx.media3.common.Player

/** Remembers the last song and where it stopped, so Play after a restart picks it up there. */
class ResumeStore(context: Context) {

    data class State(val mediaId: String, val positionMs: Long)

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(): State? {
        val id = prefs.getString(KEY_ID, null) ?: return null
        return State(id, prefs.getLong(KEY_POSITION, 0L).coerceAtLeast(0L))
    }

    fun save(player: Player) {
        val item = player.currentMediaItem ?: return
        prefs.edit {
            putString(KEY_ID, item.mediaId)
            putLong(KEY_POSITION, player.currentPosition.coerceAtLeast(0L))
        }
    }

    companion object {
        private const val PREFS = "playback"
        private const val KEY_ID = "resume_media_id"
        private const val KEY_POSITION = "resume_position_ms"

        /**
         * Where to start in [ids]: the saved song at its saved position, or the first song from the
         * start when it's gone (deleted, or the library changed).
         */
        fun resolve(ids: List<String>, state: State?): Pair<Int, Long> {
            if (state == null) return 0 to 0L
            val index = ids.indexOf(state.mediaId)
            return if (index >= 0) index to state.positionMs else 0 to 0L
        }
    }
}
