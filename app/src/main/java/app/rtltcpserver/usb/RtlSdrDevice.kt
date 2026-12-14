// SPDX-License-Identifier: GPL-2.0-or-later
package app.rtltcpserver.usb

import app.rtltcpserver.core.SdrDevice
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
}

/**
 * One opened stick: a native handle plus the USB connection whose file descriptor it uses.
 *
 * No native call races with [close]: every call holds the read lock and fails once closed;
 * [close] takes the write lock. A running [readSamples] is counted and [close] frees the native
 * handle only after it has returned:
 * - normal: cancel, the read returns, native close, then the USB connection;
 * - hung stick: mark lost, cancel, close the USB connection first (the kernel then fails the
 *   pending transfers so the read returns), wait again, then native close;
 * - the read never returns: the native handle is leaked (and logged) rather than freed while
 *   it is still in use.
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
    private val releaseWaitMs: Long = 3_000,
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

    override fun readSamples(sink: (ByteArray, Int) -> Unit): Int {
        lock.read {
            if (closed) return CLOSED
            synchronized(readerMonitor) { readers++ }
        }
        try {
            return api.readAsync(handle, Sink(sink), BUF_NUM, BUF_LEN)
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
        var connectionClosed = false
        if (!awaitReaders(0)) {
            api.cancelAsync(handle)
            if (!awaitReaders(cancelWaitMs)) {
                log("USB read still running at close: closing the USB connection under it")
                api.markLost(handle)
                api.cancelAsync(handle)
                closeConnectionQuietly()
                connectionClosed = true
                if (!awaitReaders(releaseWaitMs)) {
                    log("USB read never returned: native stick handle leaked")
                    return
                }
            }
        }
        api.close(handle)
        if (!connectionClosed) closeConnectionQuietly()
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

        /** 64 KiB per transfer: about 0.14 s at 240 kS/s, 14 ms at 2.4 MS/s. */
        const val BUF_LEN = 65_536

        /** Returned by calls on a closed device. */
        const val CLOSED = -1001
    }
}
