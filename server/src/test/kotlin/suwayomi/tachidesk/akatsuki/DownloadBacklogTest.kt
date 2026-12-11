package suwayomi.tachidesk.akatsuki

import suwayomi.tachidesk.akatsuki.DownloadBacklog.Entry
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadBacklogTest {
    private val backlog = (1..10).map { Entry(it, 1L) } + (11..20).map { Entry(it, 2L) }

    @Test
    fun capsEachSourceAndKeepsTheOrder() {
        val picked = DownloadBacklog.select(backlog, emptyMap(), emptySet(), perSource = 3, limit = 100)
        assertEquals(listOf(1, 2, 3, 11, 12, 13), picked.map { it.chapterId })
    }

    @Test
    fun countsWhatIsAlreadyQueued() {
        val picked = DownloadBacklog.select(backlog, mapOf(1L to 2), emptySet(), perSource = 3, limit = 100)
        assertEquals(listOf(1, 11, 12, 13), picked.map { it.chapterId })
    }

    @Test
    fun skipsFailingSources() {
        val picked = DownloadBacklog.select(backlog, emptyMap(), setOf(1L), perSource = 3, limit = 100)
        assertEquals(listOf(11, 12, 13), picked.map { it.chapterId })
    }

    @Test
    fun stopsAtTheLimit() {
        assertEquals(2, DownloadBacklog.select(backlog, emptyMap(), emptySet(), perSource = 3, limit = 2).size)
        assertEquals(0, DownloadBacklog.select(backlog, emptyMap(), emptySet(), perSource = 3, limit = 0).size)
    }
}
