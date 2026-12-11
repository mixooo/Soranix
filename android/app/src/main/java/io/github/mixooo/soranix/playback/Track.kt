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
    /** MediaStore's track number (disc × 1000 + track), 0 when unknown. */
    val track: Int = 0,
    /** A music video: a video file with song tags. */
    val video: Boolean = false,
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
            track: Int = 0,
            video: Boolean = false,
        ): Track {
            val name = displayName?.substringBeforeLast('.')?.trim()
            return Track(
                id = id,
                title = title.clean() ?: name.clean() ?: "#$id",
                artist = artist.clean(),
                album = album.clean(),
                albumId = albumId,
                durationMs = durationMs.coerceAtLeast(0),
                track = track.coerceAtLeast(0),
                video = video,
            )
        }

        /** Artist, album, track number, title; missing artists and albums first, case ignored. */
        val ORDER: Comparator<Track> = compareBy<Track, String>(String.CASE_INSENSITIVE_ORDER) { it.artist.orEmpty() }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.album.orEmpty() }
            .thenBy { it.track }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }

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
