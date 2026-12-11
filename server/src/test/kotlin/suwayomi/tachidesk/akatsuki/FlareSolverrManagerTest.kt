package suwayomi.tachidesk.akatsuki

import suwayomi.tachidesk.akatsuki.flaresolverr.FlareSolverrManager
import suwayomi.tachidesk.akatsuki.flaresolverr.FlareSolverrManager.Platform
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlareSolverrManagerTest {
    @Test
    fun platformIsPickedFromOsAndArch() {
        assertEquals(Platform.LINUX_X64, FlareSolverrManager.platformFor("Linux", "amd64"))
        assertEquals(Platform.LINUX_X64, FlareSolverrManager.platformFor("linux", "x86_64"))
        assertEquals(Platform.WINDOWS_X64, FlareSolverrManager.platformFor("Windows 11", "amd64"))
        assertNull(FlareSolverrManager.platformFor("Linux", "aarch64"))
        assertNull(FlareSolverrManager.platformFor("Mac OS X", "x86_64"))
    }

    private val release =
        """
        {
          "tag_name": "v3.4.6",
          "name": "ignored",
          "assets": [
            { "name": "flaresolverr_windows_x64.zip", "browser_download_url": "https://example.com/w.zip", "size": 10 },
            {
              "name": "flaresolverr_linux_x64.tar.gz",
              "browser_download_url": "https://example.com/l.tar.gz",
              "size": 20,
              "digest": "sha256:abc"
            }
          ]
        }
        """.trimIndent()

    @Test
    fun releaseAssetMatchesPlatform() {
        val linux = FlareSolverrManager.parseRelease(release, Platform.LINUX_X64)
        assertEquals("v3.4.6", linux.tagName)
        assertEquals("https://example.com/l.tar.gz", linux.asset.downloadUrl)
        assertEquals(20, linux.asset.size)
        assertEquals("sha256:abc", linux.asset.digest)

        val windows = FlareSolverrManager.parseRelease(release, Platform.WINDOWS_X64)
        assertNull(windows.asset.digest)
    }

    @Test
    fun releaseWithoutAssetFails() {
        val body = """{ "tag_name": "v1", "assets": [] }"""
        assertFailsWith<IllegalStateException> { FlareSolverrManager.parseRelease(body, Platform.LINUX_X64) }
    }

    @Test
    fun versionDirectoryNamesCannotEscape() {
        assertEquals("v3.4.6", FlareSolverrManager.safeDirName("v3.4.6"))
        assertEquals(".._.._etc", FlareSolverrManager.safeDirName("../../etc"))
        assertEquals("_", FlareSolverrManager.safeDirName(".."))
        assertEquals("_", FlareSolverrManager.safeDirName(""))
        assertFalse(FlareSolverrManager.safeDirName("a/b\\c").contains('/'))
    }

    private fun zip(vararg entries: Pair<String, String>): File {
        val file = Files.createTempFile("fs", ".zip").toFile()
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (name, content) ->
                out.putNextEntry(ZipEntry(name))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun unzipExtractsFiles() {
        val dest = Files.createTempDirectory("fs-out").toFile()
        FlareSolverrManager.unzip(zip("flaresolverr/flaresolverr.exe" to "bin"), dest)
        assertEquals("bin", File(dest, "flaresolverr/flaresolverr.exe").readText())
    }

    @Test
    fun unzipRefusesPathTraversal() {
        val dest = Files.createTempDirectory("fs-out").toFile()
        assertFailsWith<IllegalStateException> { FlareSolverrManager.unzip(zip("../evil.txt" to "x"), dest) }
        assertFalse(File(dest.parentFile, "evil.txt").exists())
    }

    @Test
    fun sha256MatchesKnownValue() {
        val file = Files.createTempFile("fs", ".txt").toFile().apply { writeText("abc") }
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            FlareSolverrManager.sha256(file),
        )
        assertTrue(file.delete())
    }
}
