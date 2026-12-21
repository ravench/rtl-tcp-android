// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The rtl_tcp server. Driven by the Android service: [start], [stop], [notifyDeviceChanged] on
 * USB attach, detach and permission results. Publishes [status] and writes to [log].
 *
 * Threads of a run (all daemon, named "rtltcp-*"): accept, writer and command per client,
 * device control, USB reader while streaming, monitor (stall checks, rates, periodic status).
 */
class ServerEngine(
    private val provider: DeviceProvider,
    val log: EventLog = EventLog(),
    /** Used with ServerConfig.localNetworkOnly. The default knows no network: only the phone itself. */
    private val filter: ConnectionFilter = LocalNetworkRule { emptyList() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Run(
        val config: ServerConfig,
        val queue: SampleQueue,
        val device: DeviceController,
        val clients: ClientServer,
        val startedAtMs: Long,
    ) {
        val stopLatch = CountDownLatch(1)
        var monitor: Thread? = null
    }

    private val _status = MutableStateFlow(ServerStatus())
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    @Volatile private var run: Run? = null

    val isRunning: Boolean get() = run != null

    /** Starts the server; a running one is stopped first. */
    @Synchronized
    fun start(config: ServerConfig = ServerConfig()) {
        if (run != null) stop()
        val queue = SampleQueue(config.queueCapacity)
        lateinit var r: Run
        val onChange = { publish(r) }
        val device = DeviceController(config, provider, log, queue, onChange)
        val clients = ClientServer(config, log, queue, device, filter, clock, onChange)
        r = Run(config, queue, device, clients, clock())
        run = r
        log.add("server starting (port ${config.port}, start ${device.tuner.summary()})")
        device.start()
        clients.start()
        r.monitor = Thread({ monitorLoop(r) }, "rtltcp-monitor").apply {
            isDaemon = true
            start()
        }
        publish(r)
    }

    /** Stops everything and joins the threads. Safe to call when not running. */
    @Synchronized
    fun stop() {
        val r = run ?: return
        run = null
        r.stopLatch.countDown()
        val clientsEnded = r.clients.stop(STOP_TIMEOUT_MS)
        val deviceEnded = r.device.stop(STOP_TIMEOUT_MS)
        r.monitor?.join(STOP_TIMEOUT_MS)
        if (!clientsEnded) log.add("some client threads did not end in time")
        if (!deviceEnded) log.add("the stick did not close in time")
        log.add("server stopped")
        synchronized(_status) {
            _status.value = buildStatus(r).copy(
                running = false,
                listening = false,
                startedAtMs = null,
                client = null,
                deviceState = DeviceState.Stopped,
                actualFrequency = null,
                actualSampleRate = null,
                actualGain = null,
            )
        }
    }

    /** USB attach, detach or permission granted: look for the stick again now. */
    fun notifyDeviceChanged() {
        run?.device?.deviceChanged()
    }

    private fun monitorLoop(r: Run) {
        val tick = maxOf(
            MIN_TICK_MS,
            minOf(
                MAX_TICK_MS,
                r.config.usbStallTimeoutMs / 4,
                r.config.usbStartTimeoutMs / 4,
                r.config.clientStallTimeoutMs / 4,
            ),
        )
        var lastPublish = 0L
        while (!r.stopLatch.await(tick, TimeUnit.MILLISECONDS)) {
            try {
                val now = System.nanoTime()
                r.device.checkStall(now)
                r.device.collectDrops()
                r.device.measureUsbRate(now)
                r.clients.tick(now)
                if (now - lastPublish >= TimeUnit.MILLISECONDS.toNanos(r.config.statusIntervalMs)) {
                    lastPublish = now
                    publish(r)
                }
            } catch (e: Exception) {
                log.add("internal error in monitor: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Built and published under one lock, so an older snapshot never replaces a newer one. */
    private fun publish(r: Run) {
        if (run !== r) return
        synchronized(_status) {
            if (run === r) _status.value = buildStatus(r)
        }
    }

    private fun buildStatus(r: Run): ServerStatus {
        val d = r.device
        val c = r.clients
        val q = r.queue
        val session = c.session?.takeIf { !it.isClosed }
        val deviceState = d.state
        return ServerStatus(
            running = true,
            startedAtMs = r.startedAtMs,
            listening = c.listening,
            port = c.port,
            bindAddress = r.config.bindAddress,
            localNetworkOnly = r.config.localNetworkOnly,
            bindError = c.bindError,
            deviceState = deviceState,
            deviceError = d.lastError,
            device = d.info,
            tuner = d.tuner,
            actualFrequency = d.actualFrequency,
            actualSampleRate = d.actualSampleRate,
            actualGain = d.actualGain,
            client = session?.let {
                ClientStatus(
                    address = it.address,
                    connectedAtMs = it.connectedAtMs,
                    streaming = it.activated && deviceState == DeviceState.Streaming,
                    bytesSent = it.bytesSent.get(),
                    samplesPerSecond = it.samplesPerSecond,
                    droppedSamples = (q.dropped - it.droppedAtStart) / 2,
                )
            },
            totalDroppedSamples = q.dropped / 2,
            queueBytes = q.size,
            queueCapacity = q.capacity,
            usbErrors = d.usbErrors.get(),
            recoveryStep = d.recoveryStep,
            recoveryExhausted = d.recoveryExhausted,
            failedRecoveries = d.failedRecoveries,
            lastReadStats = d.lastReadStats,
            usbSamplesPerSecond = if (d.isOpen) d.usbSamplesPerSecond else 0.0,
            clientsServed = c.clientsServed.get(),
            busyRejected = c.busyRejected.get(),
        )
    }

    private companion object {
        // long enough for a hanging stick: cancel timeout, lost-cancel wait and close
        const val STOP_TIMEOUT_MS = 15_000L
        const val MIN_TICK_MS = 10L
        const val MAX_TICK_MS = 100L
    }
}
