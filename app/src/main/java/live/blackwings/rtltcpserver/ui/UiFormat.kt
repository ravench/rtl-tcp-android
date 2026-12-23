// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.ui

import live.blackwings.rtltcpserver.core.LogEntry
import java.util.Locale

/** Small pure formatting helpers for the screen. */
object UiFormat {
    /** Log lines on the screen, before and after "Show more". */
    const val LOG_LINES_SHORT = 15
    const val LOG_LINES_LONG = 100

    /** The part of the log the screen shows, newest line first. */
    fun visibleLog(log: List<LogEntry>, expanded: Boolean): List<LogEntry> =
        log.asReversed().take(if (expanded) LOG_LINES_LONG else LOG_LINES_SHORT)

    /** 65 s -> "1 min 05 s", 3725 s -> "1 h 02 min", 90000 s -> "1 d 1 h". */
    fun duration(ms: Long): String {
        val s = (ms.coerceAtLeast(0)) / 1000
        return when {
            s < 60 -> "$s s"
            s < 3600 -> String.format(Locale.ROOT, "%d min %02d s", s / 60, s % 60)
            s < 86400 -> String.format(Locale.ROOT, "%d h %02d min", s / 3600, (s % 3600) / 60)
            else -> String.format(Locale.ROOT, "%d d %d h", s / 86400, (s % 86400) / 3600)
        }
    }

    /** 1234 -> "1.2 kB", 5_600_000 -> "5.6 MB". */
    fun bytes(b: Long): String = when {
        b < 1_000 -> "$b B"
        b < 1_000_000 -> String.format(Locale.ROOT, "%.1f kB", b / 1e3)
        b < 1_000_000_000 -> String.format(Locale.ROOT, "%.1f MB", b / 1e6)
        else -> String.format(Locale.ROOT, "%.2f GB", b / 1e9)
    }

    /** Delivered rate as percent of the set rate, 0 if unknown. */
    fun percent(measured: Double, set: Int): Int =
        if (set <= 0) 0 else Math.round(measured * 100.0 / set).toInt()
}
