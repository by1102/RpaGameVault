package com.rpagamevault.app.util

import kotlinx.coroutines.CancellationException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ScannedFile(
    val file: File,
    val name: String,
    val extension: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val displayParentPath: String,
    val displayTime: String = ""
) {
    fun toListLabel(): String {
        return "$name\n${FileUtils.formatSize(sizeBytes)} · $displayParentPath"
    }

    fun toCompactLabel(): String {
        return "$name (${FileUtils.formatSize(sizeBytes)})"
    }
}

object FileScanner {

    private const val DEFAULT_MAX_DEPTH = 4
    private const val DEFAULT_MAX_DIRS = 1500
    private const val PROGRESS_INTERVAL_MS = 120L

    private val skippedDirNames = setOf(
        "android",
        "cache",
        "caches",
        "thumbnails",
        "temp",
        "tmp",
        "log",
        "logs",
        "node_modules",
        "__macosx"
    )

    private class ScanState(
        val visitedDirs: HashSet<String> = HashSet(),
        val found: LinkedHashMap<String, ScannedFile> = LinkedHashMap(),
        val timeFormat: SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()),
        var scannedDirCount: Int = 0,
        var lastProgressTime: Long = 0L
    )

    private fun candidateDownloadRoots(): List<File> {
        val root = FileUtils.storageRoot
        val candidates = listOf(
            File(root, "Download"),
            File(root, "Browser"),
            File(root, "Quark/Download"),
            File(root, "QuarkDownloads"),
            File(root, "BaiduNetdisk"),
            File(root, "UCDownloads"),
            File(root, "QQBrowser"),
            File(root, "Tencent/QQfile_recv")
        )
        val seen = HashSet<String>()
        val result = mutableListOf<File>()
        for (dir in candidates) {
            if (!dir.exists() || !dir.isDirectory) continue
            val key = canonicalOrAbsolute(dir)
            if (seen.add(key)) {
                result.add(dir)
            }
        }
        return result
    }

    fun scanByExtensions(
        extensions: Set<String>,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxDirs: Int = DEFAULT_MAX_DIRS,
        shouldContinue: () -> Boolean = { true },
        onProgress: ((scannedDirs: Int, matchedCount: Int) -> Unit)? = null
    ): List<ScannedFile> {
        val normalizedExts = extensions.map { it.lowercase(Locale.ROOT) }.toSet()
        val state = ScanState()
        for (dir in candidateDownloadRoots()) {
            if (!shouldContinue()) break
            scanRecursive(
                dir = dir,
                extensions = normalizedExts,
                depth = 0,
                maxDepth = maxDepth,
                maxDirs = maxDirs,
                shouldContinue = shouldContinue,
                onProgress = onProgress,
                state = state
            )
        }
        if (!shouldContinue()) {
            throw CancellationException("扫描已取消")
        }
        onProgress?.invoke(state.scannedDirCount, state.found.size)
        return state.found.values.sortedByDescending { it.lastModified }
    }

    fun scanResidualLargeFiles(
        minBytes: Long = 50L * 1024L * 1024L,
        shouldContinue: () -> Boolean = { true },
        onProgress: ((scannedDirs: Int, matchedCount: Int) -> Unit)? = null
    ): List<ScannedFile> {
        val extensions = setOf("zip", "apk", "rpa", "7z", "rar")
        return scanByExtensions(
            extensions = extensions,
            maxDepth = DEFAULT_MAX_DEPTH,
            maxDirs = DEFAULT_MAX_DIRS,
            shouldContinue = shouldContinue,
            onProgress = onProgress
        ).filter { it.sizeBytes >= minBytes }
            .sortedByDescending { it.sizeBytes }
    }

    private fun scanRecursive(
        dir: File,
        extensions: Set<String>,
        depth: Int,
        maxDepth: Int,
        maxDirs: Int,
        shouldContinue: () -> Boolean,
        onProgress: ((scannedDirs: Int, matchedCount: Int) -> Unit)?,
        state: ScanState
    ) {
        if (!shouldContinue() || depth > maxDepth || state.scannedDirCount >= maxDirs) return

        val dirKey = canonicalOrAbsolute(dir)
        if (!state.visitedDirs.add(dirKey)) return

        state.scannedDirCount++
        val now = System.currentTimeMillis()
        if (onProgress != null && now - state.lastProgressTime >= PROGRESS_INTERVAL_MS) {
            state.lastProgressTime = now
            onProgress(state.scannedDirCount, state.found.size)
        }

        val children = dir.listFiles() ?: return
        val parentDisplayPath = FileUtils.toDisplayRelativePath(dir.absolutePath)

        for (child in children) {
            if (!shouldContinue()) return
            val name = child.name
            if (name.startsWith(".")) continue

            if (child.isDirectory) {
                if (name.lowercase(Locale.ROOT) in skippedDirNames) continue
                scanRecursive(
                    dir = child,
                    extensions = extensions,
                    depth = depth + 1,
                    maxDepth = maxDepth,
                    maxDirs = maxDirs,
                    shouldContinue = shouldContinue,
                    onProgress = onProgress,
                    state = state
                )
            } else {
                val ext = child.extension.lowercase(Locale.ROOT)
                if (ext in extensions && child.isFile) {
                    val absPath = child.absolutePath
                    if (!state.found.containsKey(absPath)) {
                        val modified = child.lastModified()
                        val displayTime = if (modified > 0L) {
                            state.timeFormat.format(Date(modified))
                        } else {
                            ""
                        }
                        state.found[absPath] = ScannedFile(
                            file = child,
                            name = name,
                            extension = ext,
                            sizeBytes = child.length(),
                            lastModified = modified,
                            displayParentPath = parentDisplayPath,
                            displayTime = displayTime
                        )
                    }
                }
            }
        }
    }

    private fun canonicalOrAbsolute(file: File): String {
        return try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
    }
}
