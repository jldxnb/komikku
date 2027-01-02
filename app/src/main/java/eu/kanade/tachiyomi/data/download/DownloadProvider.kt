package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.coil.LocalCoverStore
import eu.kanade.tachiyomi.source.Source
import exh.log.xLogE
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * This class is used to provide the directories where the downloads should be saved.
 * It uses the following path scheme: /<root downloads dir>/<source name>/<manga>/<chapter>
 *
 * @param context the application context.
 */
class DownloadProvider(
    private val context: Context,
    private val storageManager: StorageManager = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    // SY -->
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    // SY <--
) {

    private val downloadsDir: UniFile?
        get() = storageManager.getDownloadsDirectory()

    // KMK -->
    private val sourceMetaDirCache = ConcurrentHashMap<Long, String>()
    private val sourceMetaWritten = ConcurrentHashMap.newKeySet<Long>()
    // KMK <--

    /**
     * Returns the download directory for a manga. For internal use only.
     *
     * @param mangaTitle the title of the manga to query.
     * @param source the source of the manga.
     */
    internal fun getMangaDir(mangaTitle: String, source: Source): Result<UniFile> {
        val downloadsDir = downloadsDir
        if (downloadsDir == null) {
            logcat(LogPriority.ERROR) { "Failed to create download directory" }
            return Result.failure(
                IOException(context.stringResource(MR.strings.storage_failed_to_create_download_directory)),
            )
        }

        // KMK -->
        // Prefer an existing folder (legacy or new name) before creating a new shortened directory
        // so partially downloaded manga never split across two folders.
        val sourceDir = findSourceDir(source) ?: run {
            val sourceDirName = getSourceDirName(source)
            downloadsDir.createDirectory(sourceDirName) ?: run {
                val displayablePath = downloadsDir.displayablePath + "/$sourceDirName"
                logcat(LogPriority.ERROR) { "Failed to create source download directory: $displayablePath" }
                return Result.failure(
                    IOException(context.stringResource(MR.strings.storage_failed_to_create_directory, displayablePath)),
                )
            }
        }
        writeSourceMetaIfMissing(sourceDir, source)

        val existingMangaDir = getValidMangaDirNames(mangaTitle).asSequence()
            .mapNotNull { sourceDir.findFile(it)?.takeIf { file -> file.isDirectory } }
            .firstOrNull()
        val mangaDir = existingMangaDir ?: run {
            val mangaDirName = getMangaDirName(mangaTitle)
            sourceDir.createDirectory(mangaDirName) ?: run {
                val displayablePath = sourceDir.displayablePath + "/$mangaDirName"
                logcat(LogPriority.ERROR) { "Failed to create manga download directory: $displayablePath" }
                return Result.failure(
                    IOException(context.stringResource(MR.strings.storage_failed_to_create_directory, displayablePath)),
                )
            }
        }
        // KMK <--

        return Result.success(mangaDir)
    }

    /**
     * Returns the download directory for a source if it exists.
     *
     * @param source the source to query.
     */
    fun findSourceDir(source: Source): UniFile? {
        // KMK -->
        if (source.isLocal()) {
            return storageManager.getLocalSourceDirectory()
        }
        val root = downloadsDir ?: return null
        getValidSourceDirNames(source).asSequence()
            .mapNotNull { root.findFile(it)?.takeIf { file -> file.isDirectory } }
            .firstOrNull()
            ?.let { return it }

        if (source is StubSource) {
            sourceMetaDirCache[source.id]?.let { cachedName ->
                root.findFile(cachedName)?.takeIf { it.isDirectory }?.let { return it }
                sourceMetaDirCache.remove(source.id)
            }
            root.listFiles().orEmpty()
                .filter { it.isDirectory && !it.name.isNullOrBlank() }
                .forEach { dir ->
                    val meta = readSourceMeta(dir) ?: return@forEach
                    sourceMetaDirCache[meta.id] = dir.name!!
                    if (meta.id == source.id) {
                        return dir
                    }
                }
        }
        return null
        // KMK <--
    }

    // KMK -->
    private fun writeSourceMetaIfMissing(sourceDir: UniFile, source: Source) {
        if (source.isLocal() || source is StubSource) return
        if (!sourceMetaWritten.add(source.id)) return
        try {
            if (sourceDir.findFile(SOURCE_META_FILE) != null) return
            val meta = SourceMeta(id = source.id, name = source.name, lang = source.lang)
            val file = sourceDir.createFile(SOURCE_META_FILE) ?: run {
                sourceMetaWritten.remove(source.id)
                return
            }
            file.openOutputStream().use { output ->
                output.write(sourceMetaJson.encodeToString(SourceMeta.serializer(), meta).toByteArray())
            }
        } catch (e: Exception) {
            sourceMetaWritten.remove(source.id)
            xLogE("Failed to write $SOURCE_META_FILE for ${source.name}", e)
        }
    }

    internal fun readSourceMeta(sourceDir: UniFile): SourceMeta? {
        return try {
            val file = sourceDir.findFile(SOURCE_META_FILE)?.takeIf { it.isFile } ?: return null
            file.openInputStream().use { input ->
                sourceMetaJson.decodeFromString(SourceMeta.serializer(), input.readBytes().decodeToString())
            }
        } catch (_: Exception) {
            null
        }
    }
    // KMK <--

    /**
     * Returns the download directory for a manga if it exists.
     *
     * @param mangaTitle the title of the manga to query.
     * @param source the source of the manga.
     */
    fun findMangaDir(mangaTitle: String, source: Source): UniFile? {
        val sourceDir = findSourceDir(source) ?: return null
        // KMK -->
        return getValidMangaDirNames(mangaTitle).asSequence()
            .mapNotNull { sourceDir.findFile(it)?.takeIf { file -> file.isDirectory } }
            .firstOrNull()
        // KMK <--
    }

    /**
     * Returns the download directory for a chapter if it exists.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param source the source of the chapter.
     */
    fun findChapterDir(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        source: Source,
    ): UniFile? {
        val mangaDir = findMangaDir(mangaTitle, source) ?: return null
        val candidates = getValidChapterDirNames(chapterName, chapterScanlator, chapterUrl)
        // KMK -->
        // On SAF trees each findFile() scans the parent directory over Binder IPC, so list once.
        if (mangaDir.uri.scheme != "file") {
            val filesByName = mangaDir.listFiles().orEmpty()
                .mapNotNull { file -> file.name?.let { it to file } }
                .toMap()
            return candidates.firstNotNullOfOrNull { filesByName[it] }
        }
        // KMK <--
        return candidates.asSequence()
            .mapNotNull { mangaDir.findFile(it) }
            .firstOrNull()
    }

    // KMK -->
    /**
     * Returns all non-temporary entry names currently inside a manga's download folder in a single
     * directory listing, avoiding repeated SAF IPC calls when queueing many chapters.
     */
    fun getExistingChapterDirNames(mangaTitle: String, source: Source): Set<String> {
        val mangaDir = findMangaDir(mangaTitle, source) ?: return emptySet()
        return mangaDir.listFiles().orEmpty()
            .mapNotNullTo(HashSet()) { file ->
                val name = file.name ?: return@mapNotNullTo null
                if (name.endsWith(Downloader.TMP_DIR_SUFFIX)) null else name
            }
    }
    // KMK <--

    /**
     * Returns a list of downloaded directories for the chapters that exist.
     *
     * @param chapters the chapters to query.
     * @param manga the manga of the chapter.
     * @param source the source of the chapter.
     */
    fun findChapterDirs(chapters: List<Chapter>, manga: Manga, source: Source): Pair<UniFile?, List<UniFile>> {
        val mangaDir = findMangaDir(/* SY --> */ manga.ogTitle /* SY <-- */, source) ?: return null to emptyList()
        return mangaDir to chapters.mapNotNull { chapter ->
            // KMK -->
            if (source.isLocal()) {
                val splitUrl = chapter.url.split('/', limit = 2)
                if (splitUrl.size < 2) {
                    null
                } else {
                    val (mangaDirName, chapterDirName) = splitUrl
                    mangaDir.findFile(chapterDirName)
                        ?: storageManager.getLocalSourceDirectory()?.findFile(mangaDirName)?.findFile(chapterDirName)
                }
            } else {
                // KMK <--
                getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url).asSequence()
                    .mapNotNull { mangaDir.findFile(it) }
                    .firstOrNull()
            }
        }
    }

    // SY -->
    /**
     * Returns a list of all files in manga directory that do not match any chapter or preserved
     * metadata/cover file.
     *
     * @param chapters the chapters to query.
     * @param manga the manga of the chapter.
     * @param source the source of the chapter.
     */
    fun findUnmatchedChapterDirs(
        chapters: List<Chapter>,
        manga: Manga,
        source: Source,
    ): List<UniFile> {
        val mangaDir = findMangaDir(/* SY --> */ manga.ogTitle /* SY <-- */, source) ?: return emptyList()
        // KMK -->
        val validNames = chapters.flatMapTo(HashSet()) { chapter ->
            getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
        }
        return mangaDir.listFiles().orEmpty().filter { file ->
            val name = file.name ?: return@filter false
            when {
                name.endsWith(Downloader.TMP_DIR_SUFFIX) -> true
                name.startsWith('.') -> false
                file.isFile && (name == COMIC_INFO_FILE || name == LocalSource.COMIC_INFO_ARCHIVE) -> false
                file.isFile && LocalCoverStore.isCoverFileName(name) && ImageUtil.isImage(name) -> false
                else -> name !in validNames
            }
        }
        // KMK <--
    }
    // SY <--

    /**
     * Returns the download directory name for a source.
     *
     * @param source the source to query.
     */
    fun getSourceDirName(source: Source): String {
        // KMK -->
        return DownloadNaming.sourceDirName(
            sourceString = source.toString(),
            disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get(),
        )
        // KMK <--
    }

    // KMK -->
    fun getValidSourceDirNames(source: Source): List<String> {
        return buildList {
            addAll(
                DownloadNaming.validSourceDirNames(
                    sourceString = source.toString(),
                    disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get(),
                ),
            )
            add(source.id.toString())
        }.distinct()
    }
    // KMK <--

    /**
     * Returns the download directory name for a manga.
     *
     * @param mangaTitle the title of the manga to query.
     */
    fun getMangaDirName(mangaTitle: String): String {
        // KMK -->
        return DownloadNaming.mangaDirName(
            mangaTitle = mangaTitle,
            disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get(),
        )
        // KMK <--
    }

    // KMK -->
    fun getValidMangaDirNames(mangaTitle: String): List<String> {
        return DownloadNaming.validMangaDirNames(
            mangaTitle = mangaTitle,
            disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get(),
        )
    }
    // KMK <--

    /**
     * Returns the chapter directory name for a chapter.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query.
     * @param chapterUrl url of the chapter to query.
     */
    fun getChapterDirName(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAsciiFilenames: Boolean = libraryPreferences.disallowNonAsciiFilenames.get(),
        // SY -->
        includeChapterUrlHash: Boolean = downloadPreferences.includeChapterUrlHash.get(),
        // SY <--
    ): String {
        // KMK -->
        return DownloadNaming.chapterDirName(
            chapterName = chapterName,
            chapterScanlator = chapterScanlator,
            chapterUrl = chapterUrl,
            disallowNonAscii = disallowNonAsciiFilenames,
            includeChapterUrlHash = includeChapterUrlHash,
        )
        // KMK <--
    }

    fun isChapterDirNameChanged(oldChapter: Chapter, newChapter: Chapter): Boolean {
        return getChapterDirName(oldChapter.name, oldChapter.scanlator, oldChapter.url) !=
            getChapterDirName(newChapter.name, newChapter.scanlator, newChapter.url)
    }

    /**
     * Returns valid downloaded chapter directory names.
     *
     * @param chapterName the name of the chapter.
     * @param chapterScanlator the scanlator group for the chapter, if any.
     * @param chapterUrl the unique URL of the chapter.
     */
    fun getValidChapterDirNames(chapterName: String, chapterScanlator: String?, chapterUrl: String): List<String> {
        // KMK -->
        return DownloadNaming.validChapterDirNames(
            chapterName = chapterName,
            chapterScanlator = chapterScanlator,
            chapterUrl = chapterUrl,
            disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get(),
            includeChapterUrlHash = downloadPreferences.includeChapterUrlHash.get(),
        )
        // KMK <--
    }

    // KMK -->
    @Serializable
    internal data class SourceMeta(
        val id: Long,
        val name: String,
        val lang: String,
    )

    companion object {
        internal const val SOURCE_META_FILE = ".source_meta"
        private val sourceMetaJson = Json { ignoreUnknownKeys = true }
    }
    // KMK <--
}
