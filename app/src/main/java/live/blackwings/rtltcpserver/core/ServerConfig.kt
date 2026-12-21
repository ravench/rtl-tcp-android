// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

/** Everything [ServerEngine.start] needs. Timeouts are injectable so tests run fast. */
data class ServerConfig(
    /** TCP port; 0 = any free port (tests), the actual one is in [ServerStatus.port]. */
    val port: Int = DEFAULT_PORT,
    /** Address to listen on, e.g. "127.0.0.1"; null = all interfaces. */
    val bindAddress: String? = null,
    /** Close connections from outside the local network at once (the engine's ConnectionFilter). */
    val localNetworkOnly: Boolean = true,
    /** Hz. */
    val startFrequency: Long = DEFAULT_FREQUENCY,
    val startSampleRate: Int = DEFAULT_SAMPLE_RATE,
    /** Tenths of dB; null = automatic gain. */
    val startGain: Int? = null,
    /**
     * Keep the stick streaming between clients: read continuously while the stick is open and
     * discard the samples while no client streams, instead of stopping the read when a client
     * leaves. Stopping a read cancels in-flight USB transfers, which some phones' USB host
     * drivers handle badly (on a MediaTek MUSB host it left the endpoint dead until a phone
     * restart, once it crashed the kernel). Costs power while no client is connected. A read
     * is then cancelled only when the server stops, for a recovery step, or when the stick is
     * gone. false: read only while a client is connected.
     */
    val readWhileIdle: Boolean = true,
    /** Bytes buffered between USB and the client before the oldest are dropped. */
    val queueCapacity: Int = SampleQueue.DEFAULT_CAPACITY,
    /** A client into which no byte could be written for this long is disconnected. */
    val clientStallTimeoutMs: Long = 15_000,
    /** No samples from the stick for this long while streaming counts as a USB error. */
    val usbStallTimeoutMs: Long = 3_000,
    /**
     * Until the first samples of a read arrive, this shorter timeout applies instead, so a read
     * that starts silent is repaired in about a second, well within the 5 s clients typically
     * wait for data before they reconnect. Counted from the moment reading has really started.
     */
    val usbStartTimeoutMs: Long = 800,
    /**
     * How long a new client waits for a stick that was never opened; then it is closed without
     * a header. Clients typically wait about 3 s for the header.
     */
    val deviceWaitTimeoutMs: Long = 2_000,
    /**
     * A new connection replaces the current client if that one has not started streaming yet or
     * no byte could be written to it for this long (e.g. it vanished while the stick was away).
     */
    val takeoverIdleMs: Long = 5_000,
    /**
     * A connection that arrives while another client streams gets nothing (as with rtl_tcp,
     * where it waits in the backlog) and is closed after this time.
     */
    val busyHoldMs: Long = 1_000,
    /** At most this many such waiting connections are held; further ones are closed at once. */
    val maxBusyHeld: Int = 8,
    /**
     * USB reading starts at a client's first command or after this delay, so a discovery
     * sweep (connect, read the header, disconnect) does not touch the stick at all.
     */
    val probeGraceMs: Long = 250,
    /** How long a cancelled USB read may take to return before the stick counts as hanging. */
    val usbCancelTimeoutMs: Long = 2_000,
    /**
     * Retry delays once the recovery ladder for a stick that delivers no samples is exhausted
     * (each attempt runs the last step again); the last one repeats. A USB event or a new
     * client cuts the wait short.
     */
    val silentRetryMs: List<Long> = listOf(10_000L, 30_000L, 60_000L),
    /** Retry delays for opening the stick and binding the port; the last one repeats. */
    val backoffMs: List<Long> = DeviceStateMachine.DEFAULT_BACKOFF_MS,
    /** Periodic status publication interval. */
    val statusIntervalMs: Long = 500,
) {
    init {
        require(port in 0..65535) { "port out of range: $port" }
        require(backoffMs.isNotEmpty()) { "backoffMs must not be empty" }
    }

    companion object {
        const val DEFAULT_PORT = 1234
        const val DEFAULT_FREQUENCY = 100_000_000L
        const val DEFAULT_SAMPLE_RATE = 1_920_000
    }
}
