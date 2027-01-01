package com.rpagamevault.app.util

import android.os.Environment
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale

object FileUtils {

    val storageRoot: File
        @Suppress("DEPRECATION")
        get() = Environment.getExternalStorageDirectory()

    fun resolveRelativePath(relativePath: String): File {
        val cleaned = relativePath.trim().trimStart('/')
        return File(storageRoot, cleaned)
    }

    fun toDisplayRelativePath(absolutePath: String): String {
        val root = storageRoot.absolutePath.trimEnd('/') + "/"
        return if (absolutePath.startsWith(root)) {
            absolutePath.removePrefix(root)
        } else {
            absolutePath
        }
    }

    fun calculateSize(file: File?): Long {
        if (file == null || !file.exists()) return 0L
        if (file.isFile) return file.length()
        var total = 0L
        file.walkTopDown().forEach { child ->
            if (child.isFile) {
                total += child.length()
            }
        }
        return total
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun moveOrCopyFile(
        src: File,
        dst: File,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null
    ) {
        dst.parentFile?.mkdirs()
        if (dst.exists()) {
            dst.delete()
        }
        val total = src.length()
        if (src.renameTo(dst)) {
            onProgress?.invoke(total, total)
            return
        }
        val buffer = ByteArray(256 * 1024)
        var copied = 0L
        FileInputStream(src).use { input ->
            FileOutputStream(dst).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    copied += read
                    onProgress?.invoke(copied, total)
                }
            }
        }
        src.delete()
    }

    fun safeDeleteGameDataDir(dataDirPath: String): Long {
        if (dataDirPath.isBlank()) return 0L
        val target = File(dataDirPath)
        if (!target.exists()) return 0L

        val docsDir = File(storageRoot, "Documents").canonicalFile
        val rootDir = storageRoot.canonicalFile
        val canonicalTarget = target.canonicalFile

        if (canonicalTarget == rootDir ||
            canonicalTarget == docsDir ||
            canonicalTarget == File(storageRoot, "Download").canonicalFile
        ) {
            return 0L
        }

        var deleteRoot = canonicalTarget
        val parent = canonicalTarget.parentFile
        if (canonicalTarget.name.equals("game", ignoreCase = true) &&
            parent != null &&
            parent != docsDir &&
            parent != rootDir &&
            parent.canonicalPath.startsWith(docsDir.canonicalPath + File.separator)
        ) {
            deleteRoot = parent
        }

        val freed = calculateSize(deleteRoot)
        deleteRoot.deleteRecursively()

        var checkParent = deleteRoot.parentFile
        while (checkParent != null &&
            checkParent != docsDir &&
            checkParent != rootDir &&
            checkParent.canonicalPath.startsWith(docsDir.canonicalPath + File.separator)
        ) {
            val children = checkParent.listFiles()
            if (children != null && children.isEmpty()) {
                checkParent.delete()
                checkParent = checkParent.parentFile
            } else {
                break
            }
        }

        return freed
    }
}
