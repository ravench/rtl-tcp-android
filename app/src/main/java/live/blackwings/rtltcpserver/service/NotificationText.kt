// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import live.blackwings.rtltcpserver.core.DeviceState
import live.blackwings.rtltcpserver.core.ServerStatus

/**
 * What the ongoing notification says, as data: the service turns it into text and updates the
 * notification only when this value changes (not on every status tick).
 */
sealed interface NotificationState {
    data object Stopped : NotificationState
    data object Starting : NotificationState
    data class PortError(val port: Int) : NotificationState
    data object NoStick : NotificationState
    data object NeedPermission : NotificationState
    data object StickError : NotificationState

    /** [address] null: no network address known. */
    data class Listening(val address: String?, val port: Int) : NotificationState

    /** [sampleRate] is the rate set by the client (not the measured one, which fluctuates). */
    data class Streaming(val clientHost: String, val sampleRate: Int) : NotificationState

    companion object {
        fun of(status: ServerStatus, addresses: List<String>): NotificationState {
            if (!status.running) return Stopped
            if (status.bindError != null) return PortError(status.port)
            when (status.deviceState) {
                DeviceState.NeedPermission -> return NeedPermission
                DeviceState.Absent -> return NoStick
                DeviceState.Failed -> return StickError
                else -> Unit
            }
            status.client?.let { return Streaming(hostOf(it.address), status.tuner.sampleRate) }
            if (!status.listening) return Starting
            val host = status.bindAddress?.takeIf { it.isNotBlank() && it != "0.0.0.0" } ?: addresses.firstOrNull()
            return Listening(host, status.port)
        }

        /** "192.168.1.33:50412" -> "192.168.1.33". */
        fun hostOf(address: String): String = address.substringBeforeLast(':')
    }
}
