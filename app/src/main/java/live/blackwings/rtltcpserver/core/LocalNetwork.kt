// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import java.net.Inet6Address
import java.net.InetAddress

/** Decides about a new connection before anything else happens with it. */
fun interface ConnectionFilter {
    /** Why the connection to [local] from [peer] is refused, as words for the log; null to serve it. */
    fun refusal(local: InetAddress, peer: InetAddress): String?
}

/** What Android knows about the network behind an interface. */
enum class Transport { LOCAL, MOBILE, VPN, UNKNOWN }

data class InterfaceAddress(val address: InetAddress, val prefixLength: Int)

/** What matters of a network interface; lets the rule be tested without one. */
data class NetInterface(
    val name: String,
    val index: Int = 0,
    val up: Boolean = true,
    val loopback: Boolean = false,
    val pointToPoint: Boolean = false,
    /** UNKNOWN for interfaces that are no Android network, such as the phone's own hotspot. */
    val transport: Transport = Transport.UNKNOWN,
    val addresses: List<InterfaceAddress> = emptyList(),
) {
    /** Why clients on this interface are not on the local network; null if they are. */
    val notLocal: String?
        get() = when {
            transport == Transport.VPN -> VPN
            transport == Transport.MOBILE -> MOBILE
            transport == Transport.LOCAL -> null
            // no Android network: tell by the name; the hotspot and USB tethering remain
            MOBILE_NAMES.containsMatchIn(name) -> MOBILE
            VPN_NAMES.containsMatchIn(name) || pointToPoint -> VPN
            else -> null
        }

    private companion object {
        const val MOBILE = "it came over mobile data"
        const val VPN = "it came over a VPN"

        // Qualcomm, Google and Samsung; MediaTek; Unisoc; others. "v4-rmnet0" is IPv4 over IPv6.
        val MOBILE_NAMES = Regex("rmnet|ccmni|cc\\d?mni|ccemni|seth_|sipa|wwan|^(v4-)?(pdp|radio)")
        val VPN_NAMES = Regex("^(v4-)?(tun|tap|ppp|wg|ipsec|xfrm)")
    }
}

/**
 * "Local network only": serves the phone itself and clients on Wi-Fi, Ethernet, the phone's own
 * hotspot and USB tethering. Refuses what arrives over mobile data or a VPN, and public peer
 * addresses, so that a global IPv6 address on Wi-Fi is not open to the internet. The interfaces
 * are read for every connection: no state to go stale when networks come and go.
 */
class LocalNetworkRule(private val interfaces: () -> List<NetInterface>?) : ConnectionFilter {
    /** Reading the interfaces fails now and then while networks change: then the last known. */
    @Volatile private var lastRead: List<NetInterface> = emptyList()

    override fun refusal(local: InetAddress, peer: InetAddress): String? {
        val localBytes = plainBytes(local)
        val peerBytes = plainBytes(peer)
        if (isLoopback(localBytes)) return null
        val all = interfaces()?.also { lastRead = it } ?: lastRead
        val scope = (local as? Inet6Address)?.scopeId ?: 0
        val owners = all.filter { ni ->
            ni.up && (scope == 0 || ni.index == 0 || ni.index == scope) &&
                ni.addresses.any { plainBytes(it.address).contentEquals(localBytes) }
        }
        if (owners.isEmpty()) return "its network is unknown"
        owners.firstNotNullOfOrNull { it.notLocal }?.let { return it }
        if (isPrivate(peerBytes)) return null
        val onLink = owners.any { ni ->
            ni.addresses.any { samePrefix(plainBytes(it.address), peerBytes, it.prefixLength) }
        }
        return if (onLink) null else "it has a public address"
    }

    companion object {
        /** The address bytes; an IPv4 address mapped into IPv6 (::ffff:1.2.3.4) as IPv4. */
        internal fun plainBytes(a: InetAddress): ByteArray {
            val b = a.address
            val mapped = b.size == 16 && (0..9).all { b[it].toInt() == 0 } && b[10].toInt() == -1 && b[11].toInt() == -1
            return if (mapped) b.copyOfRange(12, 16) else b
        }

        private fun u(b: Byte) = b.toInt() and 0xff

        internal fun isLoopback(b: ByteArray) =
            if (b.size == 4) u(b[0]) == 127 else (0..14).all { b[it].toInt() == 0 } && b[15].toInt() == 1

        /** RFC 1918 and link-local; IPv6 unique local (fc00::/7) and link-local (fe80::/10). */
        internal fun isPrivate(b: ByteArray): Boolean {
            val x = u(b[0])
            val y = u(b[1])
            return if (b.size == 4) {
                x == 10 || (x == 172 && y in 16..31) || (x == 192 && y == 168) || (x == 169 && y == 254)
            } else {
                (x and 0xfe) == 0xfc || (x == 0xfe && (y and 0xc0) == 0x80)
            }
        }

        /** In the same subnet. Implausibly wide prefixes do not count as one. */
        internal fun samePrefix(a: ByteArray, b: ByteArray, bits: Int): Boolean {
            if (a.size != b.size || bits < (if (a.size == 4) 8 else 48) || bits > a.size * 8) return false
            return (0 until bits).all { i ->
                val mask = 0x80 shr (i % 8)
                (u(a[i / 8]) and mask) == (u(b[i / 8]) and mask)
            }
        }
    }
}
