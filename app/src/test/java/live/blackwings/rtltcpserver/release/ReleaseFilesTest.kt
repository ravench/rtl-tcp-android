// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.release

import live.blackwings.rtltcpserver.ui.AboutLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The store texts fit the stores' limits, and the licence texts in the APK are the real ones. */
class ReleaseFilesTest {
    // Gradle runs unit tests in the module directory
    private val root: File = File("").absoluteFile.let { if (File(it, "fastlane").isDirectory) it else it.parentFile!! }
    private val listing = File(root, "fastlane/metadata/android/en-US")

    private fun length(name: String): Int {
        val text = File(listing, name).readText().trim()
        assertTrue("$name is empty", text.isNotEmpty())
        return text.codePointCount(0, text.length)
    }

    @Test
    fun storeTextsFit() {
        assertTrue(length("title.txt") <= 30)
        assertTrue(length("short_description.txt") <= 80)
        assertTrue(length("full_description.txt") <= 4000)
    }

    @Test
    fun currentVersionHasAChangelogThatFits() {
        val code = Regex("""versionCode = (\d+)""").find(File(root, "app/build.gradle.kts").readText())!!.groupValues[1]
        assertTrue(length("changelogs/$code.txt") <= 500)
    }

    @Test
    fun licenceTextsInTheApkMatchTheSources() {
        val assets = File(root, "app/src/main/assets")
        for ((name, path) in AboutLinks.LICENCES) assertTrue(name, File(assets, path).length() > 5_000)
        assertEquals(File(root, "LICENSE").readText(), File(assets, "licences/GPL-2.0.txt").readText())
        assertEquals(File(root, "third_party/libusb/COPYING").readText(), File(assets, "licences/LGPL-2.1.txt").readText())
    }

    @Test
    fun privacyPolicyIsWhereTheAppLinksTo() {
        assertTrue(AboutLinks.PRIVACY.endsWith("/blob/main/PRIVACY.md"))
        assertTrue(File(root, "PRIVACY.md").readText().contains("# Privacy policy"))
    }
}
