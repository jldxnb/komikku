package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class DownloadQueuePlannerTest {

    private val source = mockk<HttpSource>(relaxed = true)
    private val mangaA = Manga.create().copy(id = 1L, ogTitle = "Manga A", source = 10L)
    private val mangaB = Manga.create().copy(id = 2L, ogTitle = "Manga B", source = 20L)

    private fun chapter(id: Long, mangaId: Long = 1L) = Chapter.create().copy(
        id = id,
        mangaId = mangaId,
        name = "Ch $id",
        url = "/ch/$id",
    )

    @Test
    fun `starts download even when another manga has an ERROR item in queue`() {
        val otherError = Download(source, mangaB, chapter(99L, mangaId = 2L)).apply {
            status = Download.State.ERROR
        }

        val plan = DownloadQueuePlanner.planEnqueue(
            currentQueue = listOf(otherError),
            source = source,
            manga = mangaA,
            chaptersToQueue = listOf(chapter(1L), chapter(2L)),
            autoStart = true,
            isRunning = false,
            isPaused = false,
        )

        plan.shouldStart shouldBe true
        plan.addedEntries shouldHaveSize 2
        plan.updatedQueue shouldHaveSize 3
    }

    @Test
    fun `replaces already queued ERROR chapter with fresh QUEUE instance`() {
        val ch1 = chapter(1L)
        val ch2 = chapter(2L)
        val errored = Download(source, mangaA, ch1).apply {
            status = Download.State.ERROR
        }

        val plan = DownloadQueuePlanner.planEnqueue(
            currentQueue = listOf(errored),
            source = source,
            manga = mangaA,
            chaptersToQueue = listOf(ch1, ch2),
            autoStart = true,
            isRunning = true,
            isPaused = false,
        )

        plan.replacedEntries shouldHaveSize 1
        plan.updatedQueue[0] shouldNotBeSameInstanceAs errored
        plan.updatedQueue[0].status shouldBe Download.State.QUEUE
        plan.addedEntries.map { it.chapter.id } shouldBe listOf(2L)
        // Already running, so caller does not call DownloadJob.start again.
        plan.shouldStart shouldBe false
    }

    @Test
    fun `does not auto start when downloader is paused`() {
        val plan = DownloadQueuePlanner.planEnqueue(
            currentQueue = emptyList(),
            source = source,
            manga = mangaA,
            chaptersToQueue = listOf(chapter(1L)),
            autoStart = true,
            isRunning = false,
            isPaused = true,
        )

        plan.addedEntries shouldHaveSize 1
        plan.shouldStart shouldBe false
    }

    @Test
    fun `starts download when only previously errored chapter is re-selected`() {
        val ch1 = chapter(1L)
        val errored = Download(source, mangaA, ch1).apply {
            status = Download.State.ERROR
        }

        val plan = DownloadQueuePlanner.planEnqueue(
            currentQueue = listOf(errored),
            source = source,
            manga = mangaA,
            chaptersToQueue = listOf(ch1),
            autoStart = true,
            isRunning = false,
            isPaused = false,
        )

        plan.replacedEntries shouldHaveSize 1
        plan.addedEntries shouldHaveSize 0
        plan.updatedQueue[0] shouldNotBeSameInstanceAs errored
        plan.updatedQueue[0].status shouldBe Download.State.QUEUE
        plan.shouldStart shouldBe true
    }

    @Test
    fun `deduplicates incoming downloads against existing queue`() {
        val ch1 = chapter(1L)
        val ch2 = chapter(2L)
        val existing = Download(source, mangaA, ch1)
        val incoming = listOf(
            Download(source, mangaA, ch1),
            Download(source, mangaA, ch2),
            Download(source, mangaA, ch2),
        )

        val unique = DownloadQueuePlanner.deduplicateToAdd(listOf(existing), incoming)
        unique.map { it.chapter.id } shouldBe listOf(2L)
    }
}
