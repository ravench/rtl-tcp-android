// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Bounded byte ring between the USB reader thread (writer) and the socket writer thread
 * (reader).
 *
 * [write] never blocks: when the data does not fit, the OLDEST bytes are dropped, always an even
 * number of them so I and Q stay paired, and counted in [dropped]. [read] blocks up to a timeout.
 * Neither allocates.
 */
class SampleQueue(capacity: Int = DEFAULT_CAPACITY) {
    /** Usable size in bytes, rounded down to an even number. */
    val capacity: Int = capacity and 1.inv()

    init {
        require(this.capacity >= 2) { "capacity too small: $capacity" }
    }

    private val buf = ByteArray(this.capacity)
    private var head = 0
    private var count = 0
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()

    @Volatile var written: Long = 0; private set
    @Volatile var read: Long = 0; private set
    @Volatile var dropped: Long = 0; private set

    /** Bytes currently queued. */
    val size: Int get() = lock.withLock { count }

    /** Fill level 0..1. */
    val fill: Float get() = size.toFloat() / capacity

    fun write(src: ByteArray, off: Int = 0, len: Int = src.size) {
        if (len <= 0) return
        lock.withLock {
            var o = off
            var l = len
            written += len
            if (l > capacity) {
                // more than fits at all: everything queued goes, plus the oldest part of src
                val skip = (l - capacity + 1) and 1.inv()
                o += skip
                l -= skip
                dropped += skip
            }
            val free = capacity - count
            if (l > free) {
                var drop = (l - free + 1) and 1.inv()
                if (drop > count) drop = count
                head = (head + drop) % capacity
                count -= drop
                dropped += drop
            }
            val tail = (head + count) % capacity
            val first = minOf(l, capacity - tail)
            System.arraycopy(src, o, buf, tail, first)
            if (first < l) System.arraycopy(src, o + first, buf, 0, l - first)
            count += l
            notEmpty.signal()
        }
    }

    /**
     * Copies up to [len] bytes into [dst]. Waits up to [timeoutMs] for data; returns the number
     * of bytes copied, 0 on timeout (or interrupt, with the interrupt flag kept).
     */
    fun read(dst: ByteArray, off: Int = 0, len: Int = dst.size, timeoutMs: Long): Int {
        if (len <= 0) return 0
        lock.withLock {
            var nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (count == 0) {
                if (nanos <= 0) return 0
                try {
                    nanos = notEmpty.awaitNanos(nanos)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return 0
                }
            }
            val n = minOf(len, count)
            val first = minOf(n, capacity - head)
            System.arraycopy(buf, head, dst, off, first)
            if (first < n) System.arraycopy(buf, 0, dst, off + first, n - first)
            head = (head + n) % capacity
            count -= n
            read += n
            return n
        }
    }

    /** Counts bytes lost before they reached the queue (e.g. in the USB driver) as dropped. */
    fun countDropped(bytes: Long) {
        if (bytes <= 0) return
        lock.withLock { dropped += bytes }
    }

    /** Discards everything queued (not counted as dropped). */
    fun clear() {
        lock.withLock {
            head = 0
            count = 0
        }
    }

    companion object {
        /** 16 MiB: about 3.5 s at 2.4 MS/s. */
        const val DEFAULT_CAPACITY = 16 * 1024 * 1024
    }
}
