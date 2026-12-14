// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

/**
 * The tuner settings as last requested by a client (or the start values). Immutable; [apply]
 * returns the updated state. Like upstream rtl_tcp the state outlives a client connection: it
 * is kept while the server runs and replayed onto the stick whenever it is (re)opened.
 */
data class TunerState(
    /** Hz. */
    val frequency: Long = ServerConfig.DEFAULT_FREQUENCY,
    /** Samples per second. */
    val sampleRate: Int = ServerConfig.DEFAULT_SAMPLE_RATE,
    /** false = automatic tuner gain. */
    val gainManual: Boolean = false,
    /** Tenths of dB, set by the gain command (cleared by gain-by-index). */
    val gain: Int? = null,
    /** Set by the gain-by-index command (cleared by the gain command). */
    val gainIndex: Int? = null,
    val ppm: Int = 0,
    /** IF gain per stage, tenths of dB. */
    val ifGains: Map<Int, Int> = emptyMap(),
    val testMode: Boolean = false,
    val agc: Boolean = false,
    /** 0 off, 1 I branch, 2 Q branch. */
    val directSampling: Int = 0,
    val offsetTuning: Boolean = false,
    /** Hz; null = stick default. */
    val rtlXtal: Long? = null,
    val tunerXtal: Long? = null,
    val biasTee: Boolean = false,
) {
    fun apply(cmd: Command): TunerState = when (cmd.known) {
        CommandCode.FREQUENCY -> copy(frequency = cmd.unsignedValue)
        CommandCode.SAMPLE_RATE -> copy(sampleRate = cmd.value)
        CommandCode.GAIN_MODE -> copy(gainManual = cmd.value != 0)
        CommandCode.GAIN -> copy(gain = cmd.value, gainIndex = null)
        CommandCode.FREQ_CORRECTION -> copy(ppm = cmd.value)
        CommandCode.IF_GAIN ->
            copy(ifGains = ifGains + (Command.ifStage(cmd.value) to Command.ifGain(cmd.value)))
        CommandCode.TEST_MODE -> copy(testMode = cmd.value != 0)
        CommandCode.AGC_MODE -> copy(agc = cmd.value != 0)
        CommandCode.DIRECT_SAMPLING -> copy(directSampling = cmd.value)
        CommandCode.OFFSET_TUNING -> copy(offsetTuning = cmd.value != 0)
        // 0 means "leave unchanged" in librtlsdr's rtlsdr_set_xtal_freq
        CommandCode.RTL_XTAL -> if (cmd.value == 0) this else copy(rtlXtal = cmd.unsignedValue)
        CommandCode.TUNER_XTAL -> if (cmd.value == 0) this else copy(tunerXtal = cmd.unsignedValue)
        CommandCode.GAIN_BY_INDEX -> copy(gainIndex = cmd.value, gain = null)
        CommandCode.BIAS_TEE -> copy(biasTee = cmd.value != 0)
        null -> this
    }

    /**
     * Commands that bring a freshly opened stick into this state, in a safe order: crystals,
     * frequency, sample rate, correction and sampling modes (they retune by themselves), then
     * gains. Settings
     * still at the stick's defaults are skipped; rate, frequency and gain mode are always sent.
     */
    fun replayCommands(): List<Command> = buildList {
        rtlXtal?.let { add(Command(CommandCode.RTL_XTAL, it.toInt())) }
        tunerXtal?.let { add(Command(CommandCode.TUNER_XTAL, it.toInt())) }
        // frequency before the rate: the rtl-sdr-blog fork retunes to the current frequency
        // inside set_sample_rate, which on a fresh stick is 0 Hz (briefly direct sampling,
        // "PLL not locked"). Correction, sampling modes and offset tuning retune themselves.
        add(Command(CommandCode.FREQUENCY, frequency.toInt()))
        add(Command(CommandCode.SAMPLE_RATE, sampleRate))
        if (ppm != 0) add(Command(CommandCode.FREQ_CORRECTION, ppm))
        if (testMode) add(Command(CommandCode.TEST_MODE, 1))
        if (directSampling != 0) add(Command(CommandCode.DIRECT_SAMPLING, directSampling))
        if (offsetTuning) add(Command(CommandCode.OFFSET_TUNING, 1))
        add(Command(CommandCode.GAIN_MODE, if (gainManual) 1 else 0))
        if (gainManual) {
            when {
                gainIndex != null -> add(Command(CommandCode.GAIN_BY_INDEX, gainIndex))
                gain != null -> add(Command(CommandCode.GAIN, gain))
            }
        }
        for ((stage, g) in ifGains.toSortedMap()) {
            add(Command(CommandCode.IF_GAIN, Command.ifGainValue(stage, g)))
        }
        if (agc) add(Command(CommandCode.AGC_MODE, 1))
        // always sent: a stick left with the bias tee on by another app would otherwise keep
        // DC on the antenna input, which can damage whatever is connected there
        add(Command(CommandCode.BIAS_TEE, if (biasTee) 1 else 0))
    }

    /** Short summary for the log. */
    fun summary(): String = buildString {
        append(Format.frequency(frequency)).append(", ")
        append(Format.sampleRate(sampleRate.toLong() and 0xffffffffL)).append(", gain ")
        append(
            when {
                !gainManual -> "auto"
                gainIndex != null -> "index $gainIndex"
                gain != null -> Format.tenthsDb(gain)
                else -> "manual"
            },
        )
        if (ppm != 0) append(", ").append(ppm).append(" ppm")
        if (directSampling != 0) append(", direct sampling ").append(directSampling)
        if (offsetTuning) append(", offset tuning")
        if (agc) append(", RTL AGC")
        if (biasTee) append(", bias tee")
    }

    companion object {
        /** Start state from the configured start values; [gain] null = automatic gain. */
        fun initial(frequency: Long, sampleRate: Int, gain: Int?): TunerState =
            TunerState(frequency = frequency, sampleRate = sampleRate, gainManual = gain != null, gain = gain)
    }
}
