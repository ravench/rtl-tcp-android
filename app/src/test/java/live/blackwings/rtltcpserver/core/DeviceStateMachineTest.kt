// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import live.blackwings.rtltcpserver.core.DeviceAction.Close
import live.blackwings.rtltcpserver.core.DeviceAction.Open
import live.blackwings.rtltcpserver.core.DeviceAction.StartReading
import live.blackwings.rtltcpserver.core.DeviceAction.StopReading
import live.blackwings.rtltcpserver.core.DeviceEvent.ClientConnected
import live.blackwings.rtltcpserver.core.DeviceEvent.ClientLeft
import live.blackwings.rtltcpserver.core.DeviceEvent.DeviceChanged
import live.blackwings.rtltcpserver.core.DeviceEvent.DeviceRemoved
import live.blackwings.rtltcpserver.core.DeviceEvent.OpenFailed
import live.blackwings.rtltcpserver.core.DeviceEvent.OpenNoDevice
import live.blackwings.rtltcpserver.core.DeviceEvent.OpenNoPermission
import live.blackwings.rtltcpserver.core.DeviceEvent.OpenOk
import live.blackwings.rtltcpserver.core.DeviceEvent.ReadError
import live.blackwings.rtltcpserver.core.DeviceEvent.RetryDue
import live.blackwings.rtltcpserver.core.DeviceEvent.StallDetected
import live.blackwings.rtltcpserver.core.DeviceEvent.Start
import live.blackwings.rtltcpserver.core.DeviceEvent.Stop
import live.blackwings.rtltcpserver.core.DeviceState.Absent
import live.blackwings.rtltcpserver.core.DeviceState.Failed
import live.blackwings.rtltcpserver.core.DeviceState.NeedPermission
import live.blackwings.rtltcpserver.core.DeviceState.Opening
import live.blackwings.rtltcpserver.core.DeviceState.Ready
import live.blackwings.rtltcpserver.core.DeviceState.Stopped
import live.blackwings.rtltcpserver.core.DeviceState.Streaming
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceStateMachineTest {
    private val m = DeviceStateMachine()
    private var now = 1_000L

    private fun on(e: DeviceEvent) = m.handle(e, now)

    @Test
    fun startOpensAndClientStartsReading() {
        assertEquals(listOf(Open), on(Start))
        assertEquals(Opening, m.state)
        assertEquals(emptyList<DeviceAction>(), on(OpenOk))
        assertEquals(Ready, m.state)
        assertEquals(listOf(StartReading), on(ClientConnected))
        assertEquals(Streaming, m.state)
        assertEquals(listOf(StopReading), on(ClientLeft))
        assertEquals(Ready, m.state)
    }

    @Test
    fun clientWaitingWhileOpeningStreamsAfterOpen() {
        on(Start)
        assertEquals(emptyList<DeviceAction>(), on(ClientConnected))
        assertEquals(listOf(StartReading), on(OpenOk))
        assertEquals(Streaming, m.state)
    }

    @Test
    fun backoffGrowsToCapAndResetsAfterSuccess() {
        on(Start)
        val delays = mutableListOf<Long>()
        repeat(6) {
            on(OpenNoDevice)
            assertEquals(Absent, m.state)
            val at = m.retryAtMs!!
            delays.add(at - now)
            // not due yet: nothing happens
            now = at - 1
            assertEquals(emptyList<DeviceAction>(), on(RetryDue))
            now = at
            assertEquals(listOf(Open), on(RetryDue))
        }
        assertEquals(listOf(500L, 1_000L, 2_000L, 5_000L, 5_000L, 5_000L), delays)
        on(OpenOk)
        assertEquals(0, m.failures)
        on(ReadError)
        assertEquals(500L, m.retryAtMs!! - now)
    }

    @Test
    fun attachCutsBackoffShort() {
        on(Start)
        on(OpenNoDevice)
        on(RetryDue) // not due
        assertEquals(Absent, m.state)
        assertEquals(listOf(Open), on(DeviceChanged))
        assertEquals(Opening, m.state)
        assertNull(m.retryAtMs)
    }

    @Test
    fun noPermissionWaitsForEventWithoutRetryTimer() {
        on(Start)
        on(OpenNoPermission)
        assertEquals(NeedPermission, m.state)
        assertNull(m.retryAtMs)
        assertEquals(listOf(Open), on(DeviceChanged))
    }

    @Test
    fun openFailureRetries() {
        on(Start)
        on(OpenFailed("busy"))
        assertEquals(Failed, m.state)
        assertEquals("busy", m.lastError)
        assertEquals(500L, m.retryAtMs!! - now)
    }

    @Test
    fun changeDuringOpenRetriesAtOnceIfOpenFails() {
        on(Start)
        on(DeviceChanged) // while opening
        assertEquals(listOf(Open), on(OpenNoDevice))
        assertEquals(Opening, m.state)
        // only once
        on(OpenNoDevice)
        assertEquals(Absent, m.state)
    }

    @Test
    fun readErrorWhileStreamingClosesAndReopensThenResumesStreaming() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        assertEquals(listOf(Close(lost = true)), on(ReadError))
        assertEquals(Failed, m.state)
        now = m.retryAtMs!!
        assertEquals(listOf(Open), on(RetryDue))
        assertEquals(listOf(StartReading), on(OpenOk))
        assertEquals(Streaming, m.state)
    }

    @Test
    fun stallIsHandledLikeReadError() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        assertEquals(listOf(Close(lost = true)), on(StallDetected))
        assertEquals("USB stalled", m.lastError)
    }

    @Test
    fun clientLeavingDuringOutageDoesNotStartReadingLater() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        on(ReadError)
        on(ClientLeft)
        now = m.retryAtMs!!
        on(RetryDue)
        assertEquals(emptyList<DeviceAction>(), on(OpenOk))
        assertEquals(Ready, m.state)
    }

    @Test
    fun removedStickGoesAbsent() {
        on(Start)
        on(OpenOk)
        assertEquals(listOf(Close(lost = true)), on(DeviceRemoved))
        assertEquals(Absent, m.state)
        // not open any more: a second removal does nothing
        assertEquals(emptyList<DeviceAction>(), on(DeviceRemoved))
    }

    @Test
    fun stopClosesAndIgnoresEverythingUntilStart() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        assertEquals(listOf(Close(lost = false)), on(Stop))
        assertEquals(Stopped, m.state)
        assertNull(m.retryAtMs)
        assertEquals(emptyList<DeviceAction>(), on(ClientConnected))
        assertEquals(emptyList<DeviceAction>(), on(DeviceChanged))
        assertEquals(listOf(Open), on(Start))
        // client flag was reset by stop
        assertEquals(emptyList<DeviceAction>(), on(OpenOk))
    }

    @Test
    fun stopWhileWaitingHasNothingToClose() {
        on(Start)
        on(OpenNoDevice)
        assertEquals(emptyList<DeviceAction>(), on(Stop))
    }

    @Test
    fun staleEventsAreIgnored() {
        on(Start)
        on(OpenNoDevice)
        assertEquals(emptyList<DeviceAction>(), on(ReadError))
        assertEquals(emptyList<DeviceAction>(), on(OpenOk))
        assertEquals(Absent, m.state)
    }
}
