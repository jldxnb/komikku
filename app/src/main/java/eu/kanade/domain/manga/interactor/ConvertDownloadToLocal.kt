package eu.kanade.domain.manga.interactor

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.coil.LocalCoverStore
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadNaming
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.all.MergedSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import exh.log.xLogE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.data.DatabaseHandler
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.isLocal
import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

// KMK -->
/**
 * Pure chapter matching and collision-avoidance rules for [ConvertDownloadToLocal], separated so
 * they can be covered by fast JVM unit tests without Android SAF or database dependencies.
 */
internal object ConvertDownloadPlanner {

    data class DiskEntry(
        val name: String,
        val isDirectory: Boolean,
    )

    data class MatchedChapter(
        val chapter: Chapter,
        val sourceFileName: String,
        val targetFileName: String,
    )

    data class PlanResult(
        val matched: List<MatchedChapter>,
        val undownloaded: List<Chapter>,
        val skippedSharedSourceCount: Int,
    ) {
        val undownloadedWithProgressCount: Int
            get() = undownloaded.count { it.read || it.bookmark || it.lastPageRead > 0L }
    }

    fun matchChapters(
        chapters: List<Chapter>,
        diskEntries: List<DiskEntry>,
        disallowNonAscii: Boolean,
        validNamesFor: (Chapter) -> List<String>,
    ): PlanResult {
        val entriesByName = diskEntries.associateBy { it.name }
        val claimedSourceKeys = HashSet<String>()
        val usedTargetKeys = HashSet<String>()
        val matched = mutableListOf<MatchedChapter>()
        val undownloaded = mutableListOf<Chapter>()
        var skippedSharedSourceCount = 0

        chapters.forEach { chapter ->
            val candidate = validNamesFor(chapter).firstNotNullOfOrNull { entriesByName[it] }
            if (candidate == null) {
                undownloaded += chapter
                return@forEach
            }
            // Compare exact entry names so two genuinely distinct files differing only in case
            // can both be converted (and disambiguated by usedTargetKeys on case-insensitive FS).
            if (!claimedSourceKeys.add(candidate.name)) {
                // Another chapter already claimed this physical file (e.g. legacy unhashed collision);
                // avoid duplicating the same file under two chapters or losing it on move.
                skippedSharedSourceCount++
                undownloaded += chapter
                return@forEach
            }
            val baseTarget = DownloadNaming.localTargetChapterName(
                existingFileName = candidate.name,
                isDirectory = candidate.isDirectory,
                chapterName = chapter.name,
                chapterScanlator = chapter.scanlator,
                chapterUrl = chapter.url,
                disallowNonAscii = disallowNonAscii,
            )
            val targetName = makeUniqueChapterTargetName(baseTarget, candidate.isDirectory, usedTargetKeys)
            usedTargetKeys += targetName.lowercase(Locale.ROOT)
            matched += MatchedChapter(
                chapter = chapter,
                sourceFileName = candidate.name,
                targetFileName = targetName,
            )
        }

        return PlanResult(
            matched = matched,
            undownloaded = undownloaded,
            skippedSharedSourceCount = skippedSharedSourceCount,
        )
    }

    fun makeUniqueChapterTargetName(
        baseTarget: String,
        isDirectory: Boolean,
        usedLowercase: Set<String>,
    ): String {
        if (baseTarget.lowercase(Locale.ROOT) !in usedLowercase) return baseTarget
        val ext = if (!isDirectory && baseTarget.contains('.')) {
            val raw = baseTarget.substringAfterLast('.')
            if (raw.length in 1..10) ".$raw" else ""
        } else {
            ""
        }
        val stem = if (ext.isNotEmpty()) baseTarget.removeSuffix(ext) else baseTarget
        var index = 2
        while (true) {
            val suffix = "_$index"
            val trimmed = DiskUtil.truncateToLength(
                stem,
                (DownloadNaming.MAX_CHAPTER_BASE_BYTES - suffix.length).coerceAtLeast(1),
            ).trimEnd('.', ' ', '_')
                .ifEmpty { "Chapter" }
            val candidate = "$trimmed$suffix$ext"
            if (candidate.lowercase(Locale.ROOT) !in usedLowercase) return candidate
            index++
        }
    }
}

/**
 * Converts a downloaded manga into a [LocalSource] entry **in place** (preserving `mangas._id`
 * and every transferred chapter's `_id`).
 *
 * Always copies and verifies bytes before touching the database (never moves files prior to DB
 * commit), guarding daily-driver libraries against torn state on OOM/process kill.
 */
class ConvertDownloadToLocal(
    private val handler: DatabaseHandler,
    private val downloadProvider: DownloadProvider,
    private val downloadCache: DownloadCache,
    private val downloadManager: DownloadManager,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val storageManager: StorageManager,
    private val coverCache: CoverCache,
    private val libraryPreferences: LibraryPreferences,
) {

    data class ChapterTransferItem(
        val chapter: Chapter,
        val sourceFile: UniFile,
        val targetFileName: String,
    )

    sealed interface PrepareResult {
        data class Ready(
            val manga: Manga,
            val source: Source,
            val sourceMangaDir: UniFile,
            val localBaseDir: UniFile,
            val preferredDirName: String,
            val hasConflict: Boolean,
            val totalChapters: Int,
            val downloadedItems: List<ChapterTransferItem>,
            val undownloadedChapterIds: List<Long>,
            val undownloadedWithProgressCount: Int,
            val skippedSharedSourceCount: Int,
            val comicInfoFile: UniFile?,
            val coverFile: UniFile?,
        ) : PrepareResult

        data object AlreadyLocal : PrepareResult
        data object MergedUnsupported : PrepareResult
        data object ActiveDownload : PrepareResult
        data object LocalDirUnavailable : PrepareResult
        data object NoDownloads : PrepareResult
    }

    data class ConversionSummary(
        val targetDirName: String,
        val convertedChapters: Int,
        val removedUndownloadedChapters: Int,
        val keptOriginal: Boolean,
        val cleanupIncomplete: Boolean,
    )

    suspend fun prepare(manga: Manga, source: Source): PrepareResult = withContext(Dispatchers.IO) {
        if (manga.isLocal()) return@withContext PrepareResult.AlreadyLocal
        if (source is MergedSource) return@withContext PrepareResult.MergedUnsupported
        if (downloadManager.hasActiveDownload(manga.id)) return@withContext PrepareResult.ActiveDownload

        val isInMerge = handler.await {
            mergedQueries.selectAll().executeAsList().any {
                it.manga_id == manga.id || it.merge_id == manga.id
            }
        }
        if (isInMerge) return@withContext PrepareResult.MergedUnsupported

        val localBaseDir = storageManager.getLocalSourceDirectory()
            ?: return@withContext PrepareResult.LocalDirUnavailable
        val sourceMangaDir = downloadProvider.findMangaDir(manga.ogTitle, source)
            ?: return@withContext PrepareResult.NoDownloads

        val dirFiles = sourceMangaDir.listFiles()
            ?.filter { file ->
                val name = file.name ?: return@filter false
                !name.endsWith(Downloader.TMP_DIR_SUFFIX) &&
                    !name.endsWith(".tmp") &&
                    !name.endsWith(".bak")
            }
            ?: return@withContext PrepareResult.NoDownloads

        val filesByName = dirFiles.mapNotNull { file -> file.name?.let { it to file } }.toMap()
        val diskEntries = dirFiles.mapNotNull { file ->
            file.name?.let { ConvertDownloadPlanner.DiskEntry(name = it, isDirectory = file.isDirectory) }
        }
        val chapters = getChaptersByMangaId.await(manga.id)
        val disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get()

        val plan = ConvertDownloadPlanner.matchChapters(
            chapters = chapters,
            diskEntries = diskEntries,
            disallowNonAscii = disallowNonAscii,
            validNamesFor = { chapter ->
                downloadProvider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
            },
        )

        val downloadedItems = plan.matched.mapNotNull { matched ->
            val file = filesByName[matched.sourceFileName] ?: return@mapNotNull null
            ChapterTransferItem(
                chapter = matched.chapter,
                sourceFile = file,
                targetFileName = matched.targetFileName,
            )
        }
        if (downloadedItems.isEmpty()) {
            return@withContext PrepareResult.NoDownloads
        }

        val preferredDirName = downloadProvider.getMangaDirName(manga.ogTitle)
        val preferredLower = preferredDirName.lowercase(Locale.ROOT)
        val dbConflict = handler.awaitList {
            mangasQueries.getBySource(LocalSource.ID)
        }.any { it._id != manga.id && it.url.lowercase(Locale.ROOT) == preferredLower }
        val dirConflict = hasDirIgnoreCase(localBaseDir, preferredLower)

        val comicInfoFile = filesByName[LocalSource.COMIC_INFO_ARCHIVE] ?: filesByName[COMIC_INFO_FILE]
        val coverFile = dirFiles.firstOrNull {
            it.isFile && LocalCoverStore.isCoverFileName(it.name) && ImageUtil.isImage(it.name)
        }

        PrepareResult.Ready(
            manga = manga,
            source = source,
            sourceMangaDir = sourceMangaDir,
            localBaseDir = localBaseDir,
            preferredDirName = preferredDirName,
            hasConflict = dbConflict || dirConflict,
            totalChapters = chapters.size,
            downloadedItems = downloadedItems,
            undownloadedChapterIds = plan.undownloaded.map { it.id },
            undownloadedWithProgressCount = plan.undownloadedWithProgressCount,
            skippedSharedSourceCount = plan.skippedSharedSourceCount,
            comicInfoFile = comicInfoFile,
            coverFile = coverFile,
        )
    }

    suspend fun execute(
        plan: PrepareResult.Ready,
        keepUndownloadedChapters: Boolean,
        keepOriginal: Boolean = true,
        autoRenameOnConflict: Boolean = true,
    ): Result<ConversionSummary> = withContext(Dispatchers.IO) {
        if (!inFlightMangaIds.add(plan.manga.id)) {
            return@withContext Result.failure(IOException("Conversion already in progress for ${plan.manga.title}"))
        }
        try {
            // Cancel queued downloads and refuse to proceed if an active writer does not stop promptly.
            downloadManager.cancelQueuedDownloads(plan.manga)
            if (!waitForNoActiveDownload(plan.manga.id)) {
                return@withContext Result.failure(IOException("Active download is still running for ${plan.manga.title}"))
            }

            // Re-check disk space before copying so we fail cleanly instead of filling storage.
            val totalBytes = plan.downloadedItems.sumOf { estimateBytes(it.sourceFile) } +
                (plan.comicInfoFile?.let(::estimateBytes) ?: 0L) +
                (plan.coverFile?.let(::estimateBytes) ?: 0L)
            val availSpace = DiskUtil.getAvailableStorageSpace(plan.localBaseDir)
            if (availSpace != -1L && availSpace < totalBytes + SPACE_SAFETY_MARGIN_BYTES) {
                return@withContext Result.failure(
                    IOException(
                        "Insufficient storage space: need ${(totalBytes + SPACE_SAFETY_MARGIN_BYTES) / (1024 * 1024)} MB, " +
                            "available ${availSpace / (1024 * 1024)} MB",
                    ),
                )
            }

            // Unconditionally re-check conflicts against both DB and disk (case-insensitive) to
            // eliminate TOCTOU races between prepare() and execute().
            val existingLocalUrlsLower = handler.awaitList {
                mangasQueries.getBySource(LocalSource.ID)
            }.filter { it._id != plan.manga.id }
                .mapTo(HashSet()) { it.url.lowercase(Locale.ROOT) }
            val existingLocalDirsLower = plan.localBaseDir.listFiles()
                ?.mapNotNullTo(HashSet()) { it.name?.lowercase(Locale.ROOT) }
                ?: return@withContext Result.failure(IOException("Failed to list local source directory"))

            val conflictNow = plan.preferredDirName.lowercase(Locale.ROOT) in existingLocalUrlsLower ||
                plan.preferredDirName.lowercase(Locale.ROOT) in existingLocalDirsLower
            if (conflictNow && !autoRenameOnConflict) {
                return@withContext Result.failure(IOException("Target directory already exists: ${plan.preferredDirName}"))
            }

            val finalDirName = if (conflictNow) {
                DownloadNaming.makeUniqueDirName(plan.preferredDirName) { candidate ->
                    val key = candidate.lowercase(Locale.ROOT)
                    key in existingLocalUrlsLower || key in existingLocalDirsLower
                }
            } else {
                plan.preferredDirName
            }

            val targetDir = plan.localBaseDir.createDirectory(finalDirName)
                ?: return@withContext Result.failure(IOException("Failed to create local directory: $finalDirName"))
            if (targetDir.name != finalDirName) {
                targetDir.delete()
                return@withContext Result.failure(
                    IOException("Storage provider renamed target directory to '${targetDir.name}' instead of '$finalDirName'"),
                )
            }

            val undoActions = mutableListOf<() -> Unit>()
            val deferredDeletes = mutableListOf<UniFile>()

            try {
                plan.downloadedItems.forEach { item ->
                    val copied = if (item.sourceFile.isDirectory) {
                        copyDirectoryVerified(item.sourceFile, targetDir, item.targetFileName, requireNonEmpty = true)
                    } else {
                        copyFileVerified(item.sourceFile, targetDir, item.targetFileName)
                    } ?: throw IOException("Failed to copy chapter: ${item.chapter.name}")

                    undoActions += { copied.delete() }
                    if (!keepOriginal) {
                        deferredDeletes += item.sourceFile
                    }
                }

                plan.comicInfoFile?.let { comicInfo ->
                    val name = comicInfo.name ?: return@let
                    val copied = copyFileVerified(comicInfo, targetDir, name)
                        ?: throw IOException("Failed to copy $name")
                    undoActions += { copied.delete() }
                    if (!keepOriginal) {
                        deferredDeletes += comicInfo
                    }
                }

                var targetCoverUri: String? = null
                if (plan.coverFile != null) {
                    val coverName = plan.coverFile.name!!
                    val copied = copyFileVerified(plan.coverFile, targetDir, coverName)
                    if (copied != null) {
                        undoActions += { copied.delete() }
                        if (!keepOriginal) {
                            deferredDeletes += plan.coverFile
                        }
                        targetCoverUri = copied.uri.toString()
                    }
                }
                if (targetCoverUri == null) {
                    val fallbackCover = coverCache.getCustomCoverFile(plan.manga.id).takeIf { it.exists() }
                        ?: coverCache.getCoverFile(plan.manga.thumbnailUrl)?.takeIf { it.exists() }
                    if (fallbackCover != null) {
                        val bytes = runCatching { fallbackCover.readBytes() }.getOrNull()
                        if (
                            bytes != null &&
                            LocalCoverStore.saveToDirectory(targetDir, LocalSource.ID, plan.manga.ogTitle, bytes)
                        ) {
                            val savedCover = targetDir.listFiles().orEmpty()
                                .firstOrNull {
                                    it.isFile && LocalCoverStore.isCoverFileName(it.name) && ImageUtil.isImage(it.name)
                                }
                            if (savedCover != null) {
                                undoActions += { savedCover.delete() }
                                targetCoverUri = savedCover.uri.toString()
                            }
                        }
                    }
                }

                val removedCount = if (!keepUndownloadedChapters) plan.undownloadedChapterIds.size else 0
                val now = Instant.now().toEpochMilli()

                handler.await(inTransaction = true) {
                    mangasQueries.update(
                        source = LocalSource.ID,
                        url = finalDirName,
                        artist = null,
                        author = null,
                        description = null,
                        genre = null,
                        title = null,
                        status = null,
                        thumbnailUrl = targetCoverUri,
                        favorite = null,
                        lastUpdate = null,
                        nextUpdate = null,
                        initialized = true,
                        viewer = null,
                        chapterFlags = null,
                        coverLastModified = now,
                        dateAdded = null,
                        updateStrategy = null,
                        calculateInterval = null,
                        version = null,
                        isSyncing = null,
                        notes = null,
                        memo = null,
                        mangaId = plan.manga.id,
                    )

                    plan.downloadedItems.forEach { item ->
                        chaptersQueries.update(
                            mangaId = null,
                            url = "$finalDirName/${item.targetFileName}",
                            name = null,
                            scanlator = null,
                            read = null,
                            bookmark = null,
                            lastPageRead = null,
                            chapterNumber = null,
                            sourceOrder = null,
                            dateFetch = null,
                            dateUpload = null,
                            version = null,
                            isSyncing = null,
                            memo = null,
                            chapterId = item.chapter.id,
                        )
                    }

                    if (!keepUndownloadedChapters && plan.undownloadedChapterIds.isNotEmpty()) {
                        chaptersQueries.removeChaptersWithIds(plan.undownloadedChapterIds)
                    }
                }

                var cleanupIncomplete = false
                if (!keepOriginal) {
                    deferredDeletes.forEach { file ->
                        try {
                            if (!file.delete()) {
                                cleanupIncomplete = true
                            }
                        } catch (e: Exception) {
                            cleanupIncomplete = true
                            xLogE("Failed to delete migrated download file ${file.name}", e)
                        }
                    }
                    cleanupEmptyDirs(plan.sourceMangaDir, plan.source)
                    if (cleanupIncomplete) {
                        downloadCache.invalidateCache()
                    } else {
                        downloadCache.removeManga(plan.manga)
                    }
                }
                LocalCoverStore.invalidateManga(plan.manga.id)

                Result.success(
                    ConversionSummary(
                        targetDirName = finalDirName,
                        convertedChapters = plan.downloadedItems.size,
                        removedUndownloadedChapters = removedCount,
                        keptOriginal = keepOriginal,
                        cleanupIncomplete = cleanupIncomplete,
                    ),
                )
            } catch (e: Throwable) {
                xLogE("Failed to convert ${plan.manga.title} to LocalSource, rolling back", e)
                undoActions.asReversed().forEach { undo ->
                    try {
                        undo()
                    } catch (rollbackError: Exception) {
                        xLogE("Rollback step failed for ${plan.manga.title}", rollbackError)
                    }
                }
                try {
                    if (targetDir.listFiles().isNullOrEmpty()) {
                        targetDir.delete()
                    }
                } catch (_: Exception) {
                }
                Result.failure(e)
            }
        } finally {
            inFlightMangaIds.remove(plan.manga.id)
        }
    }

    private suspend fun waitForNoActiveDownload(mangaId: Long): Boolean {
        repeat(10) {
            if (!downloadManager.hasActiveDownload(mangaId)) return true
            delay(200)
        }
        return !downloadManager.hasActiveDownload(mangaId)
    }

    private fun hasDirIgnoreCase(parent: UniFile, targetLower: String): Boolean {
        return parent.listFiles().orEmpty().any { it.name?.lowercase(Locale.ROOT) == targetLower }
    }

    private fun estimateBytes(file: UniFile): Long {
        if (!file.isDirectory) return file.length().coerceAtLeast(0L)
        return file.listFiles().orEmpty().sumOf(::estimateBytes)
    }

    private fun copyFileVerified(src: UniFile, dstParent: UniFile, targetName: String): UniFile? {
        val dst = dstParent.createFile(targetName) ?: return null
        if (dst.name != targetName) {
            dst.delete()
            return null
        }
        return try {
            var bytesCopied = 0L
            src.openInputStream().use { input ->
                dst.openOutputStream().use { output ->
                    bytesCopied = input.copyTo(output)
                }
            }
            val expectedLength = src.length()
            if (expectedLength > 0L && bytesCopied != expectedLength) {
                dst.delete()
                return null
            }
            dst
        } catch (e: Exception) {
            dst.delete()
            xLogE("Failed to copy file ${src.name} -> $targetName", e)
            null
        }
    }

    private fun copyDirectoryVerified(
        srcDir: UniFile,
        dstParent: UniFile,
        targetName: String,
        requireNonEmpty: Boolean = false,
    ): UniFile? {
        val children = srcDir.listFiles() ?: return null
        val dstDir = dstParent.createDirectory(targetName) ?: return null
        if (dstDir.name != targetName) {
            dstDir.delete()
            return null
        }
        return try {
            var copiedNonEmptyFile = false
            children.forEach { child ->
                val childName = child.name ?: return@forEach
                val copied = if (child.isDirectory) {
                    copyDirectoryVerified(child, dstDir, childName)
                } else {
                    copyFileVerified(child, dstDir, childName).also {
                        if (it != null && it.length() != 0L) copiedNonEmptyFile = true
                    }
                }
                if (copied == null) {
                    dstDir.delete()
                    return null
                }
                if (child.isDirectory) copiedNonEmptyFile = true
            }
            if (requireNonEmpty && !copiedNonEmptyFile) {
                dstDir.delete()
                return null
            }
            dstDir
        } catch (e: Exception) {
            dstDir.delete()
            xLogE("Failed to copy directory ${srcDir.name} -> $targetName", e)
            null
        }
    }

    private fun cleanupEmptyDirs(mangaDir: UniFile, source: Source) {
        try {
            if (mangaDir.listFiles().isNullOrEmpty()) {
                mangaDir.delete()
            }
            val sourceDir = downloadProvider.findSourceDir(source)
            val remaining = sourceDir?.listFiles().orEmpty()
            val onlySourceMeta = remaining.all { it.name == DownloadProvider.SOURCE_META_FILE }
            if (sourceDir != null && (remaining.isEmpty() || onlySourceMeta)) {
                sourceDir.delete()
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val SPACE_SAFETY_MARGIN_BYTES = 50L * 1024 * 1024 // 50 MiB
        private val inFlightMangaIds = ConcurrentHashMap.newKeySet<Long>()
    }
}
// KMK <--
