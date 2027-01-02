package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.data.coil.LocalCoverStore
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.system.workManager
import exh.log.xLogE
import exh.log.xLogI
import kotlinx.coroutines.CancellationException
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale
import kotlin.time.Duration.Companion.hours

// KMK -->
/**
 * 把应用封面缓存里的图补进各个漫画的下载目录（`cover.<扩展名>`）。
 *
 * 只做本地复制：不联网、不新建目录、不覆盖已有封面。
 * 反转遍历顺序：只扫描实际存在的下载目录再反查书库漫画，避免对未下载漫画做 SAF 查盘。
 * 触发方式：应用启动时（带节流）+ 设置 → 高级 → 书库 里的手动入口。
 */
class LocalCoverBackfillJob(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    private val getLibraryManga: GetLibraryManga = Injekt.get()
    private val preferenceStore: PreferenceStore = Injekt.get()
    private val downloadProvider: DownloadProvider = Injekt.get()
    private val sourceManager: SourceManager = Injekt.get()
    private val storageManager: StorageManager = Injekt.get()

    override suspend fun doWork(): Result {
        val force = inputData.getBoolean(KEY_FORCE, false)
        val lastRun = preferenceStore.getLong(Preference.appStateKey(KEY_LAST_RUN), 0L).get()
        if (!force && System.currentTimeMillis() - lastRun < THROTTLE.inWholeMilliseconds) {
            return Result.success()
        }

        return try {
            val downloadsDir = storageManager.getDownloadsDirectory() ?: return Result.success()
            val libraryBySource = getLibraryManga.await()
                .asSequence()
                .map { it.manga }
                .filterNot { it.isLocal() }
                .groupBy { it.source }
            if (libraryBySource.isEmpty()) return Result.success()

            val mangaByDirNameBySource = libraryBySource.mapValues { (_, mangas) ->
                buildMap {
                    mangas.forEach { manga ->
                        downloadProvider.getValidMangaDirNames(manga.ogTitle).forEach { dirName ->
                            putIfAbsent(dirName, manga)
                        }
                    }
                }
            }
            val sourceIdsByDirName = buildMap<String, MutableSet<Long>> {
                libraryBySource.keys.forEach { sourceId ->
                    downloadProvider.getValidSourceDirNames(sourceManager.getOrStub(sourceId)).forEach { dirName ->
                        getOrPut(dirName.lowercase(Locale.ROOT)) { mutableSetOf() }.add(sourceId)
                    }
                }
            }

            var scanned = 0
            var written = 0
            downloadsDir.listFiles().orEmpty()
                .asSequence()
                .filter { it.isDirectory && !it.name.isNullOrBlank() }
                .forEach { sourceDir ->
                    if (isStopped) return Result.failure()
                    val sourceIds = sourceIdsByDirName[sourceDir.name!!.lowercase(Locale.ROOT)].orEmpty().toMutableSet()
                    downloadProvider.readSourceMeta(sourceDir)?.id?.let { metaId ->
                        if (metaId in libraryBySource) sourceIds.add(metaId)
                    }
                    if (sourceIds.isEmpty()) return@forEach
                    sourceDir.listFiles().orEmpty()
                        .asSequence()
                        .filter { it.isDirectory && !it.name.isNullOrBlank() }
                        .forEach { mangaDir ->
                            if (isStopped) return Result.failure()
                            val dirName = mangaDir.name!!
                            sourceIds.forEach { sourceId ->
                                val manga = mangaByDirNameBySource[sourceId]?.get(dirName) ?: return@forEach
                                scanned++
                                if (LocalCoverStore.backfillFromCache(manga, mangaDir)) written++
                            }
                        }
                }

            preferenceStore.getLong(Preference.appStateKey(KEY_LAST_RUN)).set(System.currentTimeMillis())
            xLogI("Local cover backfill: scanned=$scanned written=$written")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            xLogE("Local cover backfill failed", e)
            Result.failure()
        }
    }

    companion object {
        private const val TAG = "LocalCoverBackfillJob"
        private const val KEY_FORCE = "force"
        private const val KEY_LAST_RUN = "kmk_local_cover_backfill_last_run"
        private val THROTTLE = 1.hours

        /** 排队一次回填；force = true 时忽略节流（设置里的手动入口用）。 */
        fun startNow(context: Context, force: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<LocalCoverBackfillJob>()
                .setInputData(workDataOf(KEY_FORCE to force))
                .build()
            context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.KEEP, request)
        }
    }
}
// KMK <--
