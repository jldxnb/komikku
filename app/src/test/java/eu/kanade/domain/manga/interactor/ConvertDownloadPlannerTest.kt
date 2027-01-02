package eu.kanade.domain.manga.interactor

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class ConvertDownloadPlannerTest {

    private fun chapter(
        id: Long,
        name: String,
        url: String = "/ch/$id",
        read: Boolean = false,
        bookmark: Boolean = false,
        lastPageRead: Long = 0L,
    ) = Chapter.create().copy(
        id = id,
        mangaId = 1L,
        name = name,
        url = url,
        read = read,
        bookmark = bookmark,
        lastPageRead = lastPageRead,
    )

    @Test
    fun `prevents two chapters from claiming the same physical source file`() {
        val ch1 = chapter(1L, "Chapter 1", url = "/a")
        val ch2 = chapter(2L, "Chapter 1", url = "/b")
        val disk = listOf(ConvertDownloadPlanner.DiskEntry(name = "Chapter 1.cbz", isDirectory = false))

        val result = ConvertDownloadPlanner.matchChapters(
            chapters = listOf(ch1, ch2),
            diskEntries = disk,
            disallowNonAscii = false,
            validNamesFor = { listOf("Chapter 1.cbz") },
        )

        result.matched shouldHaveSize 1
        result.matched[0].chapter.id shouldBe 1L
        result.undownloaded.map { it.id } shouldBe listOf(2L)
        result.skippedSharedSourceCount shouldBe 1
    }

    @Test
    fun `avoids case-insensitive target filename collisions`() {
        val ch1 = chapter(1L, "Chapter 1")
        val ch2 = chapter(2L, "chapter 1")
        val disk = listOf(
            ConvertDownloadPlanner.DiskEntry(name = "Chapter 1.cbz", isDirectory = false),
            ConvertDownloadPlanner.DiskEntry(name = "chapter 1.cbz", isDirectory = false),
        )

        val result = ConvertDownloadPlanner.matchChapters(
            chapters = listOf(ch1, ch2),
            diskEntries = disk,
            disallowNonAscii = false,
            validNamesFor = { listOf("${it.name}.cbz") },
        )

        result.matched shouldHaveSize 2
        val targetKeys = result.matched.map { it.targetFileName.lowercase() }.toSet()
        targetKeys shouldHaveSize 2
        result.matched[1].targetFileName shouldBe "chapter 1_2.cbz"
    }

    @Test
    fun `counts undownloaded chapters with reading progress or bookmarks`() {
        val ch1 = chapter(1L, "Ch 1", read = true)
        val ch2 = chapter(2L, "Ch 2", bookmark = true)
        val ch3 = chapter(3L, "Ch 3", lastPageRead = 5L)
        val ch4 = chapter(4L, "Ch 4")
        val ch5 = chapter(5L, "Ch 5")
        val disk = listOf(ConvertDownloadPlanner.DiskEntry(name = "Ch 5.cbz", isDirectory = false))

        val result = ConvertDownloadPlanner.matchChapters(
            chapters = listOf(ch1, ch2, ch3, ch4, ch5),
            diskEntries = disk,
            disallowNonAscii = false,
            validNamesFor = { listOf("${it.name}.cbz") },
        )

        result.matched.map { it.chapter.id } shouldBe listOf(5L)
        result.undownloaded shouldHaveSize 4
        result.undownloadedWithProgressCount shouldBe 3
    }
}
