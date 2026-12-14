// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsbBlockSizeTest {
    @Test
    fun aboutThirtyMillisecondsWithinLimits() {
        assertEquals(16_384, UsbBlockSize.forRate(240_000)) // 14400 -> 14336 -> clamped
        assertEquals(16_384, UsbBlockSize.forRate(250_000))
        assertEquals(61_440, UsbBlockSize.forRate(1_024_000)) // 61440 = 120 * 512
        assertEquals(65_536, UsbBlockSize.forRate(1_920_000))
        assertEquals(65_536, UsbBlockSize.forRate(2_400_000))
        assertEquals(65_536, UsbBlockSize.forRate(3_200_000))
        assertEquals(16_384, UsbBlockSize.forRate(0))
        for (r in listOf(240_000, 300_000, 900_001, 1_024_000, 2_048_000)) {
            assertEquals(0, UsbBlockSize.forRate(r) % 512)
        }
    }

    @Test
    fun readStatsFromNativeArray() {
        assertNull(UsbReadStats.of(null))
        assertNull(UsbReadStats.of(LongArray(0)))
        val s = UsbReadStats.of(longArrayOf(0, 0, 0, 0, 0, 2))!!
        assertEquals(2L, s.stall)
        assertEquals(0L, s.overflow)
        assertEquals(
            "0 transfers completed, 0 empty, 0 bytes, 0 errors, 0 timed out, 2 stalled, 0 overflows",
            s.describe(),
        )
    }
}
