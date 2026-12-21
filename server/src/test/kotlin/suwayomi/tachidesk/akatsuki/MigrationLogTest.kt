package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MigrationLogTest {
    private val to = MigrationLog.Place(2, "/new")

    @Test
    fun `entries are recorded in order and read after a seq`() {
        MigrationLog.useInMemory(emptyList())
        val first = MigrationLog.record(listOf(MigrationLog.Place(1, "/old")), to, now = 1000)
        val second = MigrationLog.record(listOf(MigrationLog.Place(3, "/a"), MigrationLog.Place(3, "/a"), to), to, now = 1000)
        assertEquals(listOf(1000L), first.map { it.seq })
        // same clock: still after the previous one; duplicates and moving onto itself are dropped
        assertEquals(listOf(1001L), second.map { it.seq })
        assertEquals(listOf("/a"), MigrationLog.since(1000).map { it.fromUrl })
        assertEquals(2, MigrationLog.since(null).size)
        assertTrue(MigrationLog.record(listOf(to), to, now = 2000).isEmpty())
    }

    @Test
    fun `old and surplus entries are dropped`() {
        val day = 24L * 60 * 60 * 1000
        val list =
            (1..2005).map { MigrationLog.Entry(it.toLong() * 1000, 1, "/$it", 2, "/n") }.toMutableList() +
                MigrationLog.Entry(40 * day, 1, "/new", 2, "/n")
        val pruned = list.toMutableList()
        MigrationLog.prune(pruned, now = 40 * day)
        assertEquals(listOf("/new"), pruned.map { it.fromUrl })

        val many = (1..2005).map { MigrationLog.Entry(it.toLong(), 1, "/$it", 2, "/n") }.toMutableList()
        MigrationLog.prune(many, now = 3000)
        assertEquals(2000, many.size)
        assertEquals("/6", many.first().fromUrl)
    }
}
