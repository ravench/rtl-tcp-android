// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RtlSdrDeviceTest {
    /**
     * Records calls. readAsync blocks until cancelled; with [hangs] only a cancel after markLost
     * ends it (like a stick that ignores the normal cancel); with [neverReturns] nothing does.
     */
    private class FakeApi(val hangs: Boolean = false, val neverReturns: Boolean = false) : RtlSdrApi {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val readStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var lost = false
        @Volatile var connectionClosed = false

        fun connectionClosed() {
            calls.add("connection.close")
            connectionClosed = true
        }

        override fun close(handle: Long) { calls.add("close") }
        override fun tunerType(handle: Long) = 5
        override fun tunerGains(handle: Long) = intArrayOf(0, 9, 14)
        override fun command(handle: Long, code: Int, value: Int): Int { calls.add("command"); return 0 }
        override fun sampleRate(handle: Long) = 0
        override fun centerFreq(handle: Long) = 0L
        override fun tunerGain(handle: Long) = 0
        override fun resetBuffer(handle: Long) = 0
        override fun readAsync(handle: Long, sink: SampleSink, bufNum: Int, bufLen: Int): Int {
            calls.add("readAsync")
            readStarted.countDown()
            sink.onSamples(ByteArray(bufLen), bufLen)
            release.await()
            calls.add("readAsync returned")
            return 0
        }
        override fun cancelAsync(handle: Long): Int {
            calls.add("cancel")
            if (!neverReturns && (!hangs || lost)) release.countDown()
            return 0
        }
        override fun markLost(handle: Long) {
            calls.add("markLost")
            lost = true
        }
        override fun takeDroppedBytes(handle: Long) = 4096L
        override fun recover(handle: Long, step: Int): Int { calls.add("recover $step"); return 0 }
        override fun readStats(handle: Long) = longArrayOf(3, 1, 196608, 0, 0, 0, 0)
    }

    private fun device(api: FakeApi) =
        RtlSdrDevice(api, 1L, "test", "/dev/bus/usb/001/002", api::connectionClosed, {}, cancelWaitMs = 100, lostWaitMs = 200)

    @Test
    fun reportsTunerAndGains() {
        val d = device(FakeApi())
        assertEquals(5, d.tunerType)
        assertEquals(listOf(0, 9, 14), d.gains)
    }

    @Test
    fun normalCloseOrder() {
        val api = FakeApi()
        val d = device(api)
        var got = 0
        val reader = thread { d.readSamples(65_536) { _, len -> got += len } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        d.cancelRead()
        reader.join(2_000)
        d.close()
        assertEquals(65_536, got)
        assertEquals(listOf("readAsync", "cancel", "readAsync returned", "close", "connection.close"), api.calls)
    }

    @Test
    fun closeWhileReadingCancelsFirstAndWaits() {
        val api = FakeApi()
        val d = device(api)
        val reader = thread { d.readSamples(65_536) { _, _ -> } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        d.close()
        reader.join(2_000)
        assertEquals(listOf("readAsync", "cancel", "readAsync returned", "close", "connection.close"), api.calls)
    }

    @Test
    fun hungReadIsMarkedLostAndClosedOnlyAfterItReturned() {
        val api = FakeApi(hangs = true)
        val d = device(api)
        val reader = thread { d.readSamples(65_536) { _, _ -> } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        d.cancelRead() // ignored by the hanging stick
        d.close()
        reader.join(2_000)
        val calls = api.calls.toList()
        assertTrue(calls.toString(), calls.indexOf("markLost") < calls.indexOf("readAsync returned"))
        assertTrue(calls.toString(), calls.indexOf("readAsync returned") < calls.indexOf("close"))
        assertTrue(calls.toString(), calls.indexOf("close") < calls.indexOf("connection.close"))
    }

    @Test
    fun readThatNeverReturnsLeaksHandleAndConnection() {
        val api = FakeApi(hangs = true, neverReturns = true)
        val d = device(api)
        val reader = thread(isDaemon = true) { d.readSamples(65_536) { _, _ -> } }
        try {
            assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
            d.close()
            assertFalse("native close must not run under a live read", api.calls.contains("close"))
            assertFalse("the connection must stay open while libusb may use it", api.connectionClosed)
            assertTrue(api.calls.contains("markLost"))
            assertTrue(reader.isAlive)
        } finally {
            api.release.countDown()
            reader.join(2_000)
        }
    }

    @Test
    fun recoverIsRefusedWhileReadingAndPassedOnOtherwise() {
        val api = FakeApi()
        val d = device(api)
        val reader = thread { d.readSamples(65_536) { _, _ -> } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        assertEquals(RtlSdrDevice.READING, d.recover(1))
        d.cancelRead()
        reader.join(2_000)
        assertEquals(0, d.recover(2))
        assertTrue(api.calls.contains("recover 2"))
        assertFalse(api.calls.contains("recover 1"))
    }

    @Test
    fun readStatsAreMapped() {
        val s = device(FakeApi()).readStats()!!
        assertEquals(3L, s.completed)
        assertEquals(1L, s.zeroLength)
        assertEquals(196_608L, s.bytes)
        assertTrue(s.describe().startsWith("3 transfers completed, 1 empty, 196608 bytes"))
    }

    @Test
    fun droppedBytesAreReportedUntilClosed() {
        val d = device(FakeApi())
        assertEquals(4096L, d.takeDroppedBytes())
        d.close()
        assertEquals(0L, d.takeDroppedBytes())
    }

    @Test
    fun callsAfterCloseFail() {
        val api = FakeApi()
        val d = device(api)
        d.close()
        d.close() // idempotent
        assertEquals(RtlSdrDevice.CLOSED, d.command(1, 100_000_000))
        assertEquals(RtlSdrDevice.CLOSED, d.readSamples(65_536) { _, _ -> })
        assertEquals(RtlSdrDevice.CLOSED, d.recover(1))
        assertEquals(null, d.readStats())
        d.cancelRead()
        d.markLost()
        assertEquals(listOf("close", "connection.close"), api.calls)
    }
}
