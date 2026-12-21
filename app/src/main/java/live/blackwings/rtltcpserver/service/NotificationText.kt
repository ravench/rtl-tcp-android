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

    /** The stick opens but delivers no samples; recovery [step] of 3 is being tried. */
    data class Recovering(val step: Int) : NotificationState

    /** All recovery steps failed (still retried in the background): the user should re-plug. */
    data object NoSamples : NotificationState

    /** No usable network address: Wi-Fi is off or Android suspended it (e.g. in Doze). */
    data object NoNetwork : NotificationState

    /** [address] null: no network address known. */
    data class Listening(val address: String?, val port: Int) : NotificationState

    /** [sampleRate] is the rate set by the client (not the measured one, which fluctuates). */
    data class Streaming(val clientHost: String, val sampleRate: Int) : NotificationState

    companion object {
        /** [addresses]: the ones served, see [PhoneAddresses.served]. */
        fun of(status: ServerStatus, addresses: List<String>): NotificationState {
            if (!status.running) return Stopped
            if (status.bindError != null) return PortError(status.port)
            if (status.client == null && addresses.isEmpty() && status.bindAddress?.startsWith("127.") != true) {
                return NoNetwork
            }
            when (status.deviceState) {
                DeviceState.NeedPermission -> return NeedPermission
                DeviceState.Absent -> return NoStick
                else -> Unit
            }
            if (status.recoveryExhausted) return NoSamples
            if (status.recoveryStep > 0) return Recovering(status.recoveryStep)
            if (status.deviceState == DeviceState.Failed) return StickError
            status.client?.let { return Streaming(hostOf(it.address), status.tuner.sampleRate) }
            if (!status.listening) return Starting
            val host = status.bindAddress?.takeIf { it.isNotBlank() } ?: addresses.firstOrNull()
            return Listening(host, status.port)
        }

        /** "192.168.1.33:50412" -> "192.168.1.33". */
        fun hostOf(address: String): String = address.substringBeforeLast(':')
    }
}
