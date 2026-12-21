// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.settings

import live.blackwings.rtltcpserver.settings.SettingsValidation as V
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsValidationTest {
    private fun <T> ok(v: T) = Parsed.Ok(v)
    private fun bad(e: SettingError) = Parsed.Invalid(e)

    @Test
    fun port() {
        assertEquals(ok(1234), V.port(" 1234 "))
        assertEquals(ok(1024), V.port("1024"))
        assertEquals(ok(65535), V.port("65535"))
        assertEquals(bad(SettingError.PORT_RANGE), V.port("80"))
        assertEquals(bad(SettingError.PORT_RANGE), V.port("65536"))
        assertEquals(bad(SettingError.NOT_A_NUMBER), V.port("12a"))
        assertEquals(bad(SettingError.NOT_A_NUMBER), V.port(""))
    }

    @Test
    fun bindAddress() {
        assertEquals(ok(""), V.bindAddress("  "))
        assertEquals(ok("192.168.1.20"), V.bindAddress("192.168.1.20"))
        assertEquals(ok("fe80::1"), V.bindAddress("fe80::1"))
        assertEquals(ok("::"), V.bindAddress("::"))
        assertEquals(ok("2001:db8:0:0:0:0:0:1"), V.bindAddress("2001:db8:0:0:0:0:0:1"))
        for (s in listOf("192.168.1", "192.168.1.256", "192.168.01.2", "phone.local", "1.2.3.4.5", "1::2::3", "12345::")) {
            assertEquals(s, bad(SettingError.ADDRESS_SYNTAX), V.bindAddress(s))
        }
    }

    @Test
    fun frequency() {
        assertEquals(ok(100_000_000L), V.frequencyMhz("100"))
        assertEquals(ok(433_920_000L), V.frequencyMhz("433.92"))
        assertEquals(ok(1_090_000_000L), V.frequencyMhz("1090,000"))
        assertEquals(ok(4_294_967_295L), V.frequencyMhz("4294.967295"))
        assertEquals(bad(SettingError.FREQUENCY_RANGE), V.frequencyMhz("4294.968"))
        assertEquals(bad(SettingError.FREQUENCY_RANGE), V.frequencyMhz("0"))
        assertEquals(bad(SettingError.NOT_A_NUMBER), V.frequencyMhz("abc"))
    }

    @Test
    fun sampleRate() {
        assertEquals(ok(2_400_000), V.sampleRateMsps("2.4"))
        assertEquals(ok(240_000), V.sampleRateMsps("0.24"))
        assertEquals(ok(3_200_000), V.sampleRateMsps("3.2"))
        assertEquals(ok(900_001), V.sampleRateMsps("0.900001"))
        assertEquals(bad(SettingError.SAMPLE_RATE_RANGE), V.sampleRateMsps("0.9"))
        assertEquals(bad(SettingError.SAMPLE_RATE_RANGE), V.sampleRateMsps("0.225"))
        assertEquals(bad(SettingError.SAMPLE_RATE_RANGE), V.sampleRateMsps("0.5"))
        assertEquals(bad(SettingError.SAMPLE_RATE_RANGE), V.sampleRateMsps("3.3"))
        assertEquals(bad(SettingError.SAMPLE_RATE_RANGE), V.sampleRateMsps("99999999"))
        assertEquals(bad(SettingError.NOT_A_NUMBER), V.sampleRateMsps(""))
        assertTrue(V.SAMPLE_RATE_CHOICES.all { V.isValidSampleRate(it) })
    }

    @Test
    fun gain() {
        assertEquals(ok(null), V.gainDb(""))
        assertEquals(ok(null), V.gainDb("Auto"))
        assertEquals(ok(496), V.gainDb("49.6"))
        assertEquals(ok(0), V.gainDb("0"))
        assertEquals(ok(-10), V.gainDb("-1"))
        assertEquals(bad(SettingError.GAIN_RANGE), V.gainDb("61"))
        assertEquals(bad(SettingError.NOT_A_NUMBER), V.gainDb("loud"))
    }

    @Test
    fun formatting() {
        assertEquals("100", V.formatMhz(100_000_000))
        assertEquals("433.92", V.formatMhz(433_920_000))
        assertEquals("1.92", V.formatMsps(1_920_000))
        assertEquals("49.6", V.formatDb(496))
        assertEquals("0", V.formatDb(0))
        assertEquals("", V.formatDb(null))
    }

    @Test
    fun ipv4Literal() {
        assertTrue(V.isIpv4Literal("0.0.0.0"))
        assertFalse(V.isIpv4Literal("1.2.3.-4"))
    }

    @Test
    fun allNetworksIsAnExplicitChoice() {
        for (s in listOf(ServerSettings.ALL_NETWORKS, "::", "0:0:0:0:0:0:0:0", "::0", "::ffff:0.0.0.0")) {
            val c = ServerSettings(bindAddress = s).toConfig()
            assertTrue(s, V.isAllNetworks(s))
            assertEquals(s, null, c.bindAddress)
            assertFalse(s, c.localNetworkOnly)
        }
        for (s in listOf("", " ", "192.168.1.20", "::1", "phone.local")) assertFalse(s, V.isAllNetworks(s))
        val one = ServerSettings(bindAddress = "192.168.1.20").toConfig()
        assertEquals("192.168.1.20", one.bindAddress)
        assertFalse(one.localNetworkOnly) // one address serves whoever reaches it
    }

    @Test
    fun configFromSettings() {
        val c = ServerSettings(port = 5555, bindAddress = "", startGainTenthsDb = 300).toConfig()
        assertEquals(5555, c.port)
        // empty, the default: every interface, but only the local network is served
        assertEquals("", ServerSettings().bindAddress)
        assertEquals(null, c.bindAddress)
        assertTrue(c.localNetworkOnly)
        assertEquals(300, c.startGain)
        assertEquals(true, c.readWhileIdle) // keep streaming is the default
        assertEquals(false, ServerSettings(keepStreaming = false).toConfig().readWhileIdle)
    }
}
