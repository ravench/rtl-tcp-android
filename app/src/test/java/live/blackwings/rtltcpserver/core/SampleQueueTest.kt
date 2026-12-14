// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class SampleQueueTest {
    private fun seq(from: Int, n: Int) = ByteArray(n) { (from + it).toByte() }

    private fun SampleQueue.readAll(): ByteArray {
        val out = ByteArray(capacity)
        val n = read(out, 0, out.size, 0)
        return out.copyOf(n)
    }

    @Test
    fun capacityIsEven() {
        assertEquals(10, SampleQueue(11).capacity)
    }

    @Test
    fun wrapAround() {
        val q = SampleQueue(10)
        q.write(seq(0, 6))
        val dst = ByteArray(4)
        assertEquals(4, q.read(dst, 0, 4, 0))
        assertArrayEquals(seq(0, 4), dst)
        q.write(seq(6, 8)) // 2 + 8 = 10, wraps
        assertArrayEquals(seq(4, 10), q.readAll())
        assertEquals(0L, q.dropped)
        assertEquals(14L, q.written)
        assertEquals(14L, q.read)
    }

    @Test
    fun dropsOldestEvenNumberOfBytes() {
        val q = SampleQueue(10)
        q.write(seq(0, 8))
        q.write(seq(8, 3)) // needs 1 more byte: drops 2 (even)
        assertEquals(2L, q.dropped)
        assertEquals(9, q.size)
        assertArrayEquals(seq(2, 9), q.readAll())
    }

    @Test
    fun dropAccountingIsExact() {
        val q = SampleQueue(16)
        var written = 0L
        var read = 0L
        val dst = ByteArray(5)
        for (i in 0 until 1000) {
            val n = 2 * (1 + i % 7)
            q.write(seq(i, n))
            written += n
            if (i % 3 == 0) read += q.read(dst, 0, dst.size, 0)
        }
        read += q.readAll().size
        assertEquals(written, q.written)
        assertEquals(written, read + q.dropped)
        assertEquals(0L, q.dropped % 2)
    }

    @Test
    fun writeLargerThanCapacityKeepsNewestBytes() {
        val q = SampleQueue(8)
        q.write(seq(0, 4))
        q.write(seq(100, 13)) // 13 > 8: skip 6 (even, rounded up from 5), keep 7, then drop the 4 queued
        assertArrayEquals(seq(106, 7), q.readAll())
        assertEquals(10L, q.dropped)
    }

    @Test
    fun keepsIqAlignment() {
        // stream of I/Q pairs: even offsets hold I (even values), odd hold Q
        val q = SampleQueue(1000)
        val pair = ByteArray(2 * 37) { if (it % 2 == 0) 0 else 1 }
        repeat(200) { q.write(pair) }
        assertTrue(q.dropped > 0)
        val out = q.readAll()
        for (i in out.indices) assertEquals("offset $i", (i % 2).toByte(), out[i])
    }

    @Test
    fun readTimesOut() {
        val q = SampleQueue(16)
        val t0 = System.nanoTime()
        assertEquals(0, q.read(ByteArray(4), 0, 4, 50))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("waited $ms ms", ms >= 45)
    }

    @Test
    fun readWakesUpOnWrite() {
        val q = SampleQueue(16)
        val t = thread {
            Thread.sleep(30)
            q.write(seq(0, 4))
        }
        val dst = ByteArray(4)
        val t0 = System.nanoTime()
        assertEquals(4, q.read(dst, 0, 4, 5_000))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000)
        t.join()
    }

    @Test
    fun clearDoesNotCountAsDropped() {
        val q = SampleQueue(16)
        q.write(seq(0, 10))
        q.clear()
        assertEquals(0, q.size)
        assertEquals(0L, q.dropped)
        q.write(seq(50, 4))
        assertArrayEquals(seq(50, 4), q.readAll())
    }

    @Test
    fun concurrentWriterAndReaderStayConsistent() {
        // the writer writes a byte counter in even sized blocks; whatever the reader gets must be
        // runs of consecutive values, with gaps only where whole even numbers of bytes were dropped
        val q = SampleQueue(4096)
        val total = 512L * 8_000
        val writer = thread {
            var counter = 0L
            val buf = ByteArray(512)
            while (counter < total) {
                for (i in buf.indices) buf[i] = (counter + i).toByte()
                q.write(buf)
                counter += buf.size
            }
        }
        var received = 0L
        var expected = -1
        val dst = ByteArray(1000)
        var pos = 0L // stream position of the next received byte, tracked through drops
        while (true) {
            val n = q.read(dst, 0, dst.size, 200)
            if (n == 0) {
                if (!writer.isAlive && q.size == 0) break
                continue
            }
            for (i in 0 until n) {
                val v = dst[i].toInt() and 0xff
                if (expected >= 0 && v != expected) {
                    // the jump is a whole number of dropped bytes: even
                    val skipped = (v - expected + 256) % 256
                    assertEquals("odd drop at $pos", 0, skipped % 2)
                }
                expected = (v + 1) and 0xff
                pos++
            }
            received += n
        }
        writer.join()
        assertEquals(total, q.written)
        assertEquals(total, received + q.dropped)
        assertEquals(received, q.read)
        assertEquals(0L, q.dropped % 2)
    }
}
