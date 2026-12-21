// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import live.blackwings.rtltcpserver.core.NetInterface
import live.blackwings.rtltcpserver.core.ServerStatus
import java.net.Inet4Address

/** The phone's IPv4 addresses (not loopback). */
data class PhoneAddresses(
    /** On every network. */
    val all: List<String> = emptyList(),
    /** On the local network: Wi-Fi, Ethernet, hotspot, USB tethering. */
    val local: List<String> = emptyList(),
) {
    /** The ones a client can use with the server as it runs, or last ran. */
    fun served(status: ServerStatus): List<String> =
        if (status.bindAddress == null && status.localNetworkOnly) local else all

    /**
     * Whether to announce the server with DNS-SD. The announcement goes out on the local
     * networks and names the phone's address there, so it needs a local address, and with one
     * fixed address it must be that one.
     */
    fun announced(status: ServerStatus): Boolean =
        status.bindAddress?.let { it in local } ?: local.isNotEmpty()
}

/** The addresses clients can reach the server at. Pure. */
object NetAddresses {
    fun of(interfaces: List<NetInterface>) = PhoneAddresses(
        all = ipv4(interfaces),
        local = ipv4(interfaces.filter { it.notLocal == null }),
    )

    /** Up, non-loopback IPv4 addresses, sorted and without duplicates. */
    private fun ipv4(interfaces: List<NetInterface>): List<String> =
        interfaces.asSequence()
            .filter { it.up && !it.loopback }
            .flatMap { it.addresses.asSequence() }
            .map { it.address }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isAnyLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
            .sortedWith(compareBy<String> { !isPrivate(it) }.thenBy { it })
            .toList()

    /** Addresses to show: the bind address if one is set, else [served], each with the port. */
    fun listening(served: List<String>, bindAddress: String?, port: Int): List<String> {
        val hosts = if (bindAddress.isNullOrBlank()) served else listOf(bindAddress)
        return hosts.map { if (it.contains(':')) "[$it]:$port" else "$it:$port" }
    }

    /** RFC 1918 private ranges first: that is where the clients usually are. */
    fun isPrivate(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
    }
}
