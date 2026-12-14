// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Owns the stick for one server run: a control thread drives [DeviceStateMachine] (open, replay,
 * start/stop reading, close, retry), a reader thread per streaming period blocks in
 * [SdrDevice.readSamples] and fills the [SampleQueue]. Client commands are applied from the
 * client's command thread through [applyCommand].
 *
 * Locking: [deviceLock] guards [device] for commands, replay, reset and close; reading runs
 * outside it (the native API allows commands during a read). Close always stops the reader
 * first.
 */
internal class DeviceController(
    private val config: ServerConfig,
    private val provider: DeviceProvider,
    private val log: EventLog,
    private val queue: SampleQueue,
    private val onChange: () -> Unit,
) {
    private sealed interface Msg
    private data class Machine(val event: DeviceEvent) : Msg
    private data class ReadEnded(val gen: Int, val result: Int) : Msg
    private data class Stalled(val gen: Int) : Msg
    private data object Changed : Msg
    private data object Shutdown : Msg

    private class ReadJob(val gen: Int, val device: SdrDevice) {
        @Volatile var cancelled = false
        @Volatile var lastSampleNanos = System.nanoTime()
        @Volatile var stallReported = false

        /** What readSamples returned; null while it runs. */
        @Volatile var result: Int? = null
        lateinit var thread: Thread
    }

    private val events = LinkedBlockingQueue<Msg>()
    private val machine = DeviceStateMachine(config.backoffMs)
    private val deviceLock = ReentrantLock()

    /** Written by the control thread under [deviceLock]. */
    @Volatile private var device: SdrDevice? = null

    /** Control thread only. */
    private var job: ReadJob? = null
    private var gen = 0
    private var lastOpenProblem: String? = null

    /** The last read ended with an error: mark the stick lost before closing it. */
    private var lastReadFailed = false

    /** For the monitor's stall check. */
    @Volatile private var currentJob: ReadJob? = null

    private val tunerLock = Any()
    @Volatile var tuner: TunerState =
        TunerState.initial(config.startFrequency, config.startSampleRate, config.startGain)
        private set

    private val infoLock = Object()
    @Volatile var info: DeviceInfo? = null
        private set

    @Volatile var state: DeviceState = DeviceState.Stopped
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var actualFrequency: Long? = null
        private set
    @Volatile var actualSampleRate: Int? = null
        private set
    @Volatile var actualGain: Int? = null
        private set

    val usbErrors = AtomicInteger()

    /**
     * Incremented each time reading starts, after the stale samples were cleared. A writer
     * that remembered the value before asking for samples knows that queue data is fresh once
     * it has changed.
     */
    @Volatile var streamEpoch = 0
        private set
    val isOpen: Boolean get() = device != null

    private var thread: Thread? = null

    fun start() {
        events.put(Machine(DeviceEvent.Start))
        thread = Thread({ loop() }, "rtltcp-device").apply {
            isDaemon = true
            start()
        }
    }

    /** Closes the stick and ends the control thread. Returns false if it did not end in time. */
    fun stop(timeoutMs: Long): Boolean {
        events.put(Shutdown)
        val t = thread ?: return true
        t.join(timeoutMs)
        return !t.isAlive
    }

    fun deviceChanged() = events.put(Changed)
    fun clientConnected() = events.put(Machine(DeviceEvent.ClientConnected))
    fun clientLeft() = events.put(Machine(DeviceEvent.ClientLeft))

    /** Waits until the stick's type is known (from any earlier open); null after [timeoutMs]. */
    fun awaitInfo(timeoutMs: Long, abort: () -> Boolean): DeviceInfo? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(infoLock) {
            while (true) {
                info?.let { return it }
                if (abort()) return null
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) return null
                infoLock.wait(minOf(left, 50L))
            }
        }
    }

    /** Called by the monitor: counts samples the driver dropped as dropped. */
    fun collectDrops() {
        device?.let { collectDrops(it) }
    }

    private fun collectDrops(d: SdrDevice) {
        try {
            queue.countDropped(d.takeDroppedBytes())
        } catch (_: Exception) {
            // status only
        }
    }

    /** Called by the monitor: posts a stall once per read period. */
    fun checkStall(nowNanos: Long) {
        val j = currentJob ?: return
        if (j.cancelled || j.stallReported) return
        if (nowNanos - j.lastSampleNanos > TimeUnit.MILLISECONDS.toNanos(config.usbStallTimeoutMs)) {
            j.stallReported = true
            events.put(Stalled(j.gen))
        }
    }

    /**
     * Records [cmd] in the tuner state and applies it to the stick if it is open. Called on a
     * client's command thread; may block while the stick executes it, never blocks the samples.
     */
    fun applyCommand(cmd: Command) {
        val desc = cmd.describe()
        if (cmd.known == null) {
            log.add("ignored $desc")
            return
        }
        synchronized(tunerLock) { tuner = tuner.apply(cmd) }
        onChange()
        val t0 = System.nanoTime()
        val result: Int? = deviceLock.withLock {
            val d = device ?: return@withLock null
            val r = try {
                d.command(cmd.code, cmd.value)
            } catch (e: Exception) {
                log.add("$desc: ${e.javaClass.simpleName}: ${e.message}")
                -1
            }
            readBack(d)
            r
        }
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        val took = if (ms >= SLOW_COMMAND_MS) " (took $ms ms)" else ""
        when {
            result == null -> log.add("$desc (stick not open, applied when it is back)")
            result >= 0 -> log.add("$desc: ok$took")
            else -> log.add("$desc: failed ($result)$took")
        }
        onChange()
    }

    // ---- control thread ----

    private fun loop() {
        while (true) {
            val msg: Msg? = try {
                val at = machine.retryAtMs
                if (at == null) {
                    events.take()
                } else {
                    val wait = at - nowMs()
                    if (wait <= 0) null else events.poll(wait, TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                Shutdown
            }
            try {
                when (msg) {
                    null -> handle(DeviceEvent.RetryDue)
                    Shutdown -> {
                        handle(DeviceEvent.Stop)
                        return
                    }
                    is Machine -> handle(msg.event)
                    is ReadEnded -> if (msg.gen == job?.gen) {
                        usbErrors.incrementAndGet()
                        log.add(
                            if (msg.result < 0) "USB read error (${msg.result}), reopening the stick"
                            else "USB read ended unexpectedly, reopening the stick",
                        )
                        handle(DeviceEvent.ReadError)
                    }
                    is Stalled -> if (msg.gen == job?.gen) {
                        usbErrors.incrementAndGet()
                        log.add("no samples from the stick for ${config.usbStallTimeoutMs} ms, reopening it")
                        handle(DeviceEvent.StallDetected)
                    }
                    Changed -> onDeviceChanged()
                }
            } catch (e: Exception) {
                // never let a bug or a misbehaving driver kill the control thread
                log.add("internal error in device control: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun onDeviceChanged() {
        val d = device
        if (d != null) {
            val present = try {
                provider.isPresent(d)
            } catch (_: Exception) {
                true
            }
            if (!present) {
                log.add("stick removed")
                handle(DeviceEvent.DeviceRemoved)
            }
        } else {
            handle(DeviceEvent.DeviceChanged)
        }
    }

    private fun handle(first: DeviceEvent) {
        val pending = ArrayDeque<DeviceEvent>()
        pending.add(first)
        while (pending.isNotEmpty()) {
            val e = pending.removeFirst()
            val actions = machine.handle(e, nowMs())
            publishState()
            for (a in actions) {
                val follow = when (a) {
                    DeviceAction.Open -> open()
                    DeviceAction.StartReading -> startReading()
                    DeviceAction.StopReading -> stopForClient()
                    is DeviceAction.Close -> close(a.lost)
                }
                if (follow != null) pending.add(follow)
            }
            publishState()
        }
    }

    private fun publishState() {
        state = machine.state
        lastError = machine.lastError
        onChange()
    }

    private fun open(): DeviceEvent {
        val result = try {
            provider.open()
        } catch (e: Exception) {
            OpenResult.Failed("${e.javaClass.simpleName}: ${e.message}")
        }
        return when (result) {
            is OpenResult.Opened -> opened(result.device)
            OpenResult.NoDevice -> {
                openProblem("no RTL-SDR stick found, waiting for one")
                DeviceEvent.OpenNoDevice
            }
            OpenResult.NoPermission -> {
                openProblem("no permission to use the stick, waiting for it")
                DeviceEvent.OpenNoPermission
            }
            is OpenResult.Failed -> {
                openProblem("cannot open the stick: ${result.message}")
                DeviceEvent.OpenFailed(result.message)
            }
        }
    }

    /** Logs an open problem once, not on every retry. */
    private fun openProblem(message: String) {
        if (message != lastOpenProblem) log.add(message)
        lastOpenProblem = message
    }

    private fun opened(d: SdrDevice): DeviceEvent {
        val newInfo = try {
            DeviceInfo(d.name, d.tunerType, d.gains.toList())
        } catch (e: Exception) {
            val msg = "stick did not report its tuner: ${e.message}"
            openProblem(msg)
            closeQuietly(d)
            return DeviceEvent.OpenFailed(msg)
        }
        lastOpenProblem = null
        log.add("stick opened: ${newInfo.name}, tuner ${newInfo.tunerName}, ${newInfo.gainCount} gain steps")
        deviceLock.withLock {
            device = d
            replay(d)
            readBack(d)
        }
        synchronized(infoLock) {
            info = newInfo
            infoLock.notifyAll()
        }
        return DeviceEvent.OpenOk
    }

    /** Under [deviceLock]: the snapshot is taken inside the lock so no command is lost. */
    private fun replay(d: SdrDevice) {
        val snapshot = tuner
        var failed = 0
        for (c in snapshot.replayCommands()) {
            val r = try {
                d.command(c.code, c.value)
            } catch (_: Exception) {
                -1
            }
            if (r < 0) {
                failed++
                log.add("restoring ${c.describe()} failed ($r)")
            }
        }
        log.add("settings restored: ${snapshot.summary()}" + if (failed > 0) " ($failed failed)" else "")
    }

    private fun readBack(d: SdrDevice) {
        try {
            actualSampleRate = d.sampleRate()
            actualFrequency = d.centerFreq()
            actualGain = d.tunerGain()
        } catch (_: Exception) {
            // status only
        }
    }

    private fun startReading(): DeviceEvent? {
        val d = device ?: return null
        val j = ReadJob(++gen, d)
        deviceLock.withLock {
            val r = try {
                d.resetBuffer()
            } catch (_: Exception) {
                -1
            }
            if (r < 0) log.add("resetting the USB buffer failed ($r)")
        }
        queue.clear()
        j.lastSampleNanos = System.nanoTime()
        job = j
        currentJob = j
        lastReadFailed = false
        streamEpoch++
        j.thread = Thread({ readLoop(j) }, "rtltcp-usb-reader").apply {
            isDaemon = true
            start()
        }
        return null
    }

    private fun readLoop(j: ReadJob) {
        val r = try {
            j.device.readSamples { buf, len ->
                if (!j.cancelled && len > 0) {
                    queue.write(buf, 0, len)
                    j.lastSampleNanos = System.nanoTime()
                }
            }
        } catch (e: Exception) {
            if (!j.cancelled) log.add("USB read failed: ${e.javaClass.simpleName}: ${e.message}")
            -1
        }
        j.result = r
        if (!j.cancelled) events.put(ReadEnded(j.gen, r))
    }

    /**
     * Cancels the current read and waits for the reader to return, holding [deviceLock] all the
     * time so no command is inside a control transfer (where libusb may run sample callbacks on
     * the command thread) while the read is torn down. The reader's sink never takes the lock.
     * The cancel is repeated because a cancel that arrives before the read has really started
     * is lost by librtlsdr. Only if the reader has not returned after [ServerConfig.usbCancelTimeoutMs]
     * is the stick marked lost, cancelled again and waited for once more.
     * Afterwards the queue is cleared: what is left in it belongs to the old read.
     * Returns true if the reader still hangs (it is then abandoned).
     */
    private fun stopReading(): Boolean {
        val j = job ?: return false
        job = null
        currentJob = null
        j.cancelled = true
        val returned = deviceLock.withLock {
            cancelAndJoin(j, config.usbCancelTimeoutMs) || run {
                log.add("USB read did not stop within ${config.usbCancelTimeoutMs} ms, marking the stick lost")
                try {
                    j.device.markLost()
                } catch (_: Exception) {
                    // cancel anyway
                }
                cancelAndJoin(j, config.usbCancelTimeoutMs * 2)
            }
        }
        collectDrops(j.device)
        queue.clear()
        if (!returned) {
            log.add("USB read still has not returned, abandoning it")
            return true
        }
        lastReadFailed = (j.result ?: 0) < 0
        return false
    }

    private fun cancelAndJoin(j: ReadJob, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            if (!j.thread.isAlive) return true
            try {
                j.device.cancelRead()
            } catch (_: Exception) {
                // keep waiting
            }
            j.thread.join(CANCEL_RETRY_MS)
            if (!j.thread.isAlive) return true
            if (System.nanoTime() >= deadline) return false
        }
    }

    /** Client left: stop reading. A reader that hangs makes the stick count as failed. */
    private fun stopForClient(): DeviceEvent? {
        if (!stopReading()) return null
        usbErrors.incrementAndGet()
        return DeviceEvent.StallDetected
    }

    /**
     * Stops reading first, then closes. The stick is marked lost before closing (so close skips
     * register writes and does not wait on a stale async state) when it is known to be gone,
     * its read ended with an error or the reader hangs.
     */
    private fun close(lost: Boolean): DeviceEvent? {
        val d = device ?: return null
        val hung = stopReading()
        val markLost = lost || hung || lastReadFailed
        deviceLock.withLock {
            if (markLost) {
                try {
                    d.markLost()
                } catch (_: Exception) {
                    // closing anyway
                }
            }
            collectDrops(d)
            closeQuietly(d)
            device = null
        }
        lastReadFailed = false
        actualFrequency = null
        actualSampleRate = null
        actualGain = null
        log.add(if (markLost) "stick closed after an error" else "stick closed")
        return null
    }

    private fun closeQuietly(d: SdrDevice) {
        try {
            d.close()
        } catch (e: Exception) {
            log.add("closing the stick failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun nowMs() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    private companion object {
        const val SLOW_COMMAND_MS = 500L
        const val CANCEL_RETRY_MS = 50L
    }
}
