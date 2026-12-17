// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

enum class DeviceState {
    /** Server not running. */
    Stopped,

    /** No stick found; retried with backoff and on attach. */
    Absent,

    /** A stick is there but the app may not use it yet; waits for a permission/attach event. */
    NeedPermission,

    /** Opening and restoring the settings. */
    Opening,

    /** Open, not reading (no client). */
    Ready,

    /** Open and reading samples for a client. */
    Streaming,

    /** Opening failed or the stick failed while open; retried with backoff. */
    Failed,
}

sealed interface DeviceEvent {
    data object Start : DeviceEvent
    data object Stop : DeviceEvent

    /** USB attach, detach or permission granted (not known which, or for which stick). */
    data object DeviceChanged : DeviceEvent

    /** The open stick is no longer attached. */
    data object DeviceRemoved : DeviceEvent
    data object OpenOk : DeviceEvent
    data object OpenNoDevice : DeviceEvent
    data object OpenNoPermission : DeviceEvent
    data class OpenFailed(val message: String) : DeviceEvent
    data object ReadError : DeviceEvent

    /** Streaming, but no samples arrive (control transfers may still work). */
    data object StallDetected : DeviceEvent

    /** A [DeviceAction.Recover] step itself failed: escalate as after a stall. */
    data object RecoveryFailed : DeviceEvent

    /** Samples have really flowed again (about a second's worth) since the last start. */
    data object SamplesFlowing : DeviceEvent
    data object ClientConnected : DeviceEvent
    data object ClientLeft : DeviceEvent
    data object RetryDue : DeviceEvent
}

sealed interface DeviceAction {
    data object Open : DeviceAction
    data object StartReading : DeviceAction
    data object StopReading : DeviceAction

    /**
     * Stops reading if needed and closes. [lost]: the stick is gone or its read failed (markLost
     * first, skipping the shutdown register writes). [recoveryStep] > 0: before closing, run
     * that recovery step (see SdrDevice.recover) on a stick that delivered no samples.
     */
    data class Close(val lost: Boolean, val recoveryStep: Int = 0) : DeviceAction

    /**
     * Stops reading, runs recovery [step] (one that leaves the stick configured, see
     * SdrDevice.recover) and starts reading again, without closing.
     */
    data class Recover(val step: Int) : DeviceAction
}

/**
 * Decides when to open, read, close and retry. Pure and deterministic: no threads, time is
 * passed in. The caller performs the returned actions in order, feeds their outcome back as
 * events and sends [DeviceEvent.RetryDue] once [retryAtMs] has passed.
 */
class DeviceStateMachine(
    private val backoffMs: List<Long> = DEFAULT_BACKOFF_MS,
    private val silentRetryMs: List<Long> = DEFAULT_SILENT_RETRY_MS,
    /**
     * Keep reading while the stick is open, also without a client (see
     * ServerConfig.readWhileIdle): reading starts right after every open and only stops when
     * the stick is closed. Ready and Streaming then only say whether a client is streaming.
     * false: read only while a client is connected.
     */
    private val readWhileIdle: Boolean = false,
) {
    init {
        require(backoffMs.isNotEmpty())
        require(silentRetryMs.isNotEmpty())
    }

    /**
     * Stalls in a row without samples flowing in between. Every read start already clears the
     * endpoint halt and the FIFO (USB step 1), so the ladder for a silent read is: 1st stall ->
     * USB step 2 (re-select the interface) and read again without closing; 2nd -> USB step 3
     * (device reset), close and reopen; later ones: the ladder is exhausted, step 3 is retried
     * with [silentRetryMs]. Reset by [DeviceEvent.SamplesFlowing].
     */
    var silentStalls: Int = 0; private set

    /** Recoveries after which the stick still delivered nothing (since start). */
    var failedRecoveries: Int = 0; private set

    /** Position on the ladder (1..[RECOVERY_STEPS]) of the current attempt, 0 = none. */
    val recoveryStep: Int get() = minOf(silentStalls, RECOVERY_STEPS)

    /** All steps were tried without success; the last one is retried with long delays. */
    val recoveryExhausted: Boolean get() = silentStalls > RECOVERY_STEPS

    var state: DeviceState = DeviceState.Stopped; private set
    var clientConnected: Boolean = false; private set

    /** Failures since the last successful open; selects the next backoff step. */
    var failures: Int = 0; private set

    /** When to send [DeviceEvent.RetryDue] (same clock as the `nowMs` passed in); null = none. */
    var retryAtMs: Long? = null; private set
    var lastError: String? = null; private set

    /** A device change arrived while opening: try again at once if this open fails. */
    private var recheck = false

    fun handle(event: DeviceEvent, nowMs: Long): List<DeviceAction> {
        if (state == DeviceState.Stopped && event != DeviceEvent.Start) {
            return emptyList()
        }
        return when (event) {
            DeviceEvent.Start -> {
                if (state != DeviceState.Stopped) return emptyList()
                failures = 0
                lastError = null
                clientConnected = false
                silentStalls = 0
                failedRecoveries = 0
                open()
            }
            DeviceEvent.Stop -> {
                val actions = if (isOpen()) listOf(DeviceAction.Close(lost = false)) else emptyList()
                state = DeviceState.Stopped
                retryAtMs = null
                clientConnected = false
                recheck = false
                actions
            }
            DeviceEvent.DeviceChanged -> when (state) {
                DeviceState.Absent, DeviceState.NeedPermission, DeviceState.Failed -> open()
                DeviceState.Opening -> {
                    recheck = true
                    emptyList()
                }
                else -> emptyList()
            }
            DeviceEvent.DeviceRemoved -> {
                if (!isOpen()) return emptyList()
                lastError = "stick removed"
                failWith(DeviceState.Absent, nowMs, DeviceAction.Close(lost = true))
            }
            DeviceEvent.OpenOk -> {
                if (state != DeviceState.Opening) return emptyList()
                failures = 0
                retryAtMs = null
                lastError = null
                recheck = false
                state = if (clientConnected) DeviceState.Streaming else DeviceState.Ready
                if (clientConnected || readWhileIdle) listOf(DeviceAction.StartReading) else emptyList()
            }
            DeviceEvent.OpenNoDevice -> openFailed(DeviceState.Absent, null, nowMs)
            DeviceEvent.OpenNoPermission -> openFailed(DeviceState.NeedPermission, "no USB permission", nowMs)
            is DeviceEvent.OpenFailed -> openFailed(DeviceState.Failed, event.message, nowMs)
            DeviceEvent.ReadError -> {
                if (!isOpen()) return emptyList()
                lastError = "USB read error"
                failWith(DeviceState.Failed, nowMs, DeviceAction.Close(lost = true))
            }
            DeviceEvent.StallDetected, DeviceEvent.RecoveryFailed -> {
                if (!isOpen()) return emptyList()
                lastError = "no samples from the stick"
                if (silentStalls > 0) failedRecoveries++
                silentStalls++
                if (silentStalls == 1 && isReading()) {
                    // the stick stays configured: no close and reopen needed
                    return listOf(DeviceAction.Recover(USB_STEP_INTERFACE))
                }
                state = DeviceState.Failed
                if (recoveryExhausted) {
                    retryAtMs = nowMs + silentRetryMs[minOf(silentStalls - RECOVERY_STEPS - 1, silentRetryMs.size - 1)]
                    failures++
                } else {
                    scheduleRetry(nowMs)
                }
                // control transfers still work: no markLost, the device reset and close follow
                listOf(DeviceAction.Close(lost = false, recoveryStep = USB_STEP_RESET))
            }
            DeviceEvent.SamplesFlowing -> {
                silentStalls = 0
                if (lastError == "no samples from the stick") lastError = null
                emptyList()
            }
            DeviceEvent.ClientConnected -> {
                clientConnected = true
                when {
                    state == DeviceState.Ready -> {
                        state = DeviceState.Streaming
                        if (readWhileIdle) emptyList() else listOf(DeviceAction.StartReading)
                    }
                    // a new client is worth trying again at once, not after the long wait
                    state == DeviceState.Failed && recoveryExhausted -> open()
                    else -> emptyList()
                }
            }
            DeviceEvent.ClientLeft -> {
                clientConnected = false
                if (state == DeviceState.Streaming) {
                    state = DeviceState.Ready
                    // with readWhileIdle the read goes on: no cancel (see ServerConfig.readWhileIdle)
                    if (readWhileIdle) emptyList() else listOf(DeviceAction.StopReading)
                } else {
                    emptyList()
                }
            }
            DeviceEvent.RetryDue -> {
                val at = retryAtMs
                if (at == null || nowMs < at) return emptyList()
                when (state) {
                    DeviceState.Absent, DeviceState.NeedPermission, DeviceState.Failed -> open()
                    else -> {
                        retryAtMs = null
                        emptyList()
                    }
                }
            }
        }
    }

    /** Delay before the next retry if a failure happened now. */
    fun nextBackoffMs(): Long = backoffMs[minOf(failures, backoffMs.size - 1)]

    private fun isOpen() = state == DeviceState.Ready || state == DeviceState.Streaming

    /** A read is running (the stick is open and, without readWhileIdle, a client is there). */
    private fun isReading() = state == DeviceState.Streaming || (readWhileIdle && state == DeviceState.Ready)

    private fun open(): List<DeviceAction> {
        state = DeviceState.Opening
        retryAtMs = null
        recheck = false
        return listOf(DeviceAction.Open)
    }

    private fun openFailed(newState: DeviceState, error: String?, nowMs: Long): List<DeviceAction> {
        if (state != DeviceState.Opening) return emptyList()
        lastError = error
        if (recheck) {
            // something changed on the bus while we were opening: look again right away
            failures++
            return open()
        }
        state = newState
        if (newState == DeviceState.NeedPermission) {
            // asking again would only repeat the permission dialog; wait for an event
            failures++
            retryAtMs = null
        } else {
            scheduleRetry(nowMs)
        }
        return emptyList()
    }

    private fun failWith(newState: DeviceState, nowMs: Long, action: DeviceAction): List<DeviceAction> {
        state = newState
        scheduleRetry(nowMs)
        return listOf(action)
    }

    private fun scheduleRetry(nowMs: Long) {
        retryAtMs = nowMs + nextBackoffMs()
        failures++
    }

    companion object {
        val DEFAULT_BACKOFF_MS = listOf(500L, 1_000L, 2_000L, 5_000L)
        val DEFAULT_SILENT_RETRY_MS = listOf(10_000L, 30_000L, 60_000L)
        /** Steps of the ladder for a silent read (USB steps 2 and 3). */
        const val RECOVERY_STEPS = 2

        /** SdrDevice.recover steps. */
        const val USB_STEP_CLEAR = 1
        const val USB_STEP_INTERFACE = 2
        const val USB_STEP_RESET = 3
    }
}
