// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

/** Snapshot of everything the screen shows. Published by [ServerEngine.status]. */
data class ServerStatus(
    val running: Boolean = false,
    /** Wall clock ms when the server was started; null when stopped. */
    val startedAtMs: Long? = null,
    /** The listening socket is open. */
    val listening: Boolean = false,
    /** Configured port, or the actual one once bound (differs only for port 0). */
    val port: Int = ServerConfig.DEFAULT_PORT,
    /** null = all interfaces. */
    val bindAddress: String? = null,
    /** Connections from outside the local network are refused. */
    val localNetworkOnly: Boolean = true,
    /** Why the port cannot be bound (retried with backoff); null when fine. */
    val bindError: String? = null,
    val deviceState: DeviceState = DeviceState.Stopped,
    /** Last device problem (open failure, USB error); null when fine. */
    val deviceError: String? = null,
    /** The stick last opened; kept while it is away. */
    val device: DeviceInfo? = null,
    /** Settings as last requested. */
    val tuner: TunerState = TunerState(),
    /** Values read back from the open stick; null while it is closed. */
    val actualFrequency: Long? = null,
    val actualSampleRate: Int? = null,
    /** Tenths of dB. */
    val actualGain: Int? = null,
    /** The streaming client, if any. */
    val client: ClientStatus? = null,
    /** Samples dropped because the client was too slow, since the server started. */
    val totalDroppedSamples: Long = 0,
    val queueBytes: Int = 0,
    val queueCapacity: Int = 0,
    /** USB read errors, stalls and hangs since the server started. */
    val usbErrors: Int = 0,
    /** Recovery step in progress for a stick that delivers no samples (1..3), 0 = none. */
    val recoveryStep: Int = 0,
    /** All recovery steps failed; still retried in the background, a re-plug is advised. */
    val recoveryExhausted: Boolean = false,
    /** Recoveries after which the stick still delivered nothing, since the server started. */
    val failedRecoveries: Int = 0,
    /** Samples per second arriving from the stick, also while no client streams. */
    val usbSamplesPerSecond: Double = 0.0,
    /** USB counters of the current or last read. */
    val lastReadStats: UsbReadStats? = null,
    /** Clients that got a streaming session since the server started. */
    val clientsServed: Int = 0,
    /** Connections turned away because another client was streaming. */
    val busyRejected: Int = 0,
) {
    val queueFill: Float get() = if (queueCapacity > 0) queueBytes.toFloat() / queueCapacity else 0f
}

data class ClientStatus(
    /** "host:port" of the client. */
    val address: String,
    /** Wall clock ms. */
    val connectedAtMs: Long,
    /** Samples are being read for it (false right after connect, or while the stick is away). */
    val streaming: Boolean,
    val bytesSent: Long,
    /** Measured over about one second. */
    val samplesPerSecond: Double,
    /** Samples dropped for this client because it read too slowly. */
    val droppedSamples: Long,
)
