// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunerStateTest {
    private fun cmd(c: CommandCode, v: Int) = Command(c, v)

    @Test
    fun defaultsReplayOnlyEssentials() {
        val s = TunerState.initial(100_000_000, 1_920_000, null)
        assertEquals(
            listOf(
                cmd(CommandCode.FREQUENCY, 100_000_000),
                cmd(CommandCode.SAMPLE_RATE, 1_920_000),
                cmd(CommandCode.GAIN_MODE, 0),
                cmd(CommandCode.BIAS_TEE, 0),
            ),
            s.replayCommands(),
        )
    }

    @Test
    fun manualStartGain() {
        val s = TunerState.initial(100_000_000, 2_400_000, 296)
        assertTrue(s.gainManual)
        assertEquals(
            listOf(
                cmd(CommandCode.FREQUENCY, 100_000_000),
                cmd(CommandCode.SAMPLE_RATE, 2_400_000),
                cmd(CommandCode.GAIN_MODE, 1),
                cmd(CommandCode.GAIN, 296),
                cmd(CommandCode.BIAS_TEE, 0),
            ),
            s.replayCommands(),
        )
    }

    @Test
    fun everyCommandIsRecordedAndReplayedInSafeOrder() {
        var s = TunerState()
        listOf(
            cmd(CommandCode.BIAS_TEE, 1),
            cmd(CommandCode.FREQUENCY, 3_500_000_000L.toInt()),
            cmd(CommandCode.GAIN, 400),
            cmd(CommandCode.GAIN_MODE, 1),
            cmd(CommandCode.AGC_MODE, 1),
            cmd(CommandCode.IF_GAIN, Command.ifGainValue(2, -15)),
            cmd(CommandCode.IF_GAIN, Command.ifGainValue(1, 30)),
            cmd(CommandCode.FREQ_CORRECTION, -2),
            cmd(CommandCode.DIRECT_SAMPLING, 2),
            cmd(CommandCode.OFFSET_TUNING, 1),
            cmd(CommandCode.SAMPLE_RATE, 2_048_000),
            cmd(CommandCode.TEST_MODE, 1),
            cmd(CommandCode.RTL_XTAL, 28_800_100),
            cmd(CommandCode.TUNER_XTAL, 0), // 0 = unchanged
            Command(0x55, 1), // unknown: ignored
        ).forEach { s = s.apply(it) }
        assertEquals(3_500_000_000L, s.frequency)
        assertNull(s.tunerXtal)
        assertEquals(
            listOf(
                cmd(CommandCode.RTL_XTAL, 28_800_100),
                cmd(CommandCode.FREQUENCY, 3_500_000_000L.toInt()),
                cmd(CommandCode.SAMPLE_RATE, 2_048_000),
                cmd(CommandCode.FREQ_CORRECTION, -2),
                cmd(CommandCode.TEST_MODE, 1),
                cmd(CommandCode.DIRECT_SAMPLING, 2),
                cmd(CommandCode.OFFSET_TUNING, 1),
                cmd(CommandCode.GAIN_MODE, 1),
                cmd(CommandCode.GAIN, 400),
                cmd(CommandCode.IF_GAIN, Command.ifGainValue(1, 30)),
                cmd(CommandCode.IF_GAIN, Command.ifGainValue(2, -15)),
                cmd(CommandCode.AGC_MODE, 1),
                cmd(CommandCode.BIAS_TEE, 1),
            ),
            s.replayCommands(),
        )
    }

    @Test
    fun gainAndGainIndexReplaceEachOther() {
        var s = TunerState().apply(cmd(CommandCode.GAIN_MODE, 1)).apply(cmd(CommandCode.GAIN, 300))
        s = s.apply(cmd(CommandCode.GAIN_BY_INDEX, 12))
        assertNull(s.gain)
        assertTrue(s.replayCommands().contains(cmd(CommandCode.GAIN_BY_INDEX, 12)))
        s = s.apply(cmd(CommandCode.GAIN, 150))
        assertNull(s.gainIndex)
        assertTrue(s.replayCommands().contains(cmd(CommandCode.GAIN, 150)))
    }

    @Test
    fun autoGainDoesNotReplayManualGain() {
        val s = TunerState().apply(cmd(CommandCode.GAIN, 300)).apply(cmd(CommandCode.GAIN_MODE, 0))
        assertEquals(300, s.gain)
        assertTrue(s.replayCommands().none { it.code == CommandCode.GAIN.code })
    }

    @Test
    fun switchingBackToDefaultsIsNotReplayed() {
        val s = TunerState()
            .apply(cmd(CommandCode.BIAS_TEE, 1)).apply(cmd(CommandCode.BIAS_TEE, 0))
            .apply(cmd(CommandCode.DIRECT_SAMPLING, 1)).apply(cmd(CommandCode.DIRECT_SAMPLING, 0))
        assertEquals(4, s.replayCommands().size)
        assertEquals(cmd(CommandCode.BIAS_TEE, 0), s.replayCommands().last())
    }
}
