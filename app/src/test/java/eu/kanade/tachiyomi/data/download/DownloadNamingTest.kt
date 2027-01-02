package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldEndWith
import org.junit.jupiter.api.Test

class DownloadNamingTest {

    @Test
    fun `keeps short manga and source names identical to legacy format`() {
        val shortTitle = "One Piece 海贼王"
        DownloadNaming.mangaDirName(shortTitle, disallowNonAscii = false) shouldBe
            DiskUtil.buildValidFilename(shortTitle, disallowNonAscii = false)

        val shortSource = "MangaDex (EN)"
        DownloadNaming.sourceDirName(shortSource, disallowNonAscii = false) shouldBe
            DiskUtil.buildValidFilename(shortSource, disallowNonAscii = false)
    }

    @Test
    fun `shortens overly long manga titles with distinct stable hashes`() {
        val commonPrefix = "超长漫画标题测试".repeat(8) // 192 UTF-8 bytes
        val titleA = "${commonPrefix}第一卷"
        val titleB = "${commonPrefix}第二卷"

        val dirA = DownloadNaming.mangaDirName(titleA, disallowNonAscii = false)
        val dirB = DownloadNaming.mangaDirName(titleB, disallowNonAscii = false)

        dirA.toByteArray(Charsets.UTF_8).size shouldBe dirA.toByteArray(Charsets.UTF_8).size.coerceAtMost(
            DownloadNaming.MAX_MANGA_DIR_BYTES,
        )
        dirB.toByteArray(Charsets.UTF_8).size shouldBe dirB.toByteArray(Charsets.UTF_8).size.coerceAtMost(
            DownloadNaming.MAX_MANGA_DIR_BYTES,
        )
        dirA shouldNotBe dirB
        // Legacy 240-byte name must remain in validMangaDirNames for existing downloads.
        DownloadNaming.validMangaDirNames(titleA, disallowNonAscii = false) shouldContain
            DiskUtil.buildValidFilename(titleA, disallowNonAscii = false)
    }

    @Test
    fun `shortens overly long chapter names while keeping budget for cbz_tmp`() {
        val longChapter = "第100话 " + "非常长的章节副标题".repeat(15)
        val withHash = DownloadNaming.chapterDirName(
            chapterName = longChapter,
            chapterScanlator = "汉化组名很长很长",
            chapterUrl = "/chapter/100",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        )
        val withoutHash = DownloadNaming.chapterDirName(
            chapterName = longChapter,
            chapterScanlator = "汉化组名很长很长",
            chapterUrl = "/chapter/100",
            disallowNonAscii = false,
            includeChapterUrlHash = false,
        )

        ("$withHash.cbz_tmp".toByteArray(Charsets.UTF_8).size <= DiskUtil.MAX_FILE_NAME_BYTES) shouldBe true
        ("$withoutHash.cbz_tmp".toByteArray(Charsets.UTF_8).size <= DiskUtil.MAX_FILE_NAME_BYTES) shouldBe true
        // Legacy 240-11 variant must stay discoverable.
        val legacy = DownloadNaming.legacyChapterDirName(
            chapterName = longChapter,
            chapterScanlator = "汉化组名很长很长",
            chapterUrl = "/chapter/100",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        )
        DownloadNaming.validChapterDirNames(
            chapterName = longChapter,
            chapterScanlator = "汉化组名很长很长",
            chapterUrl = "/chapter/100",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        ) shouldContain "$legacy.cbz"
    }

    @Test
    fun `normal length chapter name with url hash matches legacy output`() {
        val name = DownloadNaming.chapterDirName(
            chapterName = "Chapter 12",
            chapterScanlator = "TeamA",
            chapterUrl = "/ch/12",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        )
        val legacy = DownloadNaming.legacyChapterDirName(
            chapterName = "Chapter 12",
            chapterScanlator = "TeamA",
            chapterUrl = "/ch/12",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        )
        name shouldBe legacy
    }

    @Test
    fun `disallowNonAscii overly long title stays within byte budget`() {
        val cjk = "中文漫画名称".repeat(12)
        val dirName = DownloadNaming.mangaDirName(cjk, disallowNonAscii = true)
        (dirName.toByteArray(Charsets.UTF_8).size <= DownloadNaming.MAX_MANGA_DIR_BYTES) shouldBe true
    }

    @Test
    fun `localTargetChapterName preserves short names and shortens long cbz names`() {
        DownloadNaming.localTargetChapterName(
            existingFileName = "Chapter 1_abcdef.cbz",
            isDirectory = false,
            chapterName = "Chapter 1",
            chapterScanlator = null,
            chapterUrl = "/ch/1",
            disallowNonAscii = false,
        ) shouldBe "Chapter 1_abcdef.cbz"

        val longExisting = "非常长的章节标题".repeat(20) + ".cbz"
        val target = DownloadNaming.localTargetChapterName(
            existingFileName = longExisting,
            isDirectory = false,
            chapterName = "非常长的章节标题".repeat(20),
            chapterScanlator = null,
            chapterUrl = "/ch/999",
            disallowNonAscii = false,
        )
        target shouldEndWith ".cbz"
        (target.toByteArray(Charsets.UTF_8).size <= 130) shouldBe true
    }

    @Test
    fun `makeUniqueDirName appends incrementing suffixes within byte budget`() {
        val longBase = "超长目录".repeat(15) // 180 bytes
        val base = DownloadNaming.mangaDirName(longBase, disallowNonAscii = false)
        val existing = setOf(base, DownloadNaming.makeUniqueDirName(base) { it == base })
        val unique = DownloadNaming.makeUniqueDirName(base) { it in existing }

        unique shouldEndWith "_3"
        (unique.toByteArray(Charsets.UTF_8).size <= DownloadNaming.MAX_MANGA_DIR_BYTES) shouldBe true
    }

    @Test
    fun `localTargetChapterName does not treat decimal title suffix as archive extension`() {
        val longTitle = "超长章节标题".repeat(18) + " Vol 1.5"
        val target = DownloadNaming.localTargetChapterName(
            existingFileName = longTitle,
            isDirectory = false,
            chapterName = longTitle,
            chapterScanlator = null,
            chapterUrl = "/ch/1.5",
            disallowNonAscii = false,
        )
        target.endsWith(".5") shouldBe false
        (target.toByteArray(Charsets.UTF_8).size <= DownloadNaming.MAX_CHAPTER_BASE_BYTES + 7) shouldBe true
    }

    @Test
    fun `validChapterDirNames prioritizes current flags then legacy 240-byte variant`() {
        val longChapter = "第100话 " + "非常长的章节副标题".repeat(15)
        val expectedCurrent = DownloadNaming.chapterDirName(
            chapterName = longChapter,
            chapterScanlator = "Team",
            chapterUrl = "/ch/100",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        )
        val expectedLegacy = DownloadNaming.legacyChapterDirName(
            chapterName = longChapter,
            chapterScanlator = "Team",
            chapterUrl = "/ch/100",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        )

        val candidates = DownloadNaming.validChapterDirNames(
            chapterName = longChapter,
            chapterScanlator = "Team",
            chapterUrl = "/ch/100",
            disallowNonAscii = false,
            includeChapterUrlHash = true,
        )
        candidates[0] shouldBe expectedCurrent
        candidates[1] shouldBe "$expectedCurrent.cbz"
        candidates[2] shouldBe expectedLegacy
        candidates[3] shouldBe "$expectedLegacy.cbz"
    }
}
