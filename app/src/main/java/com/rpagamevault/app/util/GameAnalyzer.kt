package com.rpagamevault.app.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

data class ZipInspectionResult(
    val zipFile: File,
    val apkEntryName: String?,
    val rpaEntryNames: List<String>,
    val noteText: String,
    val suggestedGameName: String,
    val suggestedRelativePath: String,
    val totalExtractBytes: Long
)

data class ApkMeta(
    val packageName: String,
    val appName: String
)

object GameAnalyzer {

    private val docPathRegex = Regex("(?i)(documents/[A-Za-z0-9._/-]+)")

    fun openZipSafe(file: File): ZipFile {
        return try {
            ZipFile(file, Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            ZipFile(file, Charset.forName("GBK"))
        }
    }

    fun inspectZip(zipFile: File): ZipInspectionResult {
        var apkEntry: String? = null
        val rpaEntries = mutableListOf<String>()
        val notesBuilder = StringBuilder()
        var totalBytes = 0L

        openZipSafe(zipFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry: ZipEntry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.startsWith("__MACOSX/") || name.contains("/._")) continue

                val lower = name.lowercase()
                when {
                    lower.endsWith(".apk") -> {
                        if (apkEntry == null) {
                            apkEntry = name
                            if (entry.size > 0) totalBytes += entry.size
                        }
                    }
                    lower.endsWith(".rpa") -> {
                        rpaEntries.add(name)
                        if (entry.size > 0) totalBytes += entry.size
                    }
                    lower.endsWith(".txt") && entry.size in 1..65536 -> {
                        try {
                            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                            notesBuilder.append(text).append("\n")
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        val noteText = notesBuilder.toString().trim()
        val guessedName = guessNameFromFiles(apkEntry, zipFile.nameWithoutExtension)
        val guessedPath = detectTargetRelativePath(noteText, apkEntry ?: zipFile.name, guessedName)

        return ZipInspectionResult(
            zipFile = zipFile,
            apkEntryName = apkEntry,
            rpaEntryNames = rpaEntries,
            noteText = noteText,
            suggestedGameName = guessedName,
            suggestedRelativePath = guessedPath,
            totalExtractBytes = totalBytes
        )
    }

    fun detectTargetRelativePath(
        noteText: String,
        hintFileName: String,
        fallbackGameName: String
    ): String {
        val match = docPathRegex.find(noteText)
        if (match != null) {
            val raw = match.groupValues[1].trimEnd('/', '.', ',', ')', ']')
            return raw.replaceFirst(Regex("(?i)^documents/"), "Documents/")
        }

        val lower = "$hintFileName $fallbackGameName $noteText".lowercase()
        return when {
            lower.contains("eternum") -> "Documents/Ixalon/com.caribdis.eternum/game"
            lower.contains("ahitr") || lower.contains("house in the rift") || lower.contains("rift") ->
                "Documents/ahitr_storage/game"
            lower.contains("lucky.paradox") || lower.contains("luckyparadox") ->
                "Documents/Renpy-Saves/lucky.paradox/game"
            else -> {
                val safeFolder = fallbackGameName
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .trim('_')
                    .ifBlank { "game_data" }
                "Documents/RenpyGames/$safeFolder/game"
            }
        }
    }

    fun readApkMeta(context: Context, apkFile: File): ApkMeta {
        return try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
            if (info != null) {
                val pkg = info.packageName ?: ""
                val appInfo = info.applicationInfo
                var label = pkg.ifBlank { apkFile.nameWithoutExtension }
                if (appInfo != null) {
                    appInfo.sourceDir = apkFile.absolutePath
                    appInfo.publicSourceDir = apkFile.absolutePath
                    val loaded = appInfo.loadLabel(pm)?.toString()
                    if (!loaded.isNullOrBlank()) {
                        label = loaded
                    }
                }
                ApkMeta(packageName = pkg, appName = label)
            } else {
                ApkMeta(packageName = "", appName = apkFile.nameWithoutExtension)
            }
        } catch (_: Exception) {
            ApkMeta(packageName = "", appName = apkFile.nameWithoutExtension)
        }
    }

    fun isPackageInstalled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return try {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun extractFromZip(
        inspection: ZipInspectionResult,
        targetDataDir: File,
        apkCacheDir: File,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): File? {
        apkCacheDir.mkdirs()
        if (inspection.rpaEntryNames.isNotEmpty()) {
            targetDataDir.mkdirs()
        }

        var extractedApk: File? = null
        val totalBytes = inspection.totalExtractBytes.coerceAtLeast(1L)
        var processedBytes = 0L
        val buffer = ByteArray(256 * 1024)

        openZipSafe(inspection.zipFile).use { zip ->
            val targets = mutableListOf<Pair<String, File>>()

            inspection.apkEntryName?.let { apkEntry ->
                val simpleName = apkEntry.substringAfterLast('/')
                val outApk = File(apkCacheDir, simpleName)
                targets.add(apkEntry to outApk)
                extractedApk = outApk
            }

            inspection.rpaEntryNames.forEach { rpaEntry ->
                val simpleName = rpaEntry.substringAfterLast('/')
                val outRpa = File(targetDataDir, simpleName)
                targets.add(rpaEntry to outRpa)
            }

            for ((entryName, destFile) in targets) {
                val entry = zip.getEntry(entryName) ?: continue
                destFile.parentFile?.mkdirs()
                if (destFile.exists()) destFile.delete()
                val shortName = entryName.substringAfterLast('/')

                zip.getInputStream(entry).use { input ->
                    FileOutputStream(destFile).use { output ->
                        var lastReportTime = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            processedBytes += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportTime >= 150L) {
                                lastReportTime = now
                                val pct = ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                onProgress(
                                    pct,
                                    "正在释放 $shortName (${FileUtils.formatSize(processedBytes)} / ${FileUtils.formatSize(totalBytes)})"
                                )
                            }
                        }
                    }
                }
            }
        }

        onProgress(100, "解压完成")
        return extractedApk
    }

    private fun guessNameFromFiles(apkEntry: String?, zipBaseName: String): String {
        val raw = (apkEntry?.substringAfterLast('/')?.substringBeforeLast('.') ?: zipBaseName)
        return raw
            .replace(Regex("(?i)-release.*$"), "")
            .replace(Regex("(?i)android"), "")
            .replace('_', ' ')
            .trim(' ', '-', '.')
            .ifBlank { zipBaseName }
    }
}
