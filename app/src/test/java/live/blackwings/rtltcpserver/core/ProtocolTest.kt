// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolTest {
    @Test
    fun headerBytes() {
        val h = RtlTcp.header(TunerTypes.R820T, 29)
        assertArrayEquals(
            byteArrayOf(0x52, 0x54, 0x4c, 0x30, 0, 0, 0, 5, 0, 0, 0, 29),
            h,
        )
    }

    @Test
    fun tunerNames() {
        assertEquals("E4000", TunerTypes.name(1))
        assertEquals("R820T", TunerTypes.name(5))
        assertEquals("R828D", TunerTypes.name(6))
        assertEquals("unknown", TunerTypes.name(0))
        assertEquals("unknown", TunerTypes.name(42))
    }

    @Test
    fun commandEncodeIsBigEndian() {
        assertArrayEquals(
            byteArrayOf(0x01, 0x05, 0xf5.toByte(), 0xe1.toByte(), 0x00),
            Command(CommandCode.FREQUENCY, 100_000_000).encode(),
        )
    }

    @Test
    fun descriptions() {
        assertEquals("frequency 100.000 MHz", Command(CommandCode.FREQUENCY, 100_000_000).describe())
        assertEquals("frequency 3500.000 MHz", Command(CommandCode.FREQUENCY, 3_500_000_000L.toInt()).describe())
        assertEquals("sample rate 1.92 MS/s", Command(CommandCode.SAMPLE_RATE, 1_920_000).describe())
        assertEquals("sample rate 2.4 MS/s", Command(CommandCode.SAMPLE_RATE, 2_400_000).describe())
        assertEquals("sample rate 250 kS/s", Command(CommandCode.SAMPLE_RATE, 250_000).describe())
        assertEquals("gain 49.6 dB", Command(CommandCode.GAIN, 496).describe())
        assertEquals("gain mode manual", Command(CommandCode.GAIN_MODE, 1).describe())
        assertEquals("gain mode auto", Command(CommandCode.GAIN_MODE, 0).describe())
        assertEquals("frequency correction -3 ppm", Command(CommandCode.FREQ_CORRECTION, -3).describe())
        assertEquals(
            "IF gain stage 1: 3.0 dB",
            Command(CommandCode.IF_GAIN, Command.ifGainValue(1, 30)).describe(),
        )
        assertEquals(
            "IF gain stage 2: -1.5 dB",
            Command(CommandCode.IF_GAIN, Command.ifGainValue(2, -15)).describe(),
        )
        assertEquals("direct sampling Q branch", Command(CommandCode.DIRECT_SAMPLING, 2).describe())
        assertEquals("bias tee on", Command(CommandCode.BIAS_TEE, 1).describe())
        assertEquals("unknown command 0x42 (value 7)", Command(0x42, 7).describe())
        assertNull(Command(0x42, 7).known)
    }

    @Test
    fun parserWholeCommands() {
        val out = mutableListOf<Command>()
        val bytes = Command(CommandCode.FREQUENCY, 433_920_000).encode() +
            Command(CommandCode.SAMPLE_RATE, 2_048_000).encode() +
            Command(CommandCode.GAIN, 496).encode()
        CommandParser().feed(bytes) { out.add(it) }
        assertEquals(
            listOf(
                Command(CommandCode.FREQUENCY, 433_920_000),
                Command(CommandCode.SAMPLE_RATE, 2_048_000),
                Command(CommandCode.GAIN, 496),
            ),
            out,
        )
    }

    @Test
    fun parserSplitAcrossChunks() {
        val cmds = listOf(
            Command(CommandCode.FREQUENCY, 1_090_000_000),
            Command(0x7f, -1),
            Command(CommandCode.BIAS_TEE, 1),
        )
        val bytes = cmds.fold(ByteArray(0)) { acc, c -> acc + c.encode() }
        // every possible chunking into pieces of 1..7 bytes
        for (chunk in 1..7) {
            val p = CommandParser()
            val out = mutableListOf<Command>()
            var i = 0
            while (i < bytes.size) {
                val n = minOf(chunk, bytes.size - i)
                p.feed(bytes, i, n) { out.add(it) }
                i += n
            }
            assertEquals("chunk $chunk", cmds, out)
            assertEquals(0, p.buffered)
        }
    }

    @Test
    fun parserKeepsPartialCommand() {
        val p = CommandParser()
        val out = mutableListOf<Command>()
        val b = Command(CommandCode.GAIN_MODE, 1).encode()
        p.feed(b, 0, 3) { out.add(it) }
        assertEquals(0, out.size)
        assertEquals(3, p.buffered)
        p.feed(b, 3, 2) { out.add(it) }
        assertEquals(listOf(Command(CommandCode.GAIN_MODE, 1)), out)
    }
}
