// SPDX-License-Identifier: GPL-2.0-or-later
package app.rtltcpserver.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build

/**
 * Announces the server with DNS-SD (mDNS) as `_rtl_tcp._tcp`, so clients on the same network
 * find it by itself. Failures are logged, never fatal. Main thread only.
 */
class NsdAnnouncer(
    context: Context,
    private val log: (String) -> Unit,
    private val onName: (String?) -> Unit,
) {
    /** What is announced; a change re-registers. */
    data class Announcement(val port: Int, val tunerName: String?, val gainCount: Int?)

    private val nsd: NsdManager? = context.applicationContext.getSystemService(NsdManager::class.java)
    private var current: Announcement? = null
    private var listener: NsdManager.RegistrationListener? = null

    /** Registers [announcement] (null: unregisters); [force] re-registers an unchanged one. */
    fun update(announcement: Announcement?, force: Boolean = false) {
        if (!force && announcement == current) return
        unregister()
        current = announcement
        if (announcement != null) register(announcement)
    }

    fun stop() = update(null)

    private fun register(a: Announcement) {
        val manager = nsd ?: run {
            log("network service discovery is not available")
            return
        }
        val info = NsdServiceInfo().apply {
            serviceName = "$NAME_PREFIX${Build.MODEL}"
            serviceType = SERVICE_TYPE
            port = a.port
            a.tunerName?.let { setAttribute("tuner", it) }
            a.gainCount?.let { setAttribute("gains", it.toString()) }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(registered: NsdServiceInfo) {
                if (listener !== this) return
                // the system may have renamed it to resolve a conflict
                onName(registered.serviceName)
                log("announced on the network as \"${registered.serviceName}\"")
            }

            override fun onRegistrationFailed(failed: NsdServiceInfo, errorCode: Int) {
                if (listener === this) {
                    listener = null
                    onName(null)
                }
                log("network announcement failed (error $errorCode)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        listener = l
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            listener = null
            log("network announcement failed: ${e.message}")
        }
    }

    private fun unregister() {
        val l = listener ?: return
        listener = null
        onName(null)
        try {
            nsd?.unregisterService(l)
        } catch (_: Exception) {
            // not registered (any more)
        }
    }

    companion object {
        const val SERVICE_TYPE = "_rtl_tcp._tcp"
        const val NAME_PREFIX = "rtl_tcp on "
    }
}
