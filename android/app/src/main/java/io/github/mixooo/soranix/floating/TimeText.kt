package io.github.mixooo.soranix.floating

import java.util.Locale

/** Times as the player shows them. */
object TimeText {

    /** For lists: "3:07", or "1:02:45" past an hour. Empty when unknown (negative). */
    fun duration(ms: Long): String {
        if (ms < 0) return ""
        val total = ms / 1000
        val h = total / 3600
        val m = total % 3600 / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.ROOT, "%d:%02d", m, s)
        }
    }

    /**
     * The five characters of the 7-segment display: "MM:SS" up to 99:59, then "HHhMM" (hours and
     * minutes, up to 99h59). Negative times show as 00:00.
     */
    fun lcd(ms: Long): String {
        val total = ms.coerceAtLeast(0) / 1000
        val minutes = total / 60
        return if (minutes <= 99) {
            String.format(Locale.ROOT, "%02d:%02d", minutes, total % 60)
        } else {
            val hours = (total / 3600).coerceAtMost(99)
            val mins = if (total / 3600 > 99) 59 else total % 3600 / 60
            String.format(Locale.ROOT, "%02dh%02d", hours, mins)
        }
    }
}
