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
    data object StallDetected : DeviceEvent
    data object ClientConnected : DeviceEvent
    data object ClientLeft : DeviceEvent
    data object RetryDue : DeviceEvent
}

sealed interface DeviceAction {
    data object Open : DeviceAction
    data object StartReading : DeviceAction
    data object StopReading : DeviceAction

    /** Stops reading if needed and closes. [lost]: the stick is gone or hanging (markLost first). */
    data class Close(val lost: Boolean) : DeviceAction
}

/**
 * Decides when to open, read, close and retry. Pure and deterministic: no threads, time is
 * passed in. The caller performs the returned actions in order, feeds their outcome back as
 * events and sends [DeviceEvent.RetryDue] once [retryAtMs] has passed.
 */
class DeviceStateMachine(private val backoffMs: List<Long> = DEFAULT_BACKOFF_MS) {
    init {
        require(backoffMs.isNotEmpty())
    }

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
                if (clientConnected) {
                    state = DeviceState.Streaming
                    listOf(DeviceAction.StartReading)
                } else {
                    state = DeviceState.Ready
                    emptyList()
                }
            }
            DeviceEvent.OpenNoDevice -> openFailed(DeviceState.Absent, null, nowMs)
            DeviceEvent.OpenNoPermission -> openFailed(DeviceState.NeedPermission, "no USB permission", nowMs)
            is DeviceEvent.OpenFailed -> openFailed(DeviceState.Failed, event.message, nowMs)
            DeviceEvent.ReadError, DeviceEvent.StallDetected -> {
                if (!isOpen()) return emptyList()
                lastError = if (event == DeviceEvent.ReadError) "USB read error" else "USB stalled"
                failWith(DeviceState.Failed, nowMs, DeviceAction.Close(lost = true))
            }
            DeviceEvent.ClientConnected -> {
                clientConnected = true
                if (state == DeviceState.Ready) {
                    state = DeviceState.Streaming
                    listOf(DeviceAction.StartReading)
                } else {
                    emptyList()
                }
            }
            DeviceEvent.ClientLeft -> {
                clientConnected = false
                if (state == DeviceState.Streaming) {
                    state = DeviceState.Ready
                    listOf(DeviceAction.StopReading)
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
    }
}
