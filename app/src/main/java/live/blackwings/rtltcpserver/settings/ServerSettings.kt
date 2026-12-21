// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import live.blackwings.rtltcpserver.core.ServerConfig
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.InetAddress
import java.net.UnknownHostException

/** The user's settings. They apply when the server starts. */
data class ServerSettings(
    val port: Int = ServerConfig.DEFAULT_PORT,
    /** Empty = the local network only; [ALL_NETWORKS] (or "::") = every network; else one address. */
    val bindAddress: String = "",
    val startFrequencyHz: Long = ServerConfig.DEFAULT_FREQUENCY,
    val startSampleRate: Int = ServerConfig.DEFAULT_SAMPLE_RATE,
    /** Tenths of dB; null = automatic gain. */
    val startGainTenthsDb: Int? = null,
    val startOnBoot: Boolean = false,
    /** Keep the stick streaming between clients (ServerConfig.readWhileIdle). */
    val keepStreaming: Boolean = true,
) {
    fun toConfig() = ServerConfig(
        port = port,
        bindAddress = bindAddress.takeIf { it.isNotBlank() && !SettingsValidation.isAllNetworks(it) },
        localNetworkOnly = bindAddress.isBlank(),
        startFrequency = startFrequencyHz,
        startSampleRate = startSampleRate,
        startGain = startGainTenthsDb,
        readWhileIdle = keepStreaming,
    )

    companion object {
        const val ALL_NETWORKS = "0.0.0.0"
    }
}

enum class SettingError {
    NOT_A_NUMBER,
    PORT_RANGE,
    ADDRESS_SYNTAX,
    FREQUENCY_RANGE,
    SAMPLE_RATE_RANGE,
    GAIN_RANGE,
}

sealed interface Parsed<out T> {
    data class Ok<T>(val value: T) : Parsed<T>
    data class Invalid(val error: SettingError) : Parsed<Nothing>
}

/** Parses and checks the text of the settings fields. Pure. */
object SettingsValidation {
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    /** Hz; the frequency is a uint32 on the wire. */
    const val MIN_FREQUENCY = 1_000L
    const val MAX_FREQUENCY = 4_294_967_295L

    val SAMPLE_RATE_CHOICES = listOf(240_000, 1_024_000, 1_920_000, 2_048_000, 2_400_000)

    /** librtlsdr's rtlsdr_set_sample_rate accepts these ranges (Hz). */
    val SAMPLE_RATE_RANGES = listOf(225_001..300_000, 900_001..3_200_000)

    /** Tenths of dB. */
    const val MIN_GAIN = -100
    const val MAX_GAIN = 600

    fun port(text: String): Parsed<Int> {
        val v = text.trim().toIntOrNull() ?: return Parsed.Invalid(SettingError.NOT_A_NUMBER)
        return if (v in MIN_PORT..MAX_PORT) Parsed.Ok(v) else Parsed.Invalid(SettingError.PORT_RANGE)
    }

    /** Empty = the local network only; otherwise an IPv4 or IPv6 literal (no host names: no DNS). */
    fun bindAddress(text: String): Parsed<String> {
        val t = text.trim()
        if (t.isEmpty()) return Parsed.Ok("")
        return if (isIpv4Literal(t) || isIpv6Literal(t)) Parsed.Ok(t) else Parsed.Invalid(SettingError.ADDRESS_SYNTAX)
    }

    /** An "any" address (0.0.0.0, ::) stands for all networks. */
    fun isAllNetworks(text: String): Boolean {
        val t = text.trim()
        // a checked literal: getByName does not ask a name server
        return (isIpv4Literal(t) || isIpv6Literal(t)) &&
            try {
                InetAddress.getByName(t).isAnyLocalAddress
            } catch (_: UnknownHostException) {
                false
            }
    }

    fun frequencyMhz(text: String): Parsed<Long> {
        val mhz = decimal(text) ?: return Parsed.Invalid(SettingError.NOT_A_NUMBER)
        val hz = mhz.movePointRight(6).setScale(0, RoundingMode.HALF_UP)
        if (hz < BigDecimal.valueOf(MIN_FREQUENCY) || hz > BigDecimal.valueOf(MAX_FREQUENCY)) {
            return Parsed.Invalid(SettingError.FREQUENCY_RANGE)
        }
        return Parsed.Ok(hz.toLong())
    }

    /** Sample rate in MS/s, e.g. "2.4" or "0.25". */
    fun sampleRateMsps(text: String): Parsed<Int> {
        val msps = decimal(text) ?: return Parsed.Invalid(SettingError.NOT_A_NUMBER)
        val hz = msps.movePointRight(6).setScale(0, RoundingMode.HALF_UP)
        if (hz > BigDecimal.valueOf(Int.MAX_VALUE.toLong())) return Parsed.Invalid(SettingError.SAMPLE_RATE_RANGE)
        val v = hz.toInt()
        return if (isValidSampleRate(v)) Parsed.Ok(v) else Parsed.Invalid(SettingError.SAMPLE_RATE_RANGE)
    }

    fun isValidSampleRate(hz: Int) = SAMPLE_RATE_RANGES.any { hz in it }

    /** "auto" or empty = automatic gain (null); otherwise dB. */
    fun gainDb(text: String): Parsed<Int?> {
        val t = text.trim()
        if (t.isEmpty() || t.equals("auto", ignoreCase = true)) return Parsed.Ok(null)
        val db = decimal(t) ?: return Parsed.Invalid(SettingError.NOT_A_NUMBER)
        val tenths = db.movePointRight(1).setScale(0, RoundingMode.HALF_UP)
        if (tenths < BigDecimal.valueOf(MIN_GAIN.toLong()) || tenths > BigDecimal.valueOf(MAX_GAIN.toLong())) {
            return Parsed.Invalid(SettingError.GAIN_RANGE)
        }
        return Parsed.Ok(tenths.toInt())
    }

    /** Accepts "." or "," as decimal separator. */
    private fun decimal(text: String): BigDecimal? = try {
        val t = text.trim().replace(',', '.')
        if (t.isEmpty() || t.length > 20) null else BigDecimal(t)
    } catch (_: NumberFormatException) {
        null
    }

    fun isIpv4Literal(s: String): Boolean {
        val parts = s.split('.')
        return parts.size == 4 && parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) && p.toInt() <= 255 &&
                !(p.length > 1 && p[0] == '0')
        }
    }

    fun isIpv6Literal(s: String): Boolean {
        if (!s.contains(':') || s.count { it == ':' } > 7) return false
        if (!s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
        if (s.split("::").size > 2) return false
        val groups = s.split(':').filter { it.isNotEmpty() }
        return groups.all { g -> (g.length <= 4 && !g.contains('.')) || isIpv4Literal(g) } &&
            (s.contains("::") || groups.size == 8 || (groups.size == 7 && groups.last().contains('.')))
    }

    /** Text for the fields: frequency in MHz, rate in MS/s, gain in dB. */
    fun formatMhz(hz: Long): String = BigDecimal.valueOf(hz).movePointLeft(6).stripTrailingZeros().toPlainString()
    fun formatMsps(hz: Int): String = BigDecimal.valueOf(hz.toLong()).movePointLeft(6).stripTrailingZeros().toPlainString()
    fun formatDb(tenths: Int?): String =
        tenths?.let { BigDecimal.valueOf(it.toLong()).movePointLeft(1).stripTrailingZeros().toPlainString() } ?: ""
}

/** SharedPreferences storage of [ServerSettings] and of whether the server should run. */
class SettingsStore(private val prefs: SharedPreferences) {
    constructor(context: Context) :
        this(context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE))

    fun load(): ServerSettings {
        val d = ServerSettings()
        val rate = prefs.getInt(K_RATE, d.startSampleRate)
        return ServerSettings(
            port = prefs.getInt(K_PORT, d.port).takeIf { it in SettingsValidation.MIN_PORT..SettingsValidation.MAX_PORT } ?: d.port,
            bindAddress = prefs.getString(K_BIND, d.bindAddress).orEmpty(),
            startFrequencyHz = prefs.getLong(K_FREQ, d.startFrequencyHz),
            startSampleRate = if (SettingsValidation.isValidSampleRate(rate)) rate else d.startSampleRate,
            startGainTenthsDb = if (prefs.contains(K_GAIN)) prefs.getInt(K_GAIN, 0) else null,
            startOnBoot = prefs.getBoolean(K_BOOT, d.startOnBoot),
            keepStreaming = prefs.getBoolean(K_KEEP_STREAMING, d.keepStreaming),
        )
    }

    fun save(s: ServerSettings) {
        prefs.edit {
            putInt(K_PORT, s.port)
            putString(K_BIND, s.bindAddress)
            putLong(K_FREQ, s.startFrequencyHz)
            putInt(K_RATE, s.startSampleRate)
            if (s.startGainTenthsDb == null) remove(K_GAIN) else putInt(K_GAIN, s.startGainTenthsDb)
            putBoolean(K_BOOT, s.startOnBoot)
            putBoolean(K_KEEP_STREAMING, s.keepStreaming)
        }
    }

    /** The user wants the server running (restored after a process restart or an update). */
    var shouldRun: Boolean
        get() = prefs.getBoolean(K_RUN, false)
        set(v) = prefs.edit { putBoolean(K_RUN, v) }

    private companion object {
        const val FILE = "settings"
        const val K_PORT = "port"
        const val K_BIND = "bind_address"
        const val K_FREQ = "start_frequency_hz"
        const val K_RATE = "start_sample_rate"
        const val K_GAIN = "start_gain_tenths_db"
        const val K_BOOT = "start_on_boot"
        const val K_KEEP_STREAMING = "keep_streaming"
        const val K_RUN = "should_run"
    }
}
