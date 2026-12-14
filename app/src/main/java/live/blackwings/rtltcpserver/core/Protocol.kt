// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import java.util.Locale

/**
 * The rtl_tcp wire protocol, as implemented by librtlsdr's rtl_tcp.c.
 *
 * Server to client: a 12 byte header ("RTL0", tuner type, gain step count, both uint32 big
 * endian), then raw unsigned 8 bit I/Q samples. Client to server: 5 byte commands, one byte
 * code and a uint32 big endian value.
 */
object RtlTcp {
    const val HEADER_SIZE = 12
    const val COMMAND_SIZE = 5

    /** Builds the 12 byte greeting sent to every client right after it connects. */
    fun header(tunerType: Int, gainCount: Int): ByteArray {
        val b = ByteArray(HEADER_SIZE)
        b[0] = 'R'.code.toByte()
        b[1] = 'T'.code.toByte()
        b[2] = 'L'.code.toByte()
        b[3] = '0'.code.toByte()
        putIntBe(b, 4, tunerType)
        putIntBe(b, 8, gainCount)
        return b
    }

    internal fun putIntBe(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }

    internal fun getIntBe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 24) or
            ((b[off + 1].toInt() and 0xff) shl 16) or
            ((b[off + 2].toInt() and 0xff) shl 8) or
            (b[off + 3].toInt() and 0xff)
}

/** Tuner type numbers of librtlsdr's enum rtlsdr_tuner, as sent in the header. */
object TunerTypes {
    const val UNKNOWN = 0
    const val E4000 = 1
    const val FC0012 = 2
    const val FC0013 = 3
    const val FC2580 = 4
    const val R820T = 5
    const val R828D = 6

    fun name(type: Int): String = when (type) {
        E4000 -> "E4000"
        FC0012 -> "FC0012"
        FC0013 -> "FC0013"
        FC2580 -> "FC2580"
        R820T -> "R820T"
        R828D -> "R828D"
        else -> "unknown"
    }
}

/** The command codes rtl_tcp knows. */
enum class CommandCode(val code: Int) {
    FREQUENCY(0x01),
    SAMPLE_RATE(0x02),
    GAIN_MODE(0x03),
    GAIN(0x04),
    FREQ_CORRECTION(0x05),
    IF_GAIN(0x06),
    TEST_MODE(0x07),
    AGC_MODE(0x08),
    DIRECT_SAMPLING(0x09),
    OFFSET_TUNING(0x0a),
    RTL_XTAL(0x0b),
    TUNER_XTAL(0x0c),
    GAIN_BY_INDEX(0x0d),
    BIAS_TEE(0x0e);

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): CommandCode? = byCode[code]
    }
}

/** One client command. [value] is the raw uint32 from the wire, stored in an Int. */
data class Command(val code: Int, val value: Int) {
    constructor(code: CommandCode, value: Int) : this(code.code, value)

    val known: CommandCode? get() = CommandCode.of(code)

    /** The value read as unsigned 32 bit (frequencies above 2.1 GHz). */
    val unsignedValue: Long get() = value.toLong() and 0xffffffffL

    fun encode(): ByteArray {
        val b = ByteArray(RtlTcp.COMMAND_SIZE)
        b[0] = code.toByte()
        RtlTcp.putIntBe(b, 1, value)
        return b
    }

    /** Human readable form for the event log, e.g. "frequency 100.000 MHz". */
    fun describe(): String = when (known) {
        CommandCode.FREQUENCY -> "frequency ${Format.frequency(unsignedValue)}"
        CommandCode.SAMPLE_RATE -> "sample rate ${Format.sampleRate(unsignedValue)}"
        CommandCode.GAIN_MODE -> "gain mode ${if (value != 0) "manual" else "auto"}"
        CommandCode.GAIN -> "gain ${Format.tenthsDb(value)}"
        CommandCode.FREQ_CORRECTION -> "frequency correction $value ppm"
        CommandCode.IF_GAIN -> "IF gain stage ${ifStage(value)}: ${Format.tenthsDb(ifGain(value))}"
        CommandCode.TEST_MODE -> "test mode ${onOff(value)}"
        CommandCode.AGC_MODE -> "RTL AGC ${onOff(value)}"
        CommandCode.DIRECT_SAMPLING -> "direct sampling " + when (value) {
            0 -> "off"
            1 -> "I branch"
            2 -> "Q branch"
            else -> "mode $value"
        }
        CommandCode.OFFSET_TUNING -> "offset tuning ${onOff(value)}"
        CommandCode.RTL_XTAL -> "RTL xtal $unsignedValue Hz"
        CommandCode.TUNER_XTAL -> "tuner xtal $unsignedValue Hz"
        CommandCode.GAIN_BY_INDEX -> "gain index $value"
        CommandCode.BIAS_TEE -> "bias tee ${onOff(value)}"
        null -> String.format(Locale.ROOT, "unknown command 0x%02x (value %d)", code, value)
    }

    companion object {
        /** IF gain command value: stage in the high 16 bits, gain (tenths of dB, signed) low. */
        fun ifGainValue(stage: Int, tenthsDb: Int): Int = (stage shl 16) or (tenthsDb and 0xffff)
        fun ifStage(value: Int): Int = value ushr 16
        fun ifGain(value: Int): Int = value.toShort().toInt()
        private fun onOff(v: Int) = if (v != 0) "on" else "off"
    }
}

/** Formatting helpers shared by the log and (later) the UI. */
object Format {
    fun frequency(hz: Long): String = when {
        hz >= 1_000_000 -> String.format(Locale.ROOT, "%.3f MHz", hz / 1e6)
        hz >= 1_000 -> String.format(Locale.ROOT, "%.3f kHz", hz / 1e3)
        else -> "$hz Hz"
    }

    /** 1920000 -> "1.92 MS/s", 2400000 -> "2.4 MS/s". */
    fun sampleRate(sps: Long): String = when {
        sps >= 1_000_000 -> trim(String.format(Locale.ROOT, "%.3f", sps / 1e6)) + " MS/s"
        sps >= 1_000 -> trim(String.format(Locale.ROOT, "%.3f", sps / 1e3)) + " kS/s"
        else -> "$sps S/s"
    }

    /** 496 -> "49.6 dB", -10 -> "-1.0 dB". */
    fun tenthsDb(tenths: Int): String = String.format(Locale.ROOT, "%.1f dB", tenths / 10.0)

    private fun trim(s: String): String =
        if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
}

/**
 * Splits the client's byte stream into commands. Bytes of an incomplete command are kept until
 * the rest arrives. Not thread safe: one parser per client connection.
 */
class CommandParser {
    private val pending = ByteArray(RtlTcp.COMMAND_SIZE)
    private var pendingLen = 0

    /** Number of bytes of an incomplete command currently buffered. */
    val buffered: Int get() = pendingLen

    fun feed(data: ByteArray, off: Int = 0, len: Int = data.size, onCommand: (Command) -> Unit) {
        var i = off
        val end = off + len
        while (i < end) {
            val n = minOf(RtlTcp.COMMAND_SIZE - pendingLen, end - i)
            System.arraycopy(data, i, pending, pendingLen, n)
            pendingLen += n
            i += n
            if (pendingLen == RtlTcp.COMMAND_SIZE) {
                pendingLen = 0
                onCommand(Command(pending[0].toInt() and 0xff, RtlTcp.getIntBe(pending, 1)))
            }
        }
    }

    fun reset() {
        pendingLen = 0
    }
}
