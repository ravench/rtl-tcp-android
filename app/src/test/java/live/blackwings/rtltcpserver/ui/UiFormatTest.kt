// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.ui

import live.blackwings.rtltcpserver.core.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class UiFormatTest {
    @Test
    fun durations() {
        assertEquals("5 s", UiFormat.duration(5_400))
        assertEquals("1 min 05 s", UiFormat.duration(65_000))
        assertEquals("1 h 02 min", UiFormat.duration(3_725_000))
        assertEquals("1 d 1 h", UiFormat.duration(90_000_000))
        assertEquals("0 s", UiFormat.duration(-5))
    }

    @Test
    fun bytesAndPercent() {
        assertEquals("999 B", UiFormat.bytes(999))
        assertEquals("5.6 MB", UiFormat.bytes(5_600_000))
        assertEquals(100, UiFormat.percent(1.92e6, 1_920_000))
        assertEquals(0, UiFormat.percent(1.0, 0))
    }

    @Test
    fun logShowsTheNewestLinesFirst() {
        val log = (1..120).map { LogEntry(it.toLong(), "line $it") }
        assertEquals((120 downTo 106).map { "line $it" }, UiFormat.visibleLog(log, expanded = false).map { it.message })
        assertEquals((120 downTo 21).map { "line $it" }, UiFormat.visibleLog(log, expanded = true).map { it.message })
        assertEquals(listOf("line 2", "line 1"), UiFormat.visibleLog(log.take(2), expanded = false).map { it.message })
    }
}
