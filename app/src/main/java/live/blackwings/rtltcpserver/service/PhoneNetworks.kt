// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import live.blackwings.rtltcpserver.core.InterfaceAddress
import live.blackwings.rtltcpserver.core.NetInterface
import live.blackwings.rtltcpserver.core.Transport
import java.net.NetworkInterface

/** Reads the phone's network interfaces and what Android says about the networks behind them. */
class PhoneNetworks(context: Context) {
    private val cm: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    /** null if they cannot be read at the moment. */
    fun interfaces(): List<NetInterface>? = try {
        val transports = transports()
        NetworkInterface.getNetworkInterfaces()?.toList()?.map { ni ->
            NetInterface(
                name = ni.name,
                index = ni.index,
                up = runCatching { ni.isUp }.getOrDefault(false),
                loopback = runCatching { ni.isLoopback }.getOrDefault(false),
                pointToPoint = runCatching { ni.isPointToPoint }.getOrDefault(false),
                // "v4-rmnet0" carries IPv4 over the IPv6-only network rmnet0
                transport = transports[ni.name] ?: transports[ni.name.removePrefix("v4-")] ?: Transport.UNKNOWN,
                addresses = ni.interfaceAddresses.mapNotNull { a ->
                    a?.address?.let { InterfaceAddress(it, a.networkPrefixLength.toInt()) }
                },
            )
        }
    } catch (_: Exception) {
        null // the interfaces changed while they were read
    }

    private fun transports(): Map<String, Transport> {
        val manager = cm ?: return emptyMap()
        val found = HashMap<String, Transport>()
        // deprecated in favour of callbacks, which would leave a gap after each change
        @Suppress("DEPRECATION")
        for (network in manager.allNetworks) {
            val name = manager.getLinkProperties(network)?.interfaceName ?: continue
            val caps = manager.getNetworkCapabilities(network) ?: continue
            found[name] = when {
                // first: a VPN also carries the transports below it
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> Transport.VPN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.MOBILE
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> Transport.LOCAL
                else -> Transport.UNKNOWN
            }
        }
        return found
    }
}
