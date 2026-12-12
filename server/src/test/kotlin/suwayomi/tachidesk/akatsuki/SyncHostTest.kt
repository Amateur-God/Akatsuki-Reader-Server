package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.akatsuki.sync.SyncHost
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class SyncHostTest {
    @Test
    fun gzipBodiesAreInflatedAndPlainOnesKept() {
        val backup = ByteArray(5000) { (it % 7).toByte() }
        val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(backup) } }.toByteArray()
        assertArrayEquals(backup, SyncHost.readBody(gz.inputStream()))
        assertArrayEquals(backup, SyncHost.readBody(backup.inputStream()))
    }

    @Test
    fun etagFollowsTheContent() {
        val a = SyncHost.etagOf(byteArrayOf(1, 2, 3))
        assertEquals(a, SyncHost.etagOf(byteArrayOf(1, 2, 3)))
        assertNotEquals(a, SyncHost.etagOf(byteArrayOf(1, 2, 4)))
        assertTrue(a.startsWith("\"") && a.endsWith("\""))
    }

    @Test
    fun apiKeyMustMatchExactly() {
        assertTrue(SyncHost.keyMatches("abc", "abc"))
        assertFalse(SyncHost.keyMatches("abd", "abc"))
        assertFalse(SyncHost.keyMatches(null, "abc"))
        assertFalse(SyncHost.keyMatches("", "abc"))
    }
}
