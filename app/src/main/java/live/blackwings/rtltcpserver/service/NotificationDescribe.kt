// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import android.content.res.Resources
import live.blackwings.rtltcpserver.R
import live.blackwings.rtltcpserver.core.Format

/** The one-line text of the notification, also shown at the top of the screen. */
fun NotificationState.describe(res: Resources): String = when (this) {
    NotificationState.Stopped -> res.getString(R.string.notif_stopped)
    NotificationState.Starting -> res.getString(R.string.notif_starting)
    is NotificationState.PortError -> res.getString(R.string.notif_port_error, port)
    NotificationState.NoStick -> res.getString(R.string.notif_no_stick)
    NotificationState.NeedPermission -> res.getString(R.string.notif_need_permission)
    NotificationState.StickError -> res.getString(R.string.notif_stick_error)
    is NotificationState.Recovering -> res.getString(R.string.notif_recovering, step)
    NotificationState.NoSamples -> res.getString(R.string.notif_no_samples)
    NotificationState.NoNetwork -> res.getString(R.string.no_network)
    is NotificationState.Listening ->
        if (address != null) res.getString(R.string.notif_listening, address, port)
        else res.getString(R.string.notif_listening_port, port)
    is NotificationState.Streaming ->
        res.getString(R.string.notif_streaming, clientHost, Format.sampleRate(sampleRate.toLong() and 0xffffffffL))
}
