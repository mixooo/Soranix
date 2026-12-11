package io.github.mixooo.soranix.playback

import android.os.Bundle

/** What a rescan found: how many songs there are now, and how many of them weren't there before. */
data class RescanResult(val songs: Int, val added: Int) {

    fun toBundle(): Bundle = Bundle().apply {
        putInt(KEY_SONGS, songs)
        putInt(KEY_ADDED, added)
    }

    companion object {
        private const val KEY_SONGS = "songs"
        private const val KEY_ADDED = "added"

        fun fromBundle(extras: Bundle): RescanResult? {
            if (!extras.containsKey(KEY_SONGS)) return null
            return RescanResult(extras.getInt(KEY_SONGS), extras.getInt(KEY_ADDED))
        }
    }
}
