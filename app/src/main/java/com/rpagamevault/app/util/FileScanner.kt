package com.rpagamevault.app.util

import java.io.File

object FileScanner {

    private fun candidateDownloadRoots(): List<File> {
        val root = FileUtils.storageRoot
        return listOf(
            File(root, "Download"),
            File(root, "Browser"),
            File(root, "Quark/Download"),
            File(root, "UCDownloads"),
            File(root, "QQBrowser")
        ).filter { it.exists() && it.isDirectory }
    }

    fun scanByExtensions(extensions: Set<String>, maxDepth: Int = 4): List<File> {
        val found = LinkedHashMap<String, File>()
        for (dir in candidateDownloadRoots()) {
            scanRecursive(dir, extensions, 0, maxDepth, found)
        }
        return found.values.sortedByDescending { it.lastModified() }
    }

    fun scanResidualLargeFiles(minBytes: Long = 50L * 1024L * 1024L): List<File> {
        val extensions = setOf("zip", "apk", "rpa", "7z", "rar")
        val found = LinkedHashMap<String, File>()
        for (dir in candidateDownloadRoots()) {
            scanRecursive(dir, extensions, 0, 4, found)
        }
        return found.values
            .filter { it.length() >= minBytes }
            .sortedByDescending { it.length() }
    }

    private fun scanRecursive(
        dir: File,
        extensions: Set<String>,
        depth: Int,
        maxDepth: Int,
        out: MutableMap<String, File>
    ) {
        if (depth > maxDepth) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                scanRecursive(child, extensions, depth + 1, maxDepth, out)
            } else if (child.isFile) {
                val ext = child.extension.lowercase()
                if (ext in extensions) {
                    out[child.absolutePath] = child
                }
            }
        }
    }
}
