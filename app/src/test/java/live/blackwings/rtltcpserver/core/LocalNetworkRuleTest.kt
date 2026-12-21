// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress

class LocalNetworkRuleTest {
    private fun ip(s: String): InetAddress = InetAddress.getByName(s)

    /** ::ffff:a.b.c.d as an Inet6Address; getByName would already make it IPv4. */
    private fun mapped(s: String): InetAddress =
        Inet6Address.getByAddress(null, ByteArray(10) + byteArrayOf(-1, -1) + ip(s).address, -1)

    private fun ni(name: String, transport: Transport, vararg addresses: String, index: Int = 0, p2p: Boolean = false) =
        NetInterface(
            name, index, pointToPoint = p2p, transport = transport,
            addresses = addresses.map { InterfaceAddress(ip(it.substringBefore('/')), it.substringAfter('/').toInt()) },
        )

    private val wifi = ni("wlan0", Transport.LOCAL, "192.168.1.20/24", "2001:db8:1:2::20/64", "fe80::20/64", index = 3)
    private val hotspot = ni("ap0", Transport.UNKNOWN, "192.168.43.1/24", "fd00:43::1/64")
    private val usb = ni("rndis0", Transport.UNKNOWN, "192.168.42.129/24")
    private val mobile = ni("rmnet0", Transport.MOBILE, "10.120.3.4/30", "2001:db8:9:9::4/64", "fe80::20/64", index = 7)
    private val vpn = ni("tun0", Transport.VPN, "10.8.0.2/24", "fd00:8::2/64", p2p = true)
    private var networks: List<NetInterface>? = listOf(wifi, hotspot, usb, mobile, vpn)
    private val rule = LocalNetworkRule { networks }

    private fun served(local: String, peer: String) = assertNull("$peer to $local", rule.refusal(ip(local), ip(peer)))
    private fun refused(why: String, local: String, peer: String) =
        assertEquals("$peer to $local", why, rule.refusal(ip(local), ip(peer)))

    private val overMobile = "it came over mobile data"
    private val overVpn = "it came over a VPN"
    private val public = "it has a public address"
    private val unknown = "its network is unknown"

    @Test
    fun wifiHotspotAndTetheringAreServed() {
        served("192.168.1.20", "192.168.1.33")
        served("192.168.1.20", "10.5.5.5") // another private subnet behind the router
        served("192.168.1.20", "172.31.0.1")
        served("192.168.1.20", "169.254.7.7")
        served("192.168.43.1", "192.168.43.50")
        served("192.168.42.129", "192.168.42.5")
        served("fd00:43::1", "fd00:43::99")
    }

    @Test
    fun mobileAndVpnAreRefusedWhateverThePeer() {
        refused(overMobile, "10.120.3.4", "10.120.3.5") // private and on-link at the carrier
        refused(overMobile, "10.120.3.4", "203.0.113.7")
        refused(overMobile, "2001:db8:9:9::4", "2001:db8:9:9::5")
        refused(overVpn, "10.8.0.2", "10.8.0.1")
        refused(overVpn, "fd00:8::2", "fd00:8::1")
    }

    @Test
    fun publicPeersOnWifi() {
        refused(public, "192.168.1.20", "203.0.113.7") // a port forwarded by the router
        refused(public, "192.168.1.20", "172.32.0.1")
        refused(public, "192.168.1.20", "100.64.0.9")
        refused(public, "2001:db8:1:2::20", "2001:db8:ffff::1")
        served("2001:db8:1:2::20", "2001:db8:1:2::77") // same subnet
        // a public IPv4 subnet, e.g. at a university
        networks = listOf(ni("wlan0", Transport.LOCAL, "198.51.100.20/25"))
        served("198.51.100.20", "198.51.100.99")
        refused(public, "198.51.100.20", "198.51.100.200")
    }

    @Test
    fun ipv6LocalPeers() {
        served("2001:db8:1:2::20", "fd12:3456::1")
        assertNull(rule.refusal(ip("fd00:43::1"), ip("fe80::1")))
        refused(public, "2001:db8:1:2::20", "::2")
    }

    @Test
    fun theSameLinkLocalAddressOnTwoInterfaces() {
        fun scoped(index: Int) = Inet6Address.getByAddress(null, ip("fe80::20").address, index)
        assertNull(rule.refusal(scoped(3), ip("fe80::1")))
        assertEquals(overMobile, rule.refusal(scoped(7), ip("fe80::1")))
        assertEquals("unclear, so refused", overMobile, rule.refusal(ip("fe80::20"), ip("fe80::1")))
    }

    @Test
    fun ipv4MappedAddressesCountAsIpv4() {
        assertNull(rule.refusal(mapped("192.168.1.20"), mapped("192.168.1.33")))
        assertNull(rule.refusal(mapped("127.0.0.1"), mapped("127.0.0.1")))
        assertEquals(public, rule.refusal(mapped("192.168.1.20"), mapped("203.0.113.7")))
        assertEquals(overMobile, rule.refusal(mapped("10.120.3.4"), mapped("10.120.3.5")))
    }

    @Test
    fun loopbackIsAlwaysServed() {
        networks = null
        served("127.0.0.1", "127.0.0.1")
        served("::1", "::1")
    }

    @Test
    fun interfacesThatAreNoAndroidNetworkGoByTheirName() {
        for (n in listOf("rmnet_data1", "v4-rmnet_data0", "r_rmnet_data0", "ccmni0", "cc2mni1", "ccemni0", "seth_lte0", "sipa_eth0", "pdp_ip0", "wwan0")) {
            assertEquals(n, overMobile, ni(n, Transport.UNKNOWN).notLocal)
        }
        for (n in listOf("tun0", "ppp0", "wg0", "ipsec1", "tap0")) assertEquals(n, overVpn, ni(n, Transport.UNKNOWN).notLocal)
        assertEquals(overVpn, ni("corp0", Transport.UNKNOWN, p2p = true).notLocal)
        for (n in listOf("ap0", "swlan0", "wlan1", "softap0", "rndis0", "usb0", "ncm0", "bt-pan", "eth0", "p2p-wlan0-0")) {
            assertNull(n, ni(n, Transport.UNKNOWN).notLocal)
        }
        // what Android says wins over the name (the emulator's mobile network is an eth0)
        assertNotNull(ni("eth0", Transport.MOBILE).notLocal)
    }

    @Test
    fun followsNetworkChanges() {
        networks = listOf(mobile)
        refused(unknown, "192.168.43.1", "192.168.43.50")
        networks = listOf(mobile, hotspot)
        served("192.168.43.1", "192.168.43.50")
        networks = null // cannot be read: the last known ones count
        served("192.168.43.1", "192.168.43.50")
        refused(overMobile, "10.120.3.4", "10.120.3.5")
        networks = listOf(hotspot.copy(up = false))
        refused(unknown, "192.168.43.1", "192.168.43.50")
        assertEquals(unknown, LocalNetworkRule { null }.refusal(ip("192.168.1.20"), ip("192.168.1.33")))
    }

    @Test
    fun oneInterfaceNotLocalIsEnoughToRefuse() {
        networks = listOf(ni("wlan0", Transport.LOCAL, "10.8.0.2/24"), vpn)
        refused(overVpn, "10.8.0.2", "10.8.0.9")
    }
}
