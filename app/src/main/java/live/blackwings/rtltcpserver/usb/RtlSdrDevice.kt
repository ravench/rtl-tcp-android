// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.usb

import live.blackwings.rtltcpserver.core.SdrDevice
import live.blackwings.rtltcpserver.core.UsbReadStats
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** The operations of [RtlSdrNative], behind an interface so the closing logic is testable. */
internal interface RtlSdrApi {
    fun close(handle: Long)
    fun tunerType(handle: Long): Int
    fun tunerGains(handle: Long): IntArray
    fun command(handle: Long, code: Int, value: Int): Int
    fun sampleRate(handle: Long): Int
    fun centerFreq(handle: Long): Long
    fun tunerGain(handle: Long): Int
    fun resetBuffer(handle: Long): Int
    fun readAsync(handle: Long, sink: SampleSink, bufNum: Int, bufLen: Int): Int
    fun cancelAsync(handle: Long): Int
    fun markLost(handle: Long)
    fun takeDroppedBytes(handle: Long): Long
    fun recover(handle: Long, step: Int): Int
    fun readStats(handle: Long): LongArray
}

internal object NativeRtlSdrApi : RtlSdrApi {
    override fun close(handle: Long) = RtlSdrNative.close(handle)
    override fun tunerType(handle: Long) = RtlSdrNative.tunerType(handle)
    override fun tunerGains(handle: Long): IntArray = RtlSdrNative.tunerGains(handle)
    override fun command(handle: Long, code: Int, value: Int) = RtlSdrNative.command(handle, code, value)
    override fun sampleRate(handle: Long) = RtlSdrNative.sampleRate(handle)
    override fun centerFreq(handle: Long) = RtlSdrNative.centerFreq(handle)
    override fun tunerGain(handle: Long) = RtlSdrNative.tunerGain(handle)
    override fun resetBuffer(handle: Long) = RtlSdrNative.resetBuffer(handle)
    override fun readAsync(handle: Long, sink: SampleSink, bufNum: Int, bufLen: Int) =
        RtlSdrNative.readAsync(handle, sink, bufNum, bufLen)
    override fun cancelAsync(handle: Long) = RtlSdrNative.cancelAsync(handle)
    override fun markLost(handle: Long) = RtlSdrNative.markLost(handle)
    override fun takeDroppedBytes(handle: Long) = RtlSdrNative.takeDroppedBytes(handle)
    override fun recover(handle: Long, step: Int) = RtlSdrNative.recover(handle, step)
    override fun readStats(handle: Long): LongArray = RtlSdrNative.readStats(handle)
}

/**
 * One opened stick: a native handle plus the USB connection whose file descriptor it uses.
 *
 * No native call races with [close]: every call holds the read lock and fails once closed;
 * [close] takes the write lock. A running [readSamples] is counted and [close] frees nothing
 * while it runs:
 * - normal: (cancelled by the engine) the read returns, native close, then the USB connection;
 * - read still running at close: cancel and wait; if that does not help, mark lost, cancel
 *   again and wait longer than the native code's own bound;
 * - the read never returns: both the native handle and the USB connection are leaked (and
 *   logged). Closing the connection under a running libusb would not wake it (Linux does not
 *   wake a poller on close) and its fd number could be reused by another socket or the
 *   re-plugged stick while libusb still issues ioctls on it.
 */
class RtlSdrDevice internal constructor(
    private val api: RtlSdrApi,
    private val handle: Long,
    override val name: String,
    /** UsbDevice.getDeviceName(), e.g. /dev/bus/usb/001/004; for presence checks. */
    val usbDeviceName: String,
    private val closeConnection: () -> Unit,
    private val log: (String) -> Unit,
    private val cancelWaitMs: Long = 1_000,
    private val lostWaitMs: Long = 5_000,
) : SdrDevice {
    private val lock = ReentrantReadWriteLock()
    private var closed = false // guarded by lock
    private val readerMonitor = Object()
    private var readers = 0 // guarded by readerMonitor

    override val tunerType: Int = api.tunerType(handle)
    override val gains: List<Int> = api.tunerGains(handle).toList()

    private inline fun <T> guarded(fallback: T, block: () -> T): T =
        lock.read { if (closed) fallback else block() }

    override fun command(code: Int, value: Int): Int = guarded(CLOSED) { api.command(handle, code, value) }
    override fun sampleRate(): Int = guarded(0) { api.sampleRate(handle) }
    override fun centerFreq(): Long = guarded(0L) { api.centerFreq(handle) }
    override fun tunerGain(): Int = guarded(0) { api.tunerGain(handle) }
    override fun resetBuffer(): Int = guarded(CLOSED) { api.resetBuffer(handle) }
    override fun cancelRead() = guarded(Unit) { api.cancelAsync(handle); Unit }
    override fun markLost() = guarded(Unit) { api.markLost(handle) }
    override fun takeDroppedBytes(): Long = guarded(0L) { api.takeDroppedBytes(handle) }
    override fun readStats(): UsbReadStats? = guarded(null) { UsbReadStats.of(api.readStats(handle)) }

    /** Refused while a read runs (the native recovery needs the endpoint to itself). */
    override fun recover(step: Int): Int = guarded(CLOSED) {
        if (!awaitReaders(0)) READING else api.recover(handle, step)
    }

    override fun readSamples(blockBytes: Int, sink: (ByteArray, Int) -> Unit): Int {
        lock.read {
            if (closed) return CLOSED
            synchronized(readerMonitor) { readers++ }
        }
        try {
            return api.readAsync(handle, Sink(sink), BUF_NUM, blockBytes)
        } finally {
            synchronized(readerMonitor) {
                readers--
                readerMonitor.notifyAll()
            }
        }
    }

    override fun close() {
        lock.write {
            if (closed) return
            closed = true
        }
        // from here on no other native call starts; only a running read may remain
        if (!awaitReaders(0)) {
            api.cancelAsync(handle)
            if (!awaitReaders(cancelWaitMs)) {
                log("USB read still running at close: marking the stick lost")
                api.markLost(handle)
                api.cancelAsync(handle)
                if (!awaitReaders(lostWaitMs)) {
                    log("USB read never returned: native stick handle and USB connection leaked")
                    return
                }
            }
        }
        api.close(handle)
        closeConnectionQuietly()
    }

    /** True once no read is running; waits up to [timeoutMs]. */
    private fun awaitReaders(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(readerMonitor) {
            while (readers > 0) {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) return false
                readerMonitor.wait(left)
            }
            return true
        }
    }

    private fun closeConnectionQuietly() {
        try {
            closeConnection()
        } catch (e: Exception) {
            log("closing the USB connection failed: ${e.message}")
        }
    }

    /** A named class (not a lambda) so the JNI method lookup of onSamples is plain. */
    private class Sink(private val target: (ByteArray, Int) -> Unit) : SampleSink {
        override fun onSamples(data: ByteArray, length: Int) = target(data, length)
    }

    companion object {
        /** librtlsdr's default number of USB transfers. */
        const val BUF_NUM = 15


        /** Returned by calls on a closed device. */
        const val CLOSED = -1001

        /** Returned by [recover] while a read runs. */
        const val READING = -1002
    }
}
