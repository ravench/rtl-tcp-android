// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** The addresses clients can reach the server at. */
object NetAddresses {
    /** What matters of a network interface; lets the selection be tested without one. */
    data class Interface(val up: Boolean, val loopback: Boolean, val addresses: List<InetAddress>)

    /** Up, non-loopback IPv4 addresses, sorted and without duplicates. Pure. */
    fun ipv4(interfaces: List<Interface>): List<String> =
        interfaces.asSequence()
            .filter { it.up && !it.loopback }
            .flatMap { it.addresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isAnyLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
            .sortedWith(compareBy<String> { !isPrivate(it) }.thenBy { it })
            .toList()

    /**
     * Addresses to show: the bind address if one is set (all interfaces otherwise), each with
     * the port. Pure.
     */
    fun listening(all: List<String>, bindAddress: String?, port: Int): List<String> {
        val hosts = if (bindAddress.isNullOrBlank() || bindAddress == "0.0.0.0" || bindAddress == "::") all else listOf(bindAddress)
        return hosts.map { if (it.contains(':')) "[$it]:$port" else "$it:$port" }
    }

    /** RFC 1918 private ranges first: that is where the clients usually are. */
    fun isPrivate(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
    }

    /** Reads the device's interfaces; empty on error. */
    fun current(): List<String> = try {
        ipv4(
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { ni ->
                Interface(
                    up = runCatching { ni.isUp }.getOrDefault(false),
                    loopback = runCatching { ni.isLoopback }.getOrDefault(true),
                    addresses = ni.inetAddresses.toList(),
                )
            },
        )
    } catch (_: Exception) {
        emptyList()
    }
}
