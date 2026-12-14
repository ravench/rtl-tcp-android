// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RtlSdrIdsTest {
    /** Unit tests run in the module directory; look upwards for the repository file. */
    private fun repoFile(path: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile
        }
        throw AssertionError("$path not found")
    }

    private fun cTable(): List<Pair<Int, Int>> {
        val c = repoFile("third_party/rtl-sdr-blog/src/librtlsdr.c").readText()
        val table = Regex("""known_devices\[\]\s*=\s*\{(.*?)\n\};""", RegexOption.DOT_MATCHES_ALL)
            .find(c)!!.groupValues[1]
        return Regex("""\{\s*0x([0-9a-fA-F]{4}),\s*0x([0-9a-fA-F]{4}),""").findAll(table)
            .map { it.groupValues[1].toInt(16) to it.groupValues[2].toInt(16) }.toList()
    }

    private fun xmlFilter(): List<Pair<Int, Int>> {
        val xml = repoFile("app/src/main/res/xml/device_filter.xml").readText()
        return Regex("""<usb-device\s+vendor-id="(\d+)"\s+product-id="(\d+)"""").findAll(xml)
            .map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }.toList()
    }

    @Test
    fun kotlinListMatchesTheCTable() {
        val c = cTable()
        assertEquals(42, c.size) // update together with the vendored librtlsdr
        assertEquals(c, RtlSdrIds.ALL)
    }

    @Test
    fun deviceFilterMatchesTheKotlinList() {
        assertEquals(RtlSdrIds.ALL, xmlFilter())
    }

    @Test
    fun lookup() {
        assertTrue(RtlSdrIds.isKnown(0x0bda, 0x2838))
        assertFalse(RtlSdrIds.isKnown(0x0bda, 0x8153))
    }

    @Test
    fun stickNames() {
        assertEquals("Realtek RTL2838UHIDIR", UsbSticks.stickName("Realtek", "RTL2838UHIDIR"))
        assertEquals("RTLSDRBlog Blog V4", UsbSticks.stickName("RTLSDRBlog", "Blog V4"))
        assertEquals("Realtek RTL2832U", UsbSticks.stickName("Realtek", "Realtek RTL2832U"))
        assertEquals("RTL2838UHIDIR", UsbSticks.stickName(null, "RTL2838UHIDIR"))
        assertEquals("Realtek", UsbSticks.stickName(" Realtek ", ""))
        assertEquals("RTL2832U stick", UsbSticks.stickName(null, null))
    }
}
