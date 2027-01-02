package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.online.HttpSource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

// KMK -->
/**
 * Pure queue-state transition rules used by [Downloader.queueChapters] and [Downloader.addAllToQueue]
 * so retry/dedup/autostart logic can be verified directly on the JVM.
 */
internal object DownloadQueuePlanner {

    data class QueuePlan(
        val updatedQueue: List<Download>,
        val replacedEntries: List<Download>,
        val addedEntries: List<Download>,
        val shouldStart: Boolean,
    )

    fun planEnqueue(
        currentQueue: List<Download>,
        source: HttpSource,
        manga: Manga,
        chaptersToQueue: List<Chapter>,
        autoStart: Boolean,
        isRunning: Boolean,
        isPaused: Boolean,
    ): QueuePlan {
        val selectedIds = chaptersToQueue.mapTo(HashSet()) { it.id }
        val replacedEntries = mutableListOf<Download>()

        // Replace already-queued ERROR downloads with fresh QUEUE instances so stale pages/imageUrl
        // are cleared and activeDownloadsFlow emits a new list even when downloader is already running.
        val afterReplace = currentQueue.map { existing ->
            if (existing.chapter.id in selectedIds && existing.status == Download.State.ERROR) {
                Download(source, manga, existing.chapter).apply {
                    status = Download.State.QUEUE
                }.also { replacedEntries += it }
            } else {
                existing
            }
        }

        val existingIds = afterReplace.mapTo(HashSet()) { it.chapter.id }
        val addedEntries = chaptersToQueue
            .filter { it.id !in existingIds }
            .distinctBy { it.id }
            .map { chapter ->
                Download(source, manga, chapter).apply {
                    status = Download.State.QUEUE
                }
            }

        val updatedQueue = if (addedEntries.isEmpty()) afterReplace else afterReplace + addedEntries
        val hasQueued = updatedQueue.any { it.status == Download.State.QUEUE }
        val shouldStart = autoStart && hasQueued && !isRunning && !isPaused

        return QueuePlan(
            updatedQueue = updatedQueue,
            replacedEntries = replacedEntries,
            addedEntries = addedEntries,
            shouldStart = shouldStart,
        )
    }

    fun deduplicateToAdd(
        currentQueue: List<Download>,
        incoming: List<Download>,
    ): List<Download> {
        val existingIds = currentQueue.mapTo(HashSet()) { it.chapter.id }
        return incoming.filter { it.chapter.id !in existingIds }.distinctBy { it.chapter.id }
    }
}
// KMK <--
