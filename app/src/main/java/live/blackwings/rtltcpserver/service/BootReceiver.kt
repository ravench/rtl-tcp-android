// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import live.blackwings.rtltcpserver.settings.SettingsStore

/**
 * After boot: starts the server if "start on boot" is on. After an app update: resumes it if it
 * was running. Both broadcasts allow starting a foreground service from the background.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = SettingsStore(context)
        val start = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> store.load().startOnBoot
            Intent.ACTION_MY_PACKAGE_REPLACED -> store.shouldRun
            else -> false
        }
        if (start) {
            ServerRuntime.get(context).log.add(
                if (intent.action == Intent.ACTION_BOOT_COMPLETED) "starting after boot" else "resuming after an app update",
            )
            ServerService.start(context)
        }
    }
}
