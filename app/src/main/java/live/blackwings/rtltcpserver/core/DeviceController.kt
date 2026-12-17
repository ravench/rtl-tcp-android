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
    private data class Flowing(val gen: Int) : Msg
    private data object Changed : Msg
    private data object Shutdown : Msg

    private class ReadJob(val gen: Int, val device: SdrDevice, val flowThreshold: Long) {
        @Volatile var cancelled = false

        /** Reader thread only. */
        var bytes = 0L
        var flowReported = false

        /** The first samples of this read have arrived (the start timeout no longer applies). */
        @Volatile var started = false
        @Volatile var lastSampleNanos = System.nanoTime()
        @Volatile var stallReported = false

        /** What readSamples returned; null while it runs. */
        @Volatile var result: Int? = null
        lateinit var thread: Thread
    }

    private val events = LinkedBlockingQueue<Msg>()
    private val machine = DeviceStateMachine(config.backoffMs, config.silentRetryMs, config.readWhileIdle)

    /**
     * Samples go into the queue only while a client streams (with readWhileIdle the read runs
     * all the time). Switched together with a queue clear under [sinkLock], which the sink also
     * holds for each whole block, so a new client's data starts at a block boundary and holds
     * nothing from before its activation. Without readWhileIdle it stays true: reading itself
     * only runs for a client.
     */
    @Volatile private var delivering = !config.readWhileIdle
    private val sinkLock = Any()

    /** Sample bytes received from USB (delivered or discarded), for the idle rate. */
    private val usbBytes = java.util.concurrent.atomic.AtomicLong()
    private var rateBytes = 0L
    private var rateNanos = System.nanoTime()

    /** Samples per second arriving from USB, measured over about a second (monitor). */
    @Volatile var usbSamplesPerSecond = 0.0
        private set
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
    @Volatile var recoveryStep = 0
        private set
    @Volatile var recoveryExhausted = false
        private set
    @Volatile var failedRecoveries = 0
        private set
    @Volatile var lastReadStats: UsbReadStats? = null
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
    val readWhileIdle: Boolean get() = config.readWhileIdle

    fun clientConnected() = events.put(Machine(DeviceEvent.ClientConnected))

    fun clientLeft() {
        if (config.readWhileIdle) {
            // the read goes on; its samples are discarded again
            synchronized(sinkLock) {
                delivering = false
                queue.clear()
            }
        }
        events.put(Machine(DeviceEvent.ClientLeft))
    }

    /**
     * readWhileIdle: a client starts streaming; from the next block on the samples go into the
     * (now empty) queue. Called on the client's writer thread.
     */
    fun beginDelivery() {
        synchronized(sinkLock) {
            queue.clear()
            delivering = true
        }
    }

    /** Monitor tick: the sample rate arriving from USB, measured over about a second. */
    fun measureUsbRate(nowNanos: Long) {
        val dt = nowNanos - rateNanos
        if (dt < 1_000_000_000L) return
        val b = usbBytes.get()
        usbSamplesPerSecond = (b - rateBytes) / 2.0 * 1e9 / dt
        rateBytes = b
        rateNanos = nowNanos
    }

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

    /** Called by the monitor: counts samples the driver dropped as dropped; USB counters. */
    fun collectDrops() {
        device?.let { collectDrops(it) }
        currentJob?.let { j -> readStats(j.device)?.let { lastReadStats = it } }
    }

    private fun readStats(d: SdrDevice): UsbReadStats? = try {
        d.readStats()
    } catch (_: Exception) {
        null
    }

    private fun collectDrops(d: SdrDevice) {
        try {
            val n = d.takeDroppedBytes()
            // samples discarded anyway while no client streams are not drops
            if (delivering) queue.countDropped(n)
        } catch (_: Exception) {
            // status only
        }
    }

    /** Called by the monitor: posts a stall once per read period. */
    fun checkStall(nowNanos: Long) {
        val j = currentJob ?: return
        if (j.cancelled || j.stallReported) return
        val timeoutMs = if (j.started) config.usbStallTimeoutMs else config.usbStartTimeoutMs
        if (nowNanos - j.lastSampleNanos > TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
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
                    is Stalled -> job?.takeIf { it.gen == msg.gen }?.let { j ->
                        usbErrors.incrementAndGet()
                        val stats = readStats(j.device)
                        stats?.let { lastReadStats = it }
                        log.add(
                            (
                                if (j.started) "no samples from the stick for ${config.usbStallTimeoutMs} ms"
                                else "no samples in the first ${config.usbStartTimeoutMs} ms of the read"
                                ) +
                                (stats?.let { " (USB: ${it.describe()})" } ?: "") + ", recovering",
                        )
                        handle(DeviceEvent.StallDetected)
                    }
                    is Flowing -> if (msg.gen == job?.gen) {
                        if (machine.silentStalls > 0) log.add("samples are flowing again")
                        handle(DeviceEvent.SamplesFlowing)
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
                    is DeviceAction.Close -> close(a.lost, a.recoveryStep)
                    is DeviceAction.Recover -> recoverInPlace(a.step)
                }
                if (follow != null) pending.add(follow)
            }
            publishState()
        }
    }

    private fun publishState() {
        state = machine.state
        lastError = machine.lastError
        recoveryStep = machine.recoveryStep
        recoveryExhausted = machine.recoveryExhausted
        failedRecoveries = machine.failedRecoveries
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

    /**
     * Starts a read. [prepare]: first re-select the USB interface, clear a halt on the bulk
     * endpoint and reset the stick's FIFO (recover step 2, instead of resetBuffer; nothing else
     * ever clears such a halt, and close and reopen do not). Falls back to step 1 once if step 2
     * fails. False only right after the in-place recovery, which has just done step 2.
     */
    private fun startReading(prepare: Boolean = true): DeviceEvent? {
        val d = device ?: return null
        val rate = tuner.sampleRate.coerceAtLeast(1)
        // samples count as flowing again after about a second's worth
        val j = ReadJob(++gen, d, flowThreshold = rate.toLong() * 2)
        val prepared = if (!prepare) 0 else deviceLock.withLock {
            val r2 = recoverQuietly(d, DeviceStateMachine.USB_STEP_INTERFACE)
            if (r2 >= 0 || r2 == RECOVER_NO_DEVICE) {
                r2
            } else {
                log.add("re-selecting the USB interface failed ($r2), clearing the endpoint only")
                recoverQuietly(d, DeviceStateMachine.USB_STEP_CLEAR)
            }
        }
        if (prepared == RECOVER_NO_DEVICE) {
            log.add("the stick is gone")
            return DeviceEvent.DeviceRemoved
        }
        if (prepared < 0) {
            // a stick whose endpoint cannot be prepared will not stream: go to the recovery
            // ladder now, do not wait for the stall timeout
            usbErrors.incrementAndGet()
            log.add("preparing the USB endpoint failed ($prepared), recovering")
            return DeviceEvent.StallDetected
        }
        queue.clear()
        // the start timeout counts from here: the stick is open, replayed and prepared
        j.lastSampleNanos = System.nanoTime()
        job = j
        currentJob = j
        lastReadFailed = false
        streamEpoch++
        // Chosen for the rate set now. A client that later changes the rate (even by more than a
        // factor of 2) keeps this size until the next read start: restarting the read for it
        // would mean a cancel, which readWhileIdle exists to avoid. Only latency/burstiness
        // differ; no samples are lost.
        val blockBytes = UsbBlockSize.forRate(rate)
        j.thread = Thread({ readLoop(j, blockBytes) }, "rtltcp-usb-reader").apply {
            isDaemon = true
            start()
        }
        return null
    }

    private fun readLoop(j: ReadJob, blockBytes: Int) {
        val r = try {
            j.device.readSamples(blockBytes) { buf, len ->
                if (!j.cancelled && len > 0) {
                    synchronized(sinkLock) {
                        if (delivering) queue.write(buf, 0, len)
                    }
                    usbBytes.addAndGet(len.toLong())
                    j.lastSampleNanos = System.nanoTime()
                    j.started = true
                    j.bytes += len
                    if (!j.flowReported && j.bytes >= j.flowThreshold) {
                        j.flowReported = true
                        events.put(Flowing(j.gen))
                    }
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
        readStats(j.device)?.let { lastReadStats = it }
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
        return DeviceEvent.ReadError
    }

    /**
     * Stops reading first, then (for a stick that delivered no samples) runs [recoveryStep],
     * then closes. The stick is marked lost before closing (so close skips the shutdown register
     * writes and does not wait on a stale async state) only when it is gone, its read ended with
     * an error or the reader hangs; a silent stick whose control transfers work is closed
     * normally, so the next open starts from a powered-down stick.
     */
    private fun close(lost: Boolean, recoveryStep: Int = 0): DeviceEvent? {
        val d = device ?: return null
        val hung = stopReading()
        val markLost = lost || hung || lastReadFailed
        deviceLock.withLock {
            if (recoveryStep > 0 && !markLost) recover(d, recoveryStep)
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
        log.add(if (markLost) "stick closed after an error" else "stick closed, reopening it")
        return null
    }

    /**
     * Stops reading, runs a recovery step that keeps the stick configured, reads again.
     * This does cancel the read, also with readWhileIdle. It is kept on purpose: the read is
     * silent, so its transfers are idle, and cancelling idle transfers has never been seen to
     * hurt; the USB host fault came from cancelling transfers in the middle of a stream.
     */
    private fun recoverInPlace(step: Int): DeviceEvent? {
        val d = device ?: return null
        val hung = stopReading()
        // a read that hung or ended with a USB error is not a silent stick: reopen it as lost
        if (hung || lastReadFailed) return DeviceEvent.ReadError
        val r = deviceLock.withLock { recover(d, step) }
        return when {
            r == RECOVER_NO_DEVICE -> {
                log.add("the stick is gone")
                DeviceEvent.DeviceRemoved
            }
            r < 0 -> DeviceEvent.RecoveryFailed
            else -> startReading(prepare = false)
        }
    }

    private fun recoverQuietly(d: SdrDevice, step: Int): Int = try {
        d.recover(step)
    } catch (_: Exception) {
        -1
    }

    /** Under [deviceLock], no read running. Returns the step's result. */
    private fun recover(d: SdrDevice, step: Int): Int {
        val what = when (step) {
            DeviceStateMachine.USB_STEP_CLEAR -> "clearing the USB endpoint and the stick's buffer"
            DeviceStateMachine.USB_STEP_INTERFACE -> "re-selecting the USB interface"
            else -> "resetting the USB device"
        }
        val which = if (machine.recoveryExhausted) {
            "recovery (all steps tried, again)"
        } else {
            "recovery ${machine.recoveryStep} of ${DeviceStateMachine.RECOVERY_STEPS}"
        }
        val r = try {
            d.recover(step)
        } catch (e: Exception) {
            log.add("$which: $what: ${e.javaClass.simpleName}: ${e.message}")
            return -1
        }
        log.add("$which: $what: " + if (r >= 0) "ok" else "failed ($r)")
        return r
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
