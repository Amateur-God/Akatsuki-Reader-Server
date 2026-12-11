package suwayomi.tachidesk.manga.impl.download

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.LocalSource
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.akatsuki.DownloadFailures
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallenges
import suwayomi.tachidesk.manga.impl.ChapterDownloadHelper
import suwayomi.tachidesk.manga.impl.chapter.getChapterDownloadReadyById
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Downloading
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Finished
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdate
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.ERROR
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.FINISHED
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.PAUSED
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.PROGRESS
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.STOPPED
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import java.util.concurrent.CopyOnWriteArrayList

class Downloader(
    private val scope: CoroutineScope,
    val sourceId: Long,
    private val downloadQueue: CopyOnWriteArrayList<DownloadQueueItem>,
    private val notifier: (immediate: Boolean, download: DownloadUpdate?) -> Unit,
    private val onComplete: () -> Unit,
    private val onDownloadFinished: () -> Unit,
) {
    companion object {
        private const val MAX_RETRIES = 3
    }

    private val logger = KotlinLogging.logger("${Downloader::class.java.name} source($sourceId)")

    private var job: Job? = null

    // Akatsuki: back-off state for this source; reset when a chapter downloads
    private var rateLimitStrikes = 0
    private var failedChaptersInARow = 0
    private val availableSourceDownloads
        get() = downloadQueue.filter { it.sourceId == sourceId }

    class StopDownloadException : Exception("Cancelled download")

    class PauseDownloadException : Exception("Pause download")

    class EmptyChapterException : Exception("Chapter does not have any pages to download")

    private fun notify(
        immediate: Boolean,
        update: DownloadUpdate? = null,
    ) {
        val isDownloadCanceled = !downloadQueue.contains(update?.downloadQueueItem)
        if (isDownloadCanceled) {
            return
        }

        notifier(immediate, update)
    }

    private fun notify(
        immediate: Boolean,
        type: DownloadUpdateType,
        download: DownloadQueueItem?,
    ) {
        notify(immediate, download?.let { DownloadUpdate(type, download, downloadQueue.indexOf(download)) })
    }

    private suspend fun step(
        type: DownloadUpdateType,
        download: DownloadQueueItem?,
        immediate: Boolean,
    ) {
        notify(immediate, type, download)
        currentCoroutineContext().ensureActive()
        if (download != null && download != availableSourceDownloads.firstOrNull { it.state != Error }) {
            if (download in downloadQueue) {
                throw PauseDownloadException()
            } else {
                throw StopDownloadException()
            }
        }
    }

    val isActive
        get() = job?.isActive == true

    fun start() {
        if (!isActive) {
            job =
                scope
                    .launch {
                        run()
                    }.also { job ->
                        job.invokeOnCompletion {
                            if (it !is CancellationException) {
                                logger.debug { "completed" }
                                onComplete()
                            }
                        }
                    }
            logger.debug { "started" }
            notify(false)
        }
    }

    suspend fun stop() {
        job?.cancelAndJoin()
        logger.debug { "stopped" }
    }

    private fun finishDownload(
        logger: KLogger,
        download: DownloadQueueItem,
    ) {
        notify(true, FINISHED, download)
        downloadQueue -= download
        onDownloadFinished()
        logger.debug { "finished" }
    }

    /** Akatsuki: marks this source's remaining downloads as failed so the loop stops trying them. */
    private fun pauseSource(
        download: DownloadQueueItem,
        message: String,
    ) {
        availableSourceDownloads
            .filter { it === download || it.state == Queued || it.state == Error }
            .forEach {
                it.tries = MAX_RETRIES
                it.errorMessage = message
                it.state = Error
                notify(false, ERROR, it)
            }
    }

    private suspend fun run() {
        while (downloadQueue.isNotEmpty() && currentCoroutineContext().isActive) {
            val download =
                availableSourceDownloads.firstOrNull {
                    (it.state == Queued || it.state == Finished || (it.state == Error && it.tries < MAX_RETRIES))
                } ?: break

            val logContext = "${logger.name} - downloadChapter($download))"
            val downloadLogger = KotlinLogging.logger(logContext)

            // Skip local source downloads
            if (sourceId == LocalSource.ID) {
                finishDownload(downloadLogger, download)
                continue
            }

            downloadLogger.debug { "start" }

            // handle cases were the downloader was stopped before the finished download could be removed from the queue
            // otherwise, it will create an endless loop, due to never removing the finished chapter and thinking that the
            // current download chapter was moved down in the queue
            if (download.state == Finished) {
                finishDownload(downloadLogger, download)
                break
            }

            try {
                download.state = Downloading
                download.errorMessage = null
                step(PROGRESS, download, true)

                val chapter = getChapterDownloadReadyById(0, download.chapterId)

                if (chapter.pageCount <= 0) {
                    throw EmptyChapterException()
                }

                download.pageCount = chapter.pageCount

                ChapterDownloadHelper.download(download.mangaId, download.chapterId, download, scope) { downloadChapter, immediate ->
                    step(PROGRESS, downloadChapter, immediate)
                }
                download.state = Finished
                transaction {
                    // Mark it as downloaded for those who requested it
                    val requestingUserIds =
                        ChapterUserTable
                            .select(ChapterUserTable.user)
                            .where {
                                (ChapterUserTable.chapter eq download.chapterId) and
                                    (ChapterUserTable.isDownloadRequested eq true)
                            }.map { it[ChapterUserTable.user].value }

                    if (requestingUserIds.isNotEmpty()) {
                        ChapterTable.update({ (ChapterTable.id eq download.chapterId) }) {
                            it[isDownloaded] = true
                        }

                        ChapterUserTable.update(
                            {
                                (ChapterUserTable.chapter eq download.chapterId) and
                                    (ChapterUserTable.user inList requestingUserIds)
                            },
                        ) {
                            it[ChapterUserTable.isDownloaded] = true
                        }
                    }
                }
                rateLimitStrikes = 0
                failedChaptersInARow = 0
                finishDownload(downloadLogger, download)
            } catch (e: CancellationException) {
                downloadLogger.debug { "Downloader was stopped" }
                availableSourceDownloads.filter { it.state == Downloading }.forEach { it.state = Queued }
                notify(false, STOPPED, download)
            } catch (e: StopDownloadException) {
                downloadLogger.debug { "Download was dequeued" }
            } catch (e: PauseDownloadException) {
                downloadLogger.debug { "paused" }
                download.state = Queued
                notify(false, PAUSED, download)
            } catch (e: EmptyChapterException) {
                downloadLogger.warn { "failed: ${e.message}" }
                download.tries = MAX_RETRIES
                download.errorMessage = e.message ?: e::class.simpleName
                download.state = Error
                notify(false, ERROR, download)
            } catch (e: Exception) {
                // Akatsuki: a Cloudflare check waits for a human, so retrying only repeats the failure. Park this
                // source's queue as errors; solving the check re-queues failed downloads (CloudflareChallenges).
                // Akatsuki: a block page gets the same treatment, but nothing re-queues it: the user retries later.
                val challenge = CloudflareChallenges.challengeIn(e)
                val block = CloudflareChallenges.blockedIn(e)
                if (challenge != null || block != null) {
                    val message =
                        if (block != null) {
                            "${block.host} has blocked this server"
                        } else {
                            "Cloudflare check needed for ${challenge!!.host}"
                        }
                    downloadLogger.info { "$message; paused this source's downloads" }
                    pauseSource(download, message)
                    break
                }
                // Akatsuki: a captcha needs someone at a browser (never true on a server), so retrying only repeats it
                if (DownloadFailures.needsInteraction(e)) {
                    val message = "Source wants a captcha solved, which the server cannot show; retry the downloads later"
                    downloadLogger.info { "$message; paused this source's downloads" }
                    pauseSource(download, message)
                    break
                }
                // Akatsuki: the source asked us to slow down, so wait before the next try
                if (DownloadFailures.isRateLimited(e)) {
                    rateLimitStrikes++
                    if (rateLimitStrikes > DownloadFailures.RATE_LIMIT_STRIKES_LIMIT) {
                        val message = "Source keeps rate limiting this server (HTTP 429); retry the downloads later"
                        downloadLogger.info { "$message; paused this source's downloads" }
                        pauseSource(download, message)
                        break
                    }
                    val wait = DownloadFailures.rateLimitWait(rateLimitStrikes)
                    downloadLogger.info { "rate limited by source (HTTP 429); waiting $wait before the next download" }
                    download.errorMessage = "Rate limited by source, retrying in $wait"
                    download.state = Queued
                    notify(false, PROGRESS, download)
                    delay(wait)
                    continue
                }
                // Akatsuki: one line per failure; the stack trace only at debug level
                downloadLogger.warn { "failed (try ${download.tries + 1}/$MAX_RETRIES): ${DownloadFailures.summary(e)}" }
                downloadLogger.debug(e) { "failure details" }
                download.tries++
                download.errorMessage = e.message ?: e::class.simpleName
                download.state = Queued
                if (download.tries >= MAX_RETRIES) {
                    download.state = Error
                    notify(false, ERROR, download)
                    // Akatsuki: when chapter after chapter fails, the source is down; stop instead of trying them all
                    failedChaptersInARow++
                    if (failedChaptersInARow >= DownloadFailures.FAILED_CHAPTERS_LIMIT) {
                        val message = "$failedChaptersInARow chapters failed in a row (${DownloadFailures.summary(e)})"
                        downloadLogger.info { "$message; paused this source's downloads" }
                        pauseSource(download, message)
                        break
                    }
                }
            }
        }
    }
}
