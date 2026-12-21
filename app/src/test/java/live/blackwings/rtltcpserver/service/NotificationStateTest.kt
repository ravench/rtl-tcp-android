// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import live.blackwings.rtltcpserver.core.ClientStatus
import live.blackwings.rtltcpserver.core.DeviceState
import live.blackwings.rtltcpserver.core.InterfaceAddress
import live.blackwings.rtltcpserver.core.NetInterface
import live.blackwings.rtltcpserver.core.ServerStatus
import live.blackwings.rtltcpserver.core.Transport
import live.blackwings.rtltcpserver.core.TunerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NotificationStateTest {
    private val running = ServerStatus(running = true, listening = true, port = 1234, deviceState = DeviceState.Ready)
    private val addresses = listOf("192.168.1.20")
    private fun client(streaming: Boolean = true) =
        ClientStatus("192.168.1.33:50412", 0, streaming, 1000, 1.92e6, 0)

    @Test
    fun states() {
        assertEquals(NotificationState.Stopped, NotificationState.of(ServerStatus(), addresses))
        assertEquals(NotificationState.Listening("192.168.1.20", 1234), NotificationState.of(running, addresses))
        assertEquals(NotificationState.NoNetwork, NotificationState.of(running, emptyList()))
        // bound to loopback, no network is needed
        assertEquals(
            NotificationState.Listening("127.0.0.1", 1234),
            NotificationState.of(running.copy(bindAddress = "127.0.0.1"), emptyList()),
        )
        // a streaming client says more than a momentary lack of addresses
        assertEquals(
            NotificationState.Streaming("192.168.1.33", 1_920_000),
            NotificationState.of(running.copy(deviceState = DeviceState.Streaming, client = client()), emptyList()),
        )
        assertEquals(
            NotificationState.Listening("10.0.0.5", 1234),
            NotificationState.of(running.copy(bindAddress = "10.0.0.5"), addresses),
        )
        assertEquals(
            NotificationState.Streaming("192.168.1.33", 2_400_000),
            NotificationState.of(
                running.copy(deviceState = DeviceState.Streaming, client = client(), tuner = TunerState(sampleRate = 2_400_000)),
                addresses,
            ),
        )
        assertEquals(NotificationState.NoStick, NotificationState.of(running.copy(deviceState = DeviceState.Absent), addresses))
        assertEquals(NotificationState.NeedPermission, NotificationState.of(running.copy(deviceState = DeviceState.NeedPermission), addresses))
        assertEquals(NotificationState.StickError, NotificationState.of(running.copy(deviceState = DeviceState.Failed, client = client()), addresses))
        assertEquals(NotificationState.PortError(1234), NotificationState.of(running.copy(listening = false, bindError = "in use"), addresses))
        assertEquals(NotificationState.Starting, NotificationState.of(running.copy(listening = false), addresses))
        assertEquals(
            NotificationState.Recovering(2),
            NotificationState.of(running.copy(deviceState = DeviceState.Streaming, client = client(), recoveryStep = 2), addresses),
        )
        assertEquals(
            NotificationState.NoSamples,
            NotificationState.of(running.copy(deviceState = DeviceState.Failed, recoveryStep = 3, recoveryExhausted = true), addresses),
        )
        // a stick that is gone says so first
        assertEquals(
            NotificationState.NoStick,
            NotificationState.of(running.copy(deviceState = DeviceState.Absent, recoveryStep = 1), addresses),
        )
    }

    @Test
    fun ticksDoNotChangeTheState() {
        // bytes, rates and queue fill change twice a second; the notification must not
        val a = running.copy(deviceState = DeviceState.Streaming, client = client())
        val b = a.copy(client = client().copy(bytesSent = 99_999, samplesPerSecond = 1.5e6), queueBytes = 1234)
        assertEquals(NotificationState.of(a, addresses), NotificationState.of(b, addresses))
    }

    @Test
    fun hostOf() {
        assertEquals("192.168.1.33", NotificationState.hostOf("192.168.1.33:50412"))
        assertEquals("fe80::1", NotificationState.hostOf("fe80::1:50412"))
    }

    @Test
    fun addressSelection() {
        fun ni(name: String, vararg ips: String, up: Boolean = true, loopback: Boolean = false, transport: Transport = Transport.UNKNOWN) =
            NetInterface(name, up = up, loopback = loopback, transport = transport, addresses = ips.map { InterfaceAddress(InetAddress.getByName(it), 24) })
        val a = NetAddresses.of(
            listOf(
                ni("lo", "127.0.0.1", loopback = true),
                ni("rmnet0", "100.64.1.2", "fe80::1", transport = Transport.MOBILE),
                ni("wlan0", "192.168.1.20", transport = Transport.LOCAL),
                ni("wlan1", "10.1.1.1", up = false),
                ni("wlan2", "192.168.43.1"), // the phone's hotspot
                ni("tun0", "10.8.0.2", transport = Transport.VPN),
            ),
        )
        assertEquals(listOf("10.8.0.2", "192.168.1.20", "192.168.43.1", "100.64.1.2"), a.all)
        assertEquals(listOf("192.168.1.20", "192.168.43.1"), a.local)
        assertEquals(a.local, a.served(ServerStatus()))
        assertEquals(a.all, a.served(ServerStatus(localNetworkOnly = false)))
        assertEquals(listOf("192.168.1.20:1234", "192.168.43.1:1234"), NetAddresses.listening(a.local, null, 1234))
        assertEquals(listOf("10.0.0.5:1234"), NetAddresses.listening(a.all, "10.0.0.5", 1234))
        assertEquals(listOf("[fe80::2]:1234"), NetAddresses.listening(a.all, "fe80::2", 1234))
    }

    @Test
    fun announcedOnlyWithAServedLocalAddress() {
        val both = PhoneAddresses(all = listOf("192.168.1.20", "100.64.1.2"), local = listOf("192.168.1.20"))
        val mobileOnly = PhoneAddresses(all = listOf("100.64.1.2"))
        assertTrue(both.announced(ServerStatus()))
        assertTrue(both.announced(ServerStatus(localNetworkOnly = false)))
        assertFalse(mobileOnly.announced(ServerStatus()))
        assertFalse(mobileOnly.announced(ServerStatus(localNetworkOnly = false)))
        // one fixed address: the announcement would name the Wi-Fi address
        fun bound(ip: String) = ServerStatus(bindAddress = ip, localNetworkOnly = false)
        assertTrue(both.announced(bound("192.168.1.20")))
        for (ip in listOf("100.64.1.2", "127.0.0.1", "fe80::2")) assertFalse(ip, both.announced(bound(ip)))
    }
}
