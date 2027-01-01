package eu.kanade.tachiyomi.data.coil

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import exh.log.xLogE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.ResponseBody
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// KMK -->
/**
 * 把封面落到"漫画的下载目录"里，并让程序优先读这份本地文件。
 *
 * 背景：以前封面只存在于应用缓存（`CoverCache`）里，缓存一被清、源又失效，封面就永久丢失。
 * 现在封面会以 `cover.<扩展名>` 的形式写进 `<存储位置>/downloads/<源名>/<漫画名>/`：
 *  - 读：本地有就直接用（不联网、不更新）；
 *  - 写：只有校验为合法图片且在体积上限内时才原子替换，失败一律保留原文件；
 *  - 下拉刷新时主动拉一次，成功才覆盖（见 MangaScreenModel / LocalCoverBackfillJob）。
 *
 * 是否"有本地封面"来自下载索引（[DownloadCache]），所以读路径是内存查表，没有额外文件 IO。
 */
internal object LocalCoverStore {
    private const val COVER_BASE_NAME = "cover"
    private const val COVER_TEMP_SUFFIX = ".tmp"
    private const val COVER_BACKUP_SUFFIX = ".bak"
    private const val MAX_COVER_BYTES = 10L * 1024 * 1024 // 10 MiB

    private val downloadCache: DownloadCache by lazy { Injekt.get() }
    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val mangaRepository: MangaRepository by lazy { Injekt.get() }
    private val coverCache: CoverCache by lazy { Injekt.get() }

    /** "显示即回填"用的后台作用域：只在后台复制文件，绝不阻塞封面显示。 */
    private val backfillScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    /** 本次运行里已经处理过的漫画（失败会放开，允许下次再试）。 */
    private val backfillAttempted = ConcurrentHashMap.newKeySet<Long>()

    /** 会话内缓存 mangaId → ogTitle，避免每一张封面都查一次数据库。 */
    private val titleByMangaId = ConcurrentHashMap<Long, String>()
    private val unknownTitle = ConcurrentHashMap.newKeySet<Long>()

    /** 按目录 URI 串行化写入/删除，避免并发替换时互相踩踏或在 SAF 下生成 `cover (1).jpg`。 */
    private val writeLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(dir: UniFile): Mutex =
        writeLocks.computeIfAbsent(dir.uri.toString()) { Mutex() }

    /** 漫画改名或元数据变更后失效会话缓存。 */
    fun invalidateManga(mangaId: Long) {
        titleByMangaId.remove(mangaId)
        unknownTitle.remove(mangaId)
        backfillAttempted.remove(mangaId)
    }

    /** 按漫画 id 取本地封面 URI（封面加载器手里只有 id 与 sourceId）。 */
    suspend fun localCoverUriFor(mangaId: Long, sourceId: Long): String? {
        if (sourceId == LocalSource.ID) return null
        val title = titleOf(mangaId) ?: return null
        return downloadCache.getLocalCoverUri(sourceId, title)
    }

    /** 打开失败时清掉记录（按 id）。 */
    suspend fun forgetCover(mangaId: Long, sourceId: Long) {
        if (sourceId == LocalSource.ID) return
        val title = titleOf(mangaId) ?: return
        downloadCache.setLocalCoverUri(sourceId, title, null)
    }

    /** 网络拉取成功后，把已缓存到 `CoverCache` 的封面复制进漫画目录（只覆盖，不新建目录）。 */
    suspend fun saveFromCachedCover(mangaId: Long, sourceId: Long, cacheFile: File): Boolean {
        if (sourceId == LocalSource.ID) return false
        val title = titleOf(mangaId) ?: return false
        val bytes = readFileWithLimit(cacheFile) ?: return false
        return save(sourceId, title, bytes)
    }

    private suspend fun titleOf(mangaId: Long): String? {
        titleByMangaId[mangaId]?.let { return it }
        if (mangaId in unknownTitle) return null
        val title = try {
            mangaRepository.getMangaById(mangaId).ogTitle
        } catch (e: Exception) {
            null
        }
        if (title.isNullOrBlank()) {
            unknownTitle += mangaId
            return null
        }
        titleByMangaId[mangaId] = title
        return title
    }

    /** 文件名是否被视为封面（`cover.jpg` / `cover.png` / `cover.cbi` …）。 */
    fun isCoverFileName(name: String?): Boolean =
        name != null &&
            name.contains('.') &&
            name.substringBeforeLast('.').equals(COVER_BASE_NAME, ignoreCase = true)

    private fun findExistingCoverFile(dir: UniFile): UniFile? =
        dir.listFiles().orEmpty().firstOrNull {
            it.isFile && isCoverFileName(it.name) && ImageUtil.isImage(it.name)
        }

    private fun readFileWithLimit(file: File): ByteArray? {
        if (!file.exists() || file.length() !in 1..MAX_COVER_BYTES) return null
        return try {
            file.readBytes()
        } catch (e: Exception) {
            xLogE("Failed to read cover cache file ${file.name}", e)
            null
        }
    }

    private fun readResponseWithLimit(body: ResponseBody): ByteArray? {
        val contentLength = body.contentLength()
        if (contentLength > MAX_COVER_BYTES) return null
        val out = ByteArrayOutputStream(if (contentLength > 0) contentLength.toInt() else 64 * 1024)
        val buffer = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                if (out.size().toLong() + read > MAX_COVER_BYTES) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    /** 删除漫画目录中已镜像的本地封面文件（如用户删除了自定义封面）。 */
    suspend fun deleteLocalCover(manga: Manga) = withContext(Dispatchers.IO) {
        if (manga.isLocal()) return@withContext
        val dir = downloadCache.getMangaDir(manga.source, manga.ogTitle) ?: return@withContext
        lockFor(dir).withLock {
            try {
                dir.listFiles().orEmpty()
                    .filter { it.isFile && isCoverFileName(it.name) && ImageUtil.isImage(it.name) }
                    .forEach { it.delete() }
                downloadCache.setLocalCoverUri(manga.source, manga.ogTitle, null)
            } catch (e: Exception) {
                xLogE("Failed to delete local cover for ${manga.title}", e)
            }
        }
    }

    /**
     * 把封面写进该漫画的下载目录（只在"已有下载目录"时写，绝不凭空造目录）。
     * 先写临时文件、再改名，避免留下半个文件。成功返回 true。
     */
    suspend fun save(sourceId: Long, mangaTitle: String, bytes: ByteArray): Boolean {
        if (sourceId == LocalSource.ID) return false
        val dir = downloadCache.getMangaDir(sourceId, mangaTitle) ?: return false
        return saveToDirectory(dir, sourceId, mangaTitle, bytes)
    }

    /**
     * 把封面写进指定目录（目录可能来自磁盘直查，不在下载索引里）。
     * 校验真实图片类型后再写入对应扩展名 `cover.<ext>`；替换成功后才删除旧封面与备份。
     */
    suspend fun saveToDirectory(
        dir: UniFile,
        sourceId: Long,
        mangaTitle: String,
        bytes: ByteArray,
    ): Boolean = withContext(Dispatchers.IO) {
        if (sourceId == LocalSource.ID || bytes.isEmpty() || bytes.size.toLong() > MAX_COVER_BYTES) {
            return@withContext false
        }
        val imageType = ImageUtil.findImageType(bytes.inputStream()) ?: return@withContext false
        val fileName = "$COVER_BASE_NAME.${imageType.extension}"

        lockFor(dir).withLock {
            val stamp = System.nanoTime()
            val tmp = try {
                dir.createFile("$fileName.$stamp$COVER_TEMP_SUFFIX") ?: return@withLock false
            } catch (e: Exception) {
                return@withLock false
            }

            var replaced = false
            var backedUp = false
            val backupName = "$fileName.$stamp$COVER_BACKUP_SUFFIX"
            try {
                tmp.openOutputStream().use { output -> output.write(bytes) }

                // 先把同名旧文件挪成备份；替换成功再删备份和其它扩展名的旧封面，失败就还原。
                backedUp = dir.findFile(fileName)?.renameTo(backupName) == true
                if (!tmp.renameTo(fileName)) {
                    return@withLock false
                }
                replaced = true

                if (backedUp) dir.findFile(backupName)?.delete()
                // 新封面已就位，再清掉其它扩展名的旧封面（例如原来是 cover.png，现在换成 cover.jpg）。
                dir.listFiles().orEmpty()
                    .filter {
                        it.isFile &&
                            it.name != fileName &&
                            isCoverFileName(it.name) &&
                            ImageUtil.isImage(it.name)
                    }
                    .forEach { it.delete() }

                val saved = dir.findFile(fileName) ?: return@withLock false
                downloadCache.setLocalCoverUri(sourceId, mangaTitle, saved.uri.toString())
                true
            } catch (e: Exception) {
                xLogE("Failed to write local cover for $mangaTitle", e)
                false
            } finally {
                if (!replaced) {
                    tmp.delete()
                    if (backedUp) {
                        try {
                            dir.findFile(backupName)?.renameTo(fileName)
                        } catch (e: Exception) {
                            xLogE("Failed to restore local cover backup for $mangaTitle", e)
                        }
                    }
                }
            }
        }
    }

    /**
     * 显示封面时的"顺手回填"：把本次真正用于显示的缓存文件复制进下载目录。
     * - 只做本地复制，绝不联网；
     * - 同一本漫画每次运行只做一次（失败会放开重试）；
     * - 没有下载目录时什么都不做（不新建目录）。
     */
    fun backfillLater(mangaId: Long, sourceId: Long, cacheFile: File?) {
        if (sourceId == LocalSource.ID || cacheFile == null || !backfillAttempted.add(mangaId)) return
        backfillScope.launch {
            val done = try {
                val title = titleOf(mangaId)
                if (title == null) {
                    false
                } else {
                    val dir = downloadCache.getMangaDir(sourceId, title)
                    if (dir == null) {
                        // 没有下载目录：不标记成"已处理"，等目录出现后再补
                        false
                    } else if (downloadCache.getLocalCoverUri(sourceId, title) != null) {
                        true
                    } else {
                        val bytes = readFileWithLimit(cacheFile)
                        if (bytes == null) false else saveToDirectory(dir, sourceId, title, bytes)
                    }
                }
            } catch (e: Exception) {
                xLogE("Failed to backfill local cover for manga $mangaId", e)
                false
            }
            if (!done) backfillAttempted.remove(mangaId)
        }
    }

    /**
     * 批量/下载完成回填：针对已知存在的下载目录 [dir]，若还没有本地封面则从应用封面缓存复制一份。
     * 只用本地文件，不联网、不新建目录。返回 true 表示这次真的写入了（或发现了已存在的文件）。
     */
    suspend fun backfillFromCache(manga: Manga, dir: UniFile): Boolean {
        if (manga.isLocal()) return false
        if (downloadCache.getLocalCoverUri(manga.source, manga.ogTitle) != null) return false

        val existing = findExistingCoverFile(dir)
        if (existing != null) {
            // 文件已经在磁盘上，只是索引还没扫描到 → 顺手把索引补上
            downloadCache.setLocalCoverUri(manga.source, manga.ogTitle, existing.uri.toString())
            return true
        }

        val cacheFile = preferredCoverCacheFile(manga) ?: return false
        val bytes = readFileWithLimit(cacheFile) ?: return false
        return try {
            saveToDirectory(dir, manga.source, manga.ogTitle, bytes)
        } catch (e: Exception) {
            xLogE("Failed to backfill local cover for ${manga.title}", e)
            false
        }
    }

    /** 优先用"用户实际看到的那张"：自定义封面 → 源站封面缓存。 */
    private fun preferredCoverCacheFile(manga: Manga): File? {
        val customCover = coverCache.getCustomCoverFile(manga.id)
        if (customCover.exists()) return customCover
        return coverCache.getCoverFile(manga.thumbnailUrl)?.takeIf { it.exists() }
    }

    /**
     * 从网络拉一次封面，**校验为合法图片后才覆盖**本地文件；失败/超时/非图片一律保持原样。
     * 只对"已经有下载目录"且未设置自定义封面的漫画执行。
     */
    suspend fun refreshFromNetwork(manga: Manga, source: Source?): Boolean = withContext(Dispatchers.IO) {
        if (manga.isLocal()) return@withContext false
        if (coverCache.getCustomCoverFile(manga.id).exists()) return@withContext false
        val httpUrl = manga.ogThumbnailUrl?.toHttpUrlOrNull() ?: return@withContext false
        if (downloadCache.getMangaDir(manga.source, manga.ogTitle) == null) return@withContext false

        try {
            val httpSource = source as? HttpSource
            val client = httpSource?.client ?: networkHelper.client
            val request = Request.Builder()
                .url(httpUrl)
                .apply { httpSource?.let { headers(it.headers) } }
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext false
                val bytes = readResponseWithLimit(response.body) ?: return@withContext false
                save(manga.source, manga.ogTitle, bytes)
            }
        } catch (e: Exception) {
            xLogE("Failed to refresh local cover for ${manga.title}", e)
            false
        }
    }
}
// KMK <--
