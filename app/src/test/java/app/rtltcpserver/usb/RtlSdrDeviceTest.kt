// SPDX-License-Identifier: GPL-2.0-or-later
package app.rtltcpserver.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RtlSdrDeviceTest {
    /** Records calls; readAsync blocks until cancelled, or (hung) until the connection closes. */
    private class FakeApi(val hangs: Boolean = false, val neverReturns: Boolean = false) : RtlSdrApi {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val readStarted = CountDownLatch(1)
        private val release = CountDownLatch(1)
        @Volatile var connectionClosed = false

        fun connectionClosed() {
            calls.add("connection.close")
            connectionClosed = true
            if (hangs && !neverReturns) release.countDown()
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
            if (!hangs) release.countDown()
            return 0
        }
        override fun markLost(handle: Long) { calls.add("markLost") }
    }

    private fun device(api: FakeApi) =
        RtlSdrDevice(api, 1L, "test", "/dev/bus/usb/001/002", api::connectionClosed, {}, cancelWaitMs = 100, releaseWaitMs = 200)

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
        val reader = thread { d.readSamples { _, len -> got += len } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        d.cancelRead()
        reader.join(2_000)
        d.close()
        assertEquals(RtlSdrDevice.BUF_LEN, got)
        assertEquals(listOf("readAsync", "cancel", "readAsync returned", "close", "connection.close"), api.calls)
    }

    @Test
    fun closeWhileReadingCancelsFirstAndWaits() {
        val api = FakeApi()
        val d = device(api)
        val reader = thread { d.readSamples { _, _ -> } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        d.close()
        reader.join(2_000)
        assertEquals(listOf("readAsync", "cancel", "readAsync returned", "close", "connection.close"), api.calls)
    }

    @Test
    fun hungReadIsFreedByClosingTheConnectionFirst() {
        val api = FakeApi(hangs = true)
        val d = device(api)
        val reader = thread { d.readSamples { _, _ -> } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        d.markLost()
        d.cancelRead()
        d.close()
        reader.join(2_000)
        val calls = api.calls.toList()
        assertTrue(calls.toString(), calls.indexOf("connection.close") < calls.indexOf("readAsync returned"))
        assertTrue(calls.toString(), calls.indexOf("readAsync returned") < calls.indexOf("close"))
        assertEquals(1, calls.count { it == "connection.close" })
    }

    @Test
    fun readThatNeverReturnsLeaksTheHandle() {
        val api = FakeApi(hangs = true, neverReturns = true)
        val d = device(api)
        val reader = thread(isDaemon = true) { d.readSamples { _, _ -> } }
        assertTrue(api.readStarted.await(2, TimeUnit.SECONDS))
        d.close()
        assertFalse("native close must not run under a live read", api.calls.contains("close"))
        assertTrue(api.connectionClosed)
        assertTrue(reader.isAlive)
    }

    @Test
    fun callsAfterCloseFail() {
        val api = FakeApi()
        val d = device(api)
        d.close()
        d.close() // idempotent
        assertEquals(RtlSdrDevice.CLOSED, d.command(1, 100_000_000))
        assertEquals(RtlSdrDevice.CLOSED, d.readSamples { _, _ -> })
        d.cancelRead()
        d.markLost()
        assertEquals(listOf("close", "connection.close"), api.calls)
    }
}
