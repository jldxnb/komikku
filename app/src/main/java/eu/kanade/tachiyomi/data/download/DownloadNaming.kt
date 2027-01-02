package eu.kanade.tachiyomi.data.download

import eu.kanade.tachiyomi.util.lang.Hash.md5
import eu.kanade.tachiyomi.util.storage.DiskUtil

// KMK -->
/**
 * Pure filename rules for downloaded sources, manga folders and chapter archives/folders.
 *
 * Names within the safe byte budget keep the exact same output as upstream so existing downloads
 * stay compatible. When a name exceeds the budget, it is truncated to a readable prefix and tagged
 * with a short stable MD5 suffix to avoid collisions and filesystem `ENAMETOOLONG` failures
 * (including `.cbz_tmp` suffixes and nested paths).
 */
internal object DownloadNaming {
    const val MAX_SOURCE_DIR_BYTES = 80
    const val MAX_MANGA_DIR_BYTES = 120
    const val MAX_CHAPTER_BASE_BYTES = 110
    const val SHORT_HASH_LENGTH = 6

    private const val HASH_SEPARATOR = "_"
    private const val FALLBACK_NAME = "item"

    fun buildShortName(
        raw: String,
        maxBytes: Int,
        disallowNonAscii: Boolean,
        hashSource: String = raw,
        fallbackPrefix: String = FALLBACK_NAME,
    ): String {
        val full = DiskUtil.buildValidFilename(raw, maxBytes = Int.MAX_VALUE, disallowNonAscii = disallowNonAscii)
        if (full.toByteArray(Charsets.UTF_8).size <= maxBytes) {
            return full
        }
        val hash = md5(hashSource).take(SHORT_HASH_LENGTH)
        val prefixBudget = (maxBytes - SHORT_HASH_LENGTH - HASH_SEPARATOR.length).coerceAtLeast(1)
        val prefix = DiskUtil.buildValidFilename(raw, maxBytes = prefixBudget, disallowNonAscii = disallowNonAscii)
            .trimEnd('.', ' ', '_')
            .ifEmpty { fallbackPrefix }
        return "$prefix$HASH_SEPARATOR$hash"
    }

    fun sourceDirName(sourceString: String, disallowNonAscii: Boolean): String =
        buildShortName(
            raw = sourceString,
            maxBytes = MAX_SOURCE_DIR_BYTES,
            disallowNonAscii = disallowNonAscii,
            fallbackPrefix = "source",
        )

    fun validSourceDirNames(sourceString: String, disallowNonAscii: Boolean): List<String> = buildList {
        add(sourceDirName(sourceString, disallowNonAscii))
        add(DiskUtil.buildValidFilename(sourceString, disallowNonAscii = disallowNonAscii))
        add(sourceDirName(sourceString, !disallowNonAscii))
        add(DiskUtil.buildValidFilename(sourceString, disallowNonAscii = !disallowNonAscii))
    }.distinct()

    fun mangaDirName(mangaTitle: String, disallowNonAscii: Boolean): String =
        buildShortName(
            raw = mangaTitle,
            maxBytes = MAX_MANGA_DIR_BYTES,
            disallowNonAscii = disallowNonAscii,
            fallbackPrefix = "manga",
        )

    fun validMangaDirNames(mangaTitle: String, disallowNonAscii: Boolean): List<String> = buildList {
        add(mangaDirName(mangaTitle, disallowNonAscii))
        add(DiskUtil.buildValidFilename(mangaTitle, disallowNonAscii = disallowNonAscii))
        add(mangaDirName(mangaTitle, !disallowNonAscii))
        add(DiskUtil.buildValidFilename(mangaTitle, disallowNonAscii = !disallowNonAscii))
    }.distinct()

    fun buildChapterBase(chapterName: String, chapterScanlator: String?): String {
        val sanitized = chapterName.ifBlank { "Chapter" }
        return if (!chapterScanlator.isNullOrBlank()) {
            "${chapterScanlator}_$sanitized"
        } else {
            sanitized
        }
    }

    fun chapterDirName(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAscii: Boolean,
        includeChapterUrlHash: Boolean,
    ): String {
        val base = buildChapterBase(chapterName, chapterScanlator)
        val full = DiskUtil.buildValidFilename(base, maxBytes = Int.MAX_VALUE, disallowNonAscii = disallowNonAscii)
        val overLimit = full.toByteArray(Charsets.UTF_8).size > MAX_CHAPTER_BASE_BYTES
        val urlHash = md5(chapterUrl).take(SHORT_HASH_LENGTH)

        return when {
            includeChapterUrlHash -> {
                val prefix = if (overLimit) {
                    DiskUtil.buildValidFilename(base, maxBytes = MAX_CHAPTER_BASE_BYTES, disallowNonAscii = disallowNonAscii)
                        .trimEnd('.', ' ', '_')
                        .ifEmpty { "Chapter" }
                } else {
                    full
                }
                "$prefix$HASH_SEPARATOR$urlHash"
            }
            overLimit -> {
                val prefixBudget = (MAX_CHAPTER_BASE_BYTES - SHORT_HASH_LENGTH - HASH_SEPARATOR.length).coerceAtLeast(1)
                val prefix = DiskUtil.buildValidFilename(base, maxBytes = prefixBudget, disallowNonAscii = disallowNonAscii)
                    .trimEnd('.', ' ', '_')
                    .ifEmpty { "Chapter" }
                "$prefix$HASH_SEPARATOR$urlHash"
            }
            else -> full
        }
    }

    fun legacyChapterDirName(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAscii: Boolean,
        includeChapterUrlHash: Boolean,
    ): String {
        val base = buildChapterBase(chapterName, chapterScanlator)
        var dirName = DiskUtil.buildValidFilename(base, DiskUtil.MAX_FILE_NAME_BYTES - 11, disallowNonAscii)
        if (includeChapterUrlHash) {
            dirName += "$HASH_SEPARATOR${md5(chapterUrl).take(SHORT_HASH_LENGTH)}"
        }
        return dirName
    }

    fun validChapterDirNames(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAscii: Boolean,
        includeChapterUrlHash: Boolean,
    ): List<String> {
        val base = buildChapterBase(chapterName, chapterScanlator)
        // Order candidates by real-world hit probability: current flags first, then legacy 240B,
        // then single-flag flips, then double flip and v1 unhashed format.
        val candidates = buildList {
            add(chapterDirName(chapterName, chapterScanlator, chapterUrl, disallowNonAscii, includeChapterUrlHash))
            add(legacyChapterDirName(chapterName, chapterScanlator, chapterUrl, disallowNonAscii, includeChapterUrlHash))
            add(chapterDirName(chapterName, chapterScanlator, chapterUrl, disallowNonAscii, !includeChapterUrlHash))
            add(legacyChapterDirName(chapterName, chapterScanlator, chapterUrl, disallowNonAscii, !includeChapterUrlHash))
            add(chapterDirName(chapterName, chapterScanlator, chapterUrl, !disallowNonAscii, includeChapterUrlHash))
            add(legacyChapterDirName(chapterName, chapterScanlator, chapterUrl, !disallowNonAscii, includeChapterUrlHash))
            add(chapterDirName(chapterName, chapterScanlator, chapterUrl, !disallowNonAscii, !includeChapterUrlHash))
            add(legacyChapterDirName(chapterName, chapterScanlator, chapterUrl, !disallowNonAscii, !includeChapterUrlHash))
            // Legacy v1 without hash
            add(DiskUtil.buildValidFilename(base))
        }.distinct()

        return buildList(candidates.size * 2) {
            candidates.forEach { name ->
                add(name)
                add("$name.cbz")
            }
        }
    }

    private val knownChapterExtensions = setOf("cbz", "zip", "cbr", "rar", "7z", "epub", "pdf")

    /**
     * Picks a safe target file/folder name for a chapter moved into LocalSource.
     * Existing names within the safe budget are preserved as-is; overly long names are shortened
     * with a stable URL hash while retaining any known archive extension (e.g. `.cbz`).
     */
    fun localTargetChapterName(
        existingFileName: String,
        isDirectory: Boolean,
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAscii: Boolean,
    ): String {
        val rawExt = if (!isDirectory && existingFileName.contains('.')) {
            existingFileName.substringAfterLast('.')
        } else {
            ""
        }
        val ext = if (rawExt.lowercase() in knownChapterExtensions) ".$rawExt" else ""
        val maxTotalBytes = MAX_CHAPTER_BASE_BYTES + SHORT_HASH_LENGTH + HASH_SEPARATOR.length + ext.length
        if (existingFileName.toByteArray(Charsets.UTF_8).size <= maxTotalBytes) {
            return existingFileName
        }
        val shortened = chapterDirName(
            chapterName = chapterName,
            chapterScanlator = chapterScanlator,
            chapterUrl = chapterUrl,
            disallowNonAscii = disallowNonAscii,
            includeChapterUrlHash = true,
        )
        return "$shortened$ext"
    }

    /** Returns a unique directory name by appending `_2`, `_3`, ... (respecting [maxBytes]). */
    fun makeUniqueDirName(
        preferred: String,
        maxBytes: Int = MAX_MANGA_DIR_BYTES,
        exists: (String) -> Boolean,
    ): String {
        if (!exists(preferred)) return preferred
        var index = 2
        while (true) {
            val suffix = "_$index"
            val trimmed = DiskUtil.truncateToLength(preferred, (maxBytes - suffix.length).coerceAtLeast(1))
                .trimEnd('.', ' ', '_')
                .ifEmpty { FALLBACK_NAME }
            val candidate = "$trimmed$suffix"
            if (!exists(candidate)) return candidate
            index++
        }
    }
}
// KMK <--
