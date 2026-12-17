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
import live.blackwings.rtltcpserver.core.DeviceEvent.SamplesFlowing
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
import org.junit.Assert.assertTrue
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
    fun firstStallRecoversInPlaceSecondResetsAndCloses() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        assertEquals(listOf(DeviceAction.Recover(2)), on(StallDetected))
        assertEquals(Streaming, m.state)
        assertEquals("no samples from the stick", m.lastError)
        assertEquals(1, m.recoveryStep)
        assertEquals(listOf(Close(lost = false, recoveryStep = 3)), on(StallDetected))
        assertEquals(Failed, m.state)
        assertEquals(2, m.recoveryStep)
        assertEquals(500L, m.retryAtMs!! - now)
    }

    @Test
    fun failedRecoveryStepEscalatesLikeAStall() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        on(StallDetected)
        assertEquals(listOf(Close(lost = false, recoveryStep = 3)), on(DeviceEvent.RecoveryFailed))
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

    // ---- recovery ladder for a stick that delivers no samples ----

    /** One silent round: the in-place step, or close + reopen; returns the USB step used. */
    private fun silentRound(): Int = when (val a = on(StallDetected).single()) {
        is DeviceAction.Recover -> a.step
        is Close -> {
            now = m.retryAtMs!!
            assertEquals(listOf(Open), on(RetryDue))
            assertEquals(listOf(StartReading), on(OpenOk))
            a.recoveryStep
        }
        else -> throw AssertionError(a.toString())
    }

    @Test
    fun ladderIsStepTwoThenThreeThenThreeAgain() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        assertEquals(listOf(2, 3, 3, 3), List(4) { silentRound() })
        assertTrue(m.recoveryExhausted)
        assertEquals(3, m.failedRecoveries)
    }

    @Test
    fun samplesFlowingResetTheLadder() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        silentRound()
        silentRound()
        assertEquals(2, m.recoveryStep)
        on(SamplesFlowing)
        assertEquals(0, m.recoveryStep)
        assertEquals(listOf(DeviceAction.Recover(2)), on(StallDetected))
        assertEquals(1, m.failedRecoveries)
    }

    @Test
    fun exhaustedLadderWaitsLongerEachTime() {
        val sm = DeviceStateMachine(listOf(500L), listOf(10_000L, 30_000L, 60_000L))
        var t = 0L
        sm.handle(Start, t)
        sm.handle(OpenOk, t)
        sm.handle(ClientConnected, t)
        val delays = mutableListOf<Long>()
        sm.handle(StallDetected, t) // in place, no wait
        repeat(5) {
            sm.handle(StallDetected, t)
            delays.add(sm.retryAtMs!! - t)
            t = sm.retryAtMs!!
            sm.handle(RetryDue, t)
            sm.handle(OpenOk, t)
        }
        assertEquals(listOf(500L, 10_000L, 30_000L, 60_000L, 60_000L), delays)
    }

    @Test
    fun attachOrNewClientCutsTheLongWaitShort() {
        on(Start)
        on(OpenOk)
        on(ClientConnected)
        repeat(2) { silentRound() }
        on(StallDetected)
        assertTrue(m.recoveryExhausted)
        assertEquals(Failed, m.state)
        assertEquals(listOf(Open), on(DeviceChanged))
        assertEquals(listOf(StartReading), on(OpenOk))
        on(StallDetected)
        on(ClientLeft)
        assertEquals(listOf(Open), on(ClientConnected))
        // before the ladder is exhausted a new client does not skip the short backoff
        val m2 = DeviceStateMachine()
        m2.handle(Start, 0)
        m2.handle(OpenOk, 0)
        m2.handle(ClientConnected, 0)
        m2.handle(StallDetected, 0) // in place
        m2.handle(StallDetected, 0) // device reset, close, short backoff
        m2.handle(ClientLeft, 0)
        assertEquals(emptyList<DeviceAction>(), m2.handle(ClientConnected, 0))
    }

    // ---- readWhileIdle ----

    @Test
    fun readWhileIdleReadsFromOpenAndClientsDoNotStartOrStop() {
        val im = DeviceStateMachine(readWhileIdle = true)
        im.handle(Start, 0)
        assertEquals(listOf(StartReading), im.handle(OpenOk, 0))
        assertEquals(Ready, im.state)
        assertEquals(emptyList<DeviceAction>(), im.handle(ClientConnected, 0))
        assertEquals(Streaming, im.state)
        assertEquals(emptyList<DeviceAction>(), im.handle(ClientLeft, 0))
        assertEquals(Ready, im.state)
        // a silent stick without a client is repaired in place too
        assertEquals(listOf(DeviceAction.Recover(2)), im.handle(StallDetected, 0))
        assertEquals(Ready, im.state)
        assertEquals(listOf(Close(lost = false, recoveryStep = 3)), im.handle(StallDetected, 0))
        // reopened without a client: reading starts again by itself
        im.handle(RetryDue, im.retryAtMs!!)
        assertEquals(listOf(StartReading), im.handle(OpenOk, im.retryAtMs ?: 0))
    }
}

