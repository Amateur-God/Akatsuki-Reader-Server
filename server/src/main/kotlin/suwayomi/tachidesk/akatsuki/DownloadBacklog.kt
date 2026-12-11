package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork additions: keep the download queue short.
 *
 * Adding a library downloads every chapter, which can mean tens of thousands of chapters. The download queue is sent
 * whole to every client that opens it (the web UI's download page froze on 43,000 entries) and errors on a broken
 * source touch every entry. So those chapters wait here instead, and only a few per source go into the queue at a
 * time. A source whose downloads are failing gets no more until its failures are retried or cleared.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.impl.download.model.DownloadState
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File
import kotlin.time.Duration.Companion.seconds

object DownloadBacklog {
    private val logger = KotlinLogging.logger {}
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val applicationDirs: ApplicationDirs by injectLazy()

    /** Chapters of one source in the queue at a time; the downloader takes one at a time per source anyway. */
    const val PER_SOURCE = 20

    /** Chapters in the queue at a time, over all sources. */
    const val QUEUE_LIMIT = 300

    data class Entry(
        val chapterId: Int,
        val sourceId: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<Int, Entry>()
    private var loaded = false
    private var refiller: Job? = null

    private val file by lazy { File(applicationDirs.dataRoot, "akatsuki-download-backlog.txt") }

    val size: Int
        get() = synchronized(lock) { load().size }

    /** Starts topping up the queue from the backlog. Called once at server start. */
    fun start() {
        if (refiller != null) return
        refiller =
            scope.launch {
                while (isActive) {
                    try {
                        refill()
                    } catch (e: Exception) {
                        logger.warn { "Download backlog: refill failed: ${e.message}" }
                    }
                    delay(10.seconds)
                }
            }
    }

    /** Adds chapters to the backlog, oldest first per manga. */
    fun add(chapterIds: Collection<Int>) {
        val found = entriesFor(chapterIds)
        if (found.isEmpty()) return
        synchronized(lock) {
            val backlog = load()
            found.forEach { backlog.putIfAbsent(it.chapterId, it) }
            save()
        }
        logger.info { "Download backlog: ${found.size} chapters waiting to be queued ($size in total)" }
    }

    /**
     * Splits a restored queue: returns the chapters to queue now and keeps the rest in the backlog. Queues saved before
     * the backlog existed can hold every chapter of the library.
     */
    fun keepForQueue(chapterIds: List<Int>): List<Int> {
        if (chapterIds.size <= QUEUE_LIMIT) return chapterIds
        val found = entriesFor(chapterIds)
        val now = select(found, emptyMap(), emptySet(), PER_SOURCE, QUEUE_LIMIT)
        val later = found - now.toSet()
        synchronized(lock) {
            val backlog = load()
            later.forEach { backlog.putIfAbsent(it.chapterId, it) }
            save()
        }
        logger.info { "Download backlog: restored ${now.size} chapters to the queue, ${later.size} wait in the backlog" }
        return now.map { it.chapterId }
    }

    private fun refill() {
        if (synchronized(lock) { load().isEmpty() }) return

        val queue = DownloadManager.getStatus().queue
        if (queue.size >= QUEUE_LIMIT) return
        val queuedPerSource = queue.groupingBy { it.sourceId }.eachCount()
        val failingSources = queue.filter { it.state == DownloadState.Error }.map { it.sourceId }.toSet()

        val picked =
            synchronized(lock) {
                val backlog = load()
                select(backlog.values, queuedPerSource, failingSources, PER_SOURCE, QUEUE_LIMIT - queue.size)
                    .onEach { backlog.remove(it.chapterId) }
                    .also { if (it.isNotEmpty()) save() }
            }
        if (picked.isEmpty()) return

        val wanted = stillWanted(picked.map { it.chapterId })
        if (wanted.isNotEmpty()) DownloadManager.enqueue(wanted)
        logger.debug { "Download backlog: queued ${wanted.size} chapters, $size still waiting" }
    }

    /**
     * Picks backlog entries in order, so that no source has more than [perSource] chapters queued, sources in
     * [failingSources] get none, and at most [limit] are picked.
     */
    internal fun select(
        backlog: Collection<Entry>,
        queuedPerSource: Map<Long, Int>,
        failingSources: Set<Long>,
        perSource: Int,
        limit: Int,
    ): List<Entry> {
        if (limit <= 0) return emptyList()
        val counts = queuedPerSource.toMutableMap()
        val picked = mutableListOf<Entry>()
        for (entry in backlog) {
            if (entry.sourceId in failingSources) continue
            val count = counts[entry.sourceId] ?: 0
            if (count >= perSource) continue
            counts[entry.sourceId] = count + 1
            picked += entry
            if (picked.size >= limit) break
        }
        return picked
    }

    /** The chapters that still exist, are not downloaded, and whose manga is still in someone's library. */
    private fun stillWanted(chapterIds: List<Int>): List<Int> =
        transaction {
            val inLibrary =
                MangaUserTable
                    .select(MangaUserTable.manga)
                    .where { MangaUserTable.inLibrary eq true }
                    .map { it[MangaUserTable.manga].value }
                    .toSet()
            ChapterTable
                .select(ChapterTable.id, ChapterTable.manga)
                .where { (ChapterTable.id inList chapterIds) and (ChapterTable.isDownloaded eq false) }
                .filter { it[ChapterTable.manga].value in inLibrary }
                .map { it[ChapterTable.id].value }
        }.let { wanted -> chapterIds.filter { it in wanted.toSet() } }

    /** Looks up each chapter's source, ordered by manga and then oldest chapter first. */
    private fun entriesFor(chapterIds: Collection<Int>): List<Entry> {
        if (chapterIds.isEmpty()) return emptyList()
        return chapterIds
            .chunked(10_000)
            .flatMap { chunk ->
                transaction {
                    (ChapterTable innerJoin MangaTable)
                        .selectAll()
                        .where { ChapterTable.id inList chunk }
                        .map {
                            Triple(
                                it[ChapterTable.manga].value,
                                it[ChapterTable.sourceOrder],
                                Entry(it[ChapterTable.id].value, it[MangaTable.sourceReference]),
                            )
                        }
                }
            }.sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.third }
    }

    private fun load(): LinkedHashMap<Int, Entry> {
        if (loaded) return entries
        loaded = true
        if (!file.exists()) return entries
        try {
            file.forEachLine { line ->
                val parts = line.split(',')
                val chapterId = parts.getOrNull(0)?.toIntOrNull() ?: return@forEachLine
                val sourceId = parts.getOrNull(1)?.toLongOrNull() ?: return@forEachLine
                entries[chapterId] = Entry(chapterId, sourceId)
            }
        } catch (e: Exception) {
            logger.warn { "Download backlog: could not read ${file.name}: ${e.message}" }
        }
        return entries
    }

    private fun save() {
        try {
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.bufferedWriter().use { writer ->
                entries.values.forEach { writer.write("${it.chapterId},${it.sourceId}\n") }
            }
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        } catch (e: Exception) {
            logger.warn { "Download backlog: could not save ${file.name}: ${e.message}" }
        }
    }
}
