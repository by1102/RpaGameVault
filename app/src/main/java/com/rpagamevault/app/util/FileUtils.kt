package com.rpagamevault.app.util

import android.os.Environment
import android.os.StatFs
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale

object FileUtils {

    val storageRoot: File
        @Suppress("DEPRECATION")
        get() = Environment.getExternalStorageDirectory()

    fun resolveRelativePath(relativePath: String): File {
        val normalized = relativePath.trim().replace('\\', '/').trimStart('/')
        require(normalized.isNotEmpty()) { "目标路径不能为空" }
        require(normalized.indexOf('\u0000') < 0) { "目标路径包含非法字符" }
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        require(segments.none { it == ".." || it == "." }) {
            "目标路径禁止包含 .. 或非法相对段：$relativePath"
        }

        val canonicalRoot = storageRoot.canonicalFile
        val resolved = File(canonicalRoot, segments.joinToString(File.separator)).canonicalFile
        val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separatorChar
        require(resolved.path.startsWith(rootPrefix)) {
            "目标路径超出手机存储根目录：$relativePath"
        }
        return resolved
    }

    fun toDisplayRelativePath(absolutePath: String): String {
        val root = storageRoot.absolutePath.trimEnd('/') + "/"
        return if (absolutePath.startsWith(root)) {
            absolutePath.removePrefix(root)
        } else {
            absolutePath
        }
    }

    fun getAvailableBytes(dir: File): Long {
        return try {
            var current: File? = dir
            while (current != null && !current.exists()) {
                current = current.parentFile
            }
            val target = current ?: storageRoot
            StatFs(target.absolutePath).availableBytes
        } catch (_: Exception) {
            -1L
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
        val total = src.length()
        val canonicalSrc = try { src.canonicalFile } catch (_: Exception) { src.absoluteFile }
        val canonicalDst = try { dst.canonicalFile } catch (_: Exception) { dst.absoluteFile }
        if (canonicalSrc == canonicalDst) {
            onProgress?.invoke(total, total)
            return
        }

        val partFile = File(dst.parentFile, "${dst.name}.${System.nanoTime()}.part")
        var backupFile: File? = null

        if (dst.exists()) {
            val bak = File(dst.parentFile, "${dst.name}.${System.nanoTime()}.bak")
            if (dst.renameTo(bak)) {
                backupFile = bak
            } else {
                throw java.io.IOException("无法备份已有目标文件：${dst.absolutePath}")
            }
        }

        if (src.renameTo(dst)) {
            backupFile?.delete()
            onProgress?.invoke(total, total)
            return
        }

        val buffer = ByteArray(256 * 1024)
        var copied = 0L
        var lastReportTime = 0L
        try {
            FileInputStream(src).use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportTime >= 150L) {
                            lastReportTime = now
                            onProgress?.invoke(copied, total)
                        }
                    }
                    output.flush()
                }
            }
            if (!partFile.renameTo(dst)) {
                backupFile?.renameTo(dst)
                throw java.io.IOException("无法重命名临时文件到目标路径：${dst.absolutePath}")
            }
            backupFile?.delete()
            onProgress?.invoke(total, total)
            src.delete()
        } catch (e: Exception) {
            partFile.delete()
            val bak = backupFile
            if (bak != null && bak.exists() && !dst.exists()) {
                bak.renameTo(dst)
            }
            throw e
        }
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
