package io.github.mixooo.soranix.playback

/** MediaStore's placeholder for a missing tag (MediaStore.UNKNOWN_STRING). */
private const val UNKNOWN = "<unknown>"

/** One song from the phone's music library, with its tags cleaned up. */
data class Track(
    val id: Long,
    val title: String,
    val artist: String?,
    val album: String?,
    val albumId: Long,
    val durationMs: Long,
) {
    companion object {
        /**
         * Builds a track from raw MediaStore columns: a missing title falls back to the file name
         * without its extension, and blank or "<unknown>" artists and albums become null.
         */
        fun fromColumns(
            id: Long,
            title: String?,
            artist: String?,
            album: String?,
            albumId: Long,
            durationMs: Long,
            displayName: String?,
        ): Track {
            val name = displayName?.substringBeforeLast('.')?.trim()
            return Track(
                id = id,
                title = title.clean() ?: name.clean() ?: "#$id",
                artist = artist.clean(),
                album = album.clean(),
                albumId = albumId,
                durationMs = durationMs.coerceAtLeast(0),
            )
        }

        private fun String?.clean(): String? = this?.trim()?.takeUnless { it.isEmpty() || it == UNKNOWN }
    }
}

/** "Artist - Title", the way the desktop playlist writes a song; just the title without an artist. */
fun songLine(artist: CharSequence?, title: CharSequence?): String {
    val t = title?.toString()?.trim().orEmpty()
    val a = artist?.toString()?.trim().orEmpty()
    return when {
        a.isEmpty() -> t
        t.isEmpty() -> a
        else -> "$a - $t"
    }
}
