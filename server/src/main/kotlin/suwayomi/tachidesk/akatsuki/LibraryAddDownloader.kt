package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork additions: download every chapter of a manga when it is added to the library.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.Chapter
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.model.table.MangaUserTable

object LibraryAddDownloader {
    private val logger = KotlinLogging.logger {}

    // background work, behind what the user is waiting for (see SourceGate)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + RequestLane.element(Lane.BACKGROUND))

    /**
     * Returns the ids from [mangaIds] that are currently in [userId]'s library.
     * Call it before a library change to know which manga are newly added afterwards.
     */
    fun inLibrary(
        userId: Int,
        mangaIds: List<Int>,
    ): Set<Int> {
        if (mangaIds.isEmpty()) return emptySet()
        return transaction {
            MangaUserTable
                .select(MangaUserTable.manga)
                .where {
                    (MangaUserTable.user eq userId) and
                        (MangaUserTable.manga inList mangaIds) and
                        (MangaUserTable.inLibrary eq true)
                }.map { it[MangaUserTable.manga].value }
                .toSet()
        }
    }

    /** Queues all chapters of the manga that just entered [userId]'s library. Runs in the background. */
    fun onAdded(
        userId: Int,
        mangaIds: Collection<Int>,
    ) {
        if (mangaIds.isEmpty() || !AkatsukiSettings.value.downloadAllChaptersOnLibraryAdd) return

        scope.launch {
            mangaIds.forEach { mangaId ->
                try {
                    // A manga the app added before anyone opened it here has no chapters yet (its details are only
                    // fetched later, in the background): fetch them now, or there is nothing to queue.
                    val chapters =
                        Chapter.getChapterList(mangaId, onlineFetch = false).ifEmpty {
                            Chapter.getChapterList(mangaId, onlineFetch = true)
                        }
                    // oldest first, so reading can start while the rest downloads
                    val chapterIds = chapters.sortedBy { it.index }.map { it.id }
                    // the backlog feeds them to the queue a few at a time; the whole library at once froze the web UI
                    val toDownload = DownloadManager.enqueue(userId, chapterIds, addToQueue = false)
                    DownloadBacklog.add(toDownload)
                    logger.info { "Library add: ${toDownload.size}/${chapterIds.size} chapters of manga $mangaId to download" }
                } catch (e: Exception) {
                    logger.error(e) { "Library add: failed to queue chapters of manga $mangaId" }
                }
            }
        }
    }

    /** Downloads the manga of [mangaIds] that are in the library now but were not in [before]. */
    fun onAddedSince(
        userId: Int,
        mangaIds: List<Int>,
        before: Set<Int>,
    ) {
        if (!AkatsukiSettings.value.downloadAllChaptersOnLibraryAdd) return
        onAdded(userId, inLibrary(userId, mangaIds) - before)
    }
}
