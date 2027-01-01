package com.rpagamevault.app.util

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log
import com.github.junrar.Archive as RarArchive
import com.github.junrar.exception.RarException
import com.github.junrar.rarfile.FileHeader as RarFileHeader
import com.github.junrar.volume.FileVolumeManager
import kotlinx.coroutines.CancellationException
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry as ApacheZipEntry
import org.apache.commons.compress.archivers.zip.ZipFile as ApacheZipFile
import org.apache.commons.compress.archivers.zip.ZipMethod as ApacheZipMethod
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.CRC32

enum class ArchiveErrorType {
    FILE_NOT_FOUND,
    PERMISSION_DENIED,
    EMPTY_FILE,
    UNSUPPORTED_7Z,
    UNSUPPORTED_RAR,
    NOT_A_ZIP_HTML,
    SPLIT_ARCHIVE_INCOMPLETE,
    TRUNCATED_OR_CORRUPTED,
    WRONG_PASSWORD,
    PASSWORD_REQUIRED,
    UNSUPPORTED_COMPRESSION,
    UNSAFE_PATH,
    INSUFFICIENT_SPACE,
    UNKNOWN
}

class ArchiveReadException(
    val errorType: ArchiveErrorType,
    val userMessage: String,
    val technicalDetail: String,
    cause: Throwable? = null
) : Exception(userMessage, cause)

enum class ZipEngine {
    ZIP4J,
    COMMONS_COMPRESS,
    SEVEN_Z,
    RAR
}

enum class DetectedFormat {
    ZIP,
    SEVEN_Z,
    RAR,
    UNKNOWN
}

data class ZipEntryRef(
    val headerIndex: Int,
    val rawHeaderName: String,
    val entryName: String,
    val safeFileName: String,
    val uncompressedSize: Long,
    val crc: Long,
    val isEncrypted: Boolean,
    val compressionMethod: Int = -1
)

data class ZipInspectionResult(
    val zipFile: File,
    val apkEntry: ZipEntryRef?,
    val rpaEntries: List<ZipEntryRef>,
    val noteText: String,
    val suggestedGameName: String,
    val suggestedRelativePath: String,
    val totalExtractBytes: Long,
    val isEncrypted: Boolean,
    val charsetName: String?,
    val engine: ZipEngine = ZipEngine.ZIP4J,
    val compressionSummary: String = ""
) {
    val apkEntryName: String?
        get() = apkEntry?.entryName

    val rpaEntryNames: List<String>
        get() = rpaEntries.map { it.entryName }
}

data class ApkMeta(
    val packageName: String,
    val appName: String
)

object GameAnalyzer {

    private const val TAG = "GameAnalyzer"
    private const val MAX_SINGLE_NOTE_BYTES = 64 * 1024
    private const val MAX_TOTAL_NOTE_BYTES = 256 * 1024
    private const val MAX_TXT_ENTRIES = 16
    private const val SPACE_SAFETY_MARGIN_BYTES = 32L * 1024L * 1024L

    private val docPathRegex = Regex("(?i)(documents/[A-Za-z0-9._/-]+)")

    private data class PreflightInfo(
        val fileSize: Long,
        val magicHex: String,
        val hasZipMagic: Boolean,
        val detectedFormat: DetectedFormat
    )

    private data class LoadedHeaders(
        val headers: List<FileHeader>,
        val displayNames: List<String>,
        val charsetName: String?,
        val isSplitArchive: Boolean,
        val splitFiles: List<File>
    )

    fun inspectZip(
        zipFile: File,
        password: String? = null,
        isCancelled: () -> Boolean = { false }
    ): ZipInspectionResult {
        if (isCancelled()) throw CancellationException("用户取消分析")
        val preflight = preflightCheck(zipFile)
        if (isCancelled()) throw CancellationException("用户取消分析")

        return when (preflight.detectedFormat) {
            DetectedFormat.SEVEN_Z -> inspectWithSevenZ(zipFile, preflight, password, isCancelled)
            DetectedFormat.RAR -> inspectWithRar(zipFile, preflight, password, isCancelled)
            DetectedFormat.ZIP, DetectedFormat.UNKNOWN -> {
                try {
                    inspectWithZip4j(zipFile, preflight, password, isCancelled)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ArchiveReadException) {
                    val shouldFallback = e.errorType == ArchiveErrorType.UNSUPPORTED_COMPRESSION ||
                        (e.errorType == ArchiveErrorType.UNKNOWN && preflight.hasZipMagic && password.isNullOrEmpty())
                    if (shouldFallback) {
                        Log.i(TAG, "Zip4j fallback to Commons Compress: ${e.technicalDetail}")
                        inspectWithCommonsCompress(zipFile, preflight, isCancelled)
                    } else {
                        throw e
                    }
                }
            }
        }
    }

    private fun inspectWithZip4j(
        zipFile: File,
        preflight: PreflightInfo,
        password: String?,
        isCancelled: () -> Boolean
    ): ZipInspectionResult {
        val loaded = loadZipHeaders(zipFile, preflight, isCancelled)

        if (loaded.isSplitArchive) {
            val missingPart = loaded.splitFiles.firstOrNull { !it.exists() || !it.isFile || !it.canRead() }
            if (missingPart != null) {
                throw ArchiveReadException(
                    errorType = ArchiveErrorType.SPLIT_ARCHIVE_INCOMPLETE,
                    userMessage = "检测到这是分卷 ZIP 压缩包，但缺少或无法读取分卷文件「${missingPart.name}」。\n\n请将全部分卷下载到同一文件夹后再导入。",
                    technicalDetail = buildDiag(zipFile, preflight, "splitArchive=true, missing=${missingPart.name}")
                )
            }
        }

        var apkEntry: ZipEntryRef? = null
        val rpaByLeaf = LinkedHashMap<String, ZipEntryRef>()
        val txtIndices = mutableListOf<Int>()
        var totalBytes = 0L

        for (index in loaded.headers.indices) {
            if (isCancelled()) throw CancellationException("用户取消分析")
            val header = loaded.headers[index]
            if (header.isDirectory) continue

            val rawHeaderName = header.fileName.orEmpty()
            val rawDisplayName = loaded.displayNames.getOrElse(index) { rawHeaderName }
            val normalized = normalizeEntryPath(rawDisplayName)
            val safeLeaf = extractSafeLeafName(normalized) ?: continue
            if (isMacOsJunk(normalized, safeLeaf)) continue

            val lower = safeLeaf.lowercase(Locale.ROOT)
            val size = header.uncompressedSize.coerceAtLeast(0L)

            when {
                lower.endsWith(".apk") -> {
                    if (apkEntry == null) {
                        verifySupportedCompression(header, safeLeaf, zipFile, preflight)
                        apkEntry = ZipEntryRef(
                            headerIndex = index,
                            rawHeaderName = rawHeaderName,
                            entryName = normalized,
                            safeFileName = safeLeaf,
                            uncompressedSize = size,
                            crc = header.crc,
                            isEncrypted = header.isEncrypted
                        )
                        totalBytes = safeAddBytes(totalBytes, size)
                    }
                }
                lower.endsWith(".rpa") -> {
                    verifySupportedCompression(header, safeLeaf, zipFile, preflight)
                    val existing = rpaByLeaf[safeLeaf]
                    if (existing == null) {
                        rpaByLeaf[safeLeaf] = ZipEntryRef(
                            headerIndex = index,
                            rawHeaderName = rawHeaderName,
                            entryName = normalized,
                            safeFileName = safeLeaf,
                            uncompressedSize = size,
                            crc = header.crc,
                            isEncrypted = header.isEncrypted
                        )
                        totalBytes = safeAddBytes(totalBytes, size)
                    } else if (size > existing.uncompressedSize) {
                        totalBytes = safeAddBytes((totalBytes - existing.uncompressedSize).coerceAtLeast(0L), size)
                        rpaByLeaf[safeLeaf] = ZipEntryRef(
                            headerIndex = index,
                            rawHeaderName = rawHeaderName,
                            entryName = normalized,
                            safeFileName = safeLeaf,
                            uncompressedSize = size,
                            crc = header.crc,
                            isEncrypted = header.isEncrypted
                        )
                    }
                }
                lower.endsWith(".txt") && size in 1..MAX_SINGLE_NOTE_BYTES -> {
                    txtIndices.add(index)
                }
            }
        }

        val rpaEntries = rpaByLeaf.values.toList()
        val isEncrypted = (apkEntry?.isEncrypted == true) ||
            rpaEntries.any { it.isEncrypted } ||
            txtIndices.any { loaded.headers[it].isEncrypted }

        val noteText = readNotesAndVerifyPassword(
            zipFile = zipFile,
            preflight = preflight,
            headers = loaded.headers,
            charsetName = loaded.charsetName,
            password = password,
            apkEntry = apkEntry,
            rpaEntries = rpaEntries,
            txtIndices = txtIndices,
            isEncrypted = isEncrypted,
            isCancelled = isCancelled
        )

        val guessedName = guessNameFromFiles(apkEntry?.safeFileName, zipFile.nameWithoutExtension)
        val guessedPath = detectTargetRelativePath(
            noteText = noteText,
            hintFileName = apkEntry?.entryName ?: zipFile.name,
            fallbackGameName = guessedName
        )

        return ZipInspectionResult(
            zipFile = zipFile,
            apkEntry = apkEntry,
            rpaEntries = rpaEntries,
            noteText = noteText,
            suggestedGameName = guessedName,
            suggestedRelativePath = guessedPath,
            totalExtractBytes = totalBytes,
            isEncrypted = isEncrypted,
            charsetName = loaded.charsetName,
            engine = ZipEngine.ZIP4J,
            compressionSummary = ""
        )
    }

    private fun inspectWithCommonsCompress(
        zipFile: File,
        preflight: PreflightInfo,
        isCancelled: () -> Boolean
    ): ZipInspectionResult {
        var apkEntry: ZipEntryRef? = null
        val rpaByLeaf = LinkedHashMap<String, ZipEntryRef>()
        val notesBuilder = StringBuilder()
        var totalBytes = 0L
        var totalNoteBytes = 0
        var attemptedTxtCount = 0

        try {
            ApacheZipFile.builder()
                .setFile(zipFile)
                .setCharset(Charsets.UTF_8)
                .get()
                .use { apacheZip ->
                    val entriesEnum = apacheZip.entries
                    var index = 0
                    while (entriesEnum.hasMoreElements()) {
                        if (isCancelled()) throw CancellationException("用户取消分析")
                        val entry = entriesEnum.nextElement()
                        val currentIndex = index++
                        if (entry.isDirectory) continue

                        val rawHeaderName = entry.name.orEmpty()
                        val displayName = decodeApacheEntryName(entry)
                        val normalized = normalizeEntryPath(displayName)
                        val safeLeaf = extractSafeLeafName(normalized) ?: continue
                        if (isMacOsJunk(normalized, safeLeaf)) continue

                        val lower = safeLeaf.lowercase(Locale.ROOT)
                        val size = entry.size.coerceAtLeast(0L)

                        when {
                            lower.endsWith(".apk") -> {
                                if (apkEntry == null) {
                                    verifyApacheEntryReadable(apacheZip, entry, safeLeaf, zipFile, preflight)
                                    apkEntry = ZipEntryRef(
                                        headerIndex = currentIndex,
                                        rawHeaderName = rawHeaderName,
                                        entryName = normalized,
                                        safeFileName = safeLeaf,
                                        uncompressedSize = size,
                                        crc = entry.crc,
                                        isEncrypted = false,
                                        compressionMethod = entry.method
                                    )
                                    totalBytes = safeAddBytes(totalBytes, size)
                                }
                            }
                            lower.endsWith(".rpa") -> {
                                verifyApacheEntryReadable(apacheZip, entry, safeLeaf, zipFile, preflight)
                                val existing = rpaByLeaf[safeLeaf]
                                if (existing == null) {
                                    rpaByLeaf[safeLeaf] = ZipEntryRef(
                                        headerIndex = currentIndex,
                                        rawHeaderName = rawHeaderName,
                                        entryName = normalized,
                                        safeFileName = safeLeaf,
                                        uncompressedSize = size,
                                        crc = entry.crc,
                                        isEncrypted = false,
                                        compressionMethod = entry.method
                                    )
                                    totalBytes = safeAddBytes(totalBytes, size)
                                } else if (size > existing.uncompressedSize) {
                                    totalBytes = safeAddBytes((totalBytes - existing.uncompressedSize).coerceAtLeast(0L), size)
                                    rpaByLeaf[safeLeaf] = ZipEntryRef(
                                        headerIndex = currentIndex,
                                        rawHeaderName = rawHeaderName,
                                        entryName = normalized,
                                        safeFileName = safeLeaf,
                                        uncompressedSize = size,
                                        crc = entry.crc,
                                        isEncrypted = false,
                                        compressionMethod = entry.method
                                    )
                                }
                            }
                            lower.endsWith(".txt") &&
                                size in 1..MAX_SINGLE_NOTE_BYTES &&
                                totalNoteBytes < MAX_TOTAL_NOTE_BYTES &&
                                attemptedTxtCount < MAX_TXT_ENTRIES -> {
                                if (apacheZip.canReadEntryData(entry)) {
                                    attemptedTxtCount++
                                    try {
                                        val remaining = (MAX_TOTAL_NOTE_BYTES - totalNoteBytes)
                                            .coerceAtMost(MAX_SINGLE_NOTE_BYTES)
                                        val bytes = apacheZip.getInputStream(entry).use {
                                            readBoundedBytes(it, remaining, isCancelled)
                                        }
                                        if (bytes.isNotEmpty()) {
                                            totalNoteBytes += bytes.size
                                            notesBuilder.append(decodeTextBytesSmart(bytes)).append("\n")
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Log.w(TAG, "Skip unreadable txt entry(commons): $safeLeaf (${e.message})")
                                    }
                                }
                            }
                        }
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArchiveReadException) {
            throw e
        } catch (e: Exception) {
            throw classifyZipError(e, zipFile, preflight, stage = "读取压缩包目录(扩展引擎)")
        }

        val rpaEntries = rpaByLeaf.values.toList()
        val noteText = notesBuilder.toString().trim()
        val guessedName = guessNameFromFiles(apkEntry?.safeFileName, zipFile.nameWithoutExtension)
        val guessedPath = detectTargetRelativePath(
            noteText = noteText,
            hintFileName = apkEntry?.entryName ?: zipFile.name,
            fallbackGameName = guessedName
        )

        val compressionSummary = buildList {
            apkEntry?.let { add(formatZipMethod(it.compressionMethod)) }
            rpaEntries.forEach { add(formatZipMethod(it.compressionMethod)) }
        }.distinct().joinToString(" / ")

        return ZipInspectionResult(
            zipFile = zipFile,
            apkEntry = apkEntry,
            rpaEntries = rpaEntries,
            noteText = noteText,
            suggestedGameName = guessedName,
            suggestedRelativePath = guessedPath,
            totalExtractBytes = totalBytes,
            isEncrypted = false,
            charsetName = null,
            engine = ZipEngine.COMMONS_COMPRESS,
            compressionSummary = compressionSummary
        )
    }

    private fun inspectWithSevenZ(
        archiveFile: File,
        preflight: PreflightInfo,
        password: String?,
        isCancelled: () -> Boolean
    ): ZipInspectionResult {
        val hasPassword = !password.isNullOrEmpty()
        var apkEntry: ZipEntryRef? = null
        val rpaByLeaf = LinkedHashMap<String, ZipEntryRef>()
        val notesBuilder = StringBuilder()
        val methodLabels = LinkedHashSet<String>()
        var totalBytes = 0L
        var totalNoteBytes = 0
        var attemptedTxtCount = 0
        var anyEncrypted = false
        var passwordVerified = false
        var firstEncryptedEntry: SevenZArchiveEntry? = null

        try {
            openSevenZ(archiveFile, password).use { sevenZ ->
                var index = 0
                for (entry in sevenZ.entries) {
                    if (isCancelled()) throw CancellationException("用户取消分析")
                    val currentIndex = index++
                    if (entry.isDirectory) continue

                    val rawName = entry.name.orEmpty()
                    val normalized = normalizeEntryPath(rawName)
                    val safeLeaf = extractSafeLeafName(normalized) ?: continue
                    if (isMacOsJunk(normalized, safeLeaf)) continue

                    val entryEncrypted = entry.contentMethods?.any { it.method == SevenZMethod.AES256SHA256 } == true
                    if (entryEncrypted) {
                        anyEncrypted = true
                        if (firstEncryptedEntry == null) {
                            firstEncryptedEntry = entry
                        }
                    }

                    val lower = safeLeaf.lowercase(Locale.ROOT)
                    val size = entry.size.coerceAtLeast(0L)
                    val crc = if (entry.hasCrc) entry.crcValue else -1L

                    when {
                        lower.endsWith(".apk") -> {
                            if (apkEntry == null) {
                                entry.contentMethods?.forEach { cfg ->
                                    if (cfg.method != SevenZMethod.AES256SHA256) {
                                        methodLabels.add(cfg.method.name)
                                    }
                                }
                                apkEntry = ZipEntryRef(
                                    headerIndex = currentIndex,
                                    rawHeaderName = rawName,
                                    entryName = normalized,
                                    safeFileName = safeLeaf,
                                    uncompressedSize = size,
                                    crc = crc,
                                    isEncrypted = entryEncrypted
                                )
                                totalBytes = safeAddBytes(totalBytes, size)
                            }
                        }
                        lower.endsWith(".rpa") -> {
                            entry.contentMethods?.forEach { cfg ->
                                if (cfg.method != SevenZMethod.AES256SHA256) {
                                    methodLabels.add(cfg.method.name)
                                }
                            }
                            val existing = rpaByLeaf[safeLeaf]
                            if (existing == null) {
                                rpaByLeaf[safeLeaf] = ZipEntryRef(
                                    headerIndex = currentIndex,
                                    rawHeaderName = rawName,
                                    entryName = normalized,
                                    safeFileName = safeLeaf,
                                    uncompressedSize = size,
                                    crc = crc,
                                    isEncrypted = entryEncrypted
                                )
                                totalBytes = safeAddBytes(totalBytes, size)
                            } else if (size > existing.uncompressedSize) {
                                totalBytes = safeAddBytes((totalBytes - existing.uncompressedSize).coerceAtLeast(0L), size)
                                rpaByLeaf[safeLeaf] = ZipEntryRef(
                                    headerIndex = currentIndex,
                                    rawHeaderName = rawName,
                                    entryName = normalized,
                                    safeFileName = safeLeaf,
                                    uncompressedSize = size,
                                    crc = crc,
                                    isEncrypted = entryEncrypted
                                )
                            }
                        }
                        lower.endsWith(".txt") &&
                            size in 1..MAX_SINGLE_NOTE_BYTES &&
                            totalNoteBytes < MAX_TOTAL_NOTE_BYTES &&
                            attemptedTxtCount < MAX_TXT_ENTRIES &&
                            (!entryEncrypted || hasPassword) -> {
                            attemptedTxtCount++
                            try {
                                val remaining = (MAX_TOTAL_NOTE_BYTES - totalNoteBytes)
                                    .coerceAtMost(MAX_SINGLE_NOTE_BYTES)
                                val bytes = sevenZ.getInputStream(entry).use {
                                    readBoundedBytes(it, remaining, isCancelled)
                                }
                                if (entryEncrypted) {
                                    passwordVerified = true
                                }
                                if (bytes.isNotEmpty()) {
                                    totalNoteBytes += bytes.size
                                    notesBuilder.append(decodeTextBytesSmart(bytes)).append("\n")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: PasswordRequiredException) {
                                throw e
                            } catch (e: Exception) {
                                if (entryEncrypted && hasPassword) {
                                    throw e
                                }
                                Log.w(TAG, "Skip unreadable txt entry(7z): $safeLeaf (${e.message})")
                            }
                        }
                    }
                }

                if (anyEncrypted && hasPassword && !passwordVerified) {
                    val verifyEntry = firstEncryptedEntry
                    if (verifyEntry != null) {
                        sevenZ.getInputStream(verifyEntry).use { input ->
                            val probe = ByteArray(4096)
                            var totalRead = 0
                            while (totalRead < probe.size) {
                                if (isCancelled()) throw CancellationException("用户取消分析")
                                val n = input.read(probe, 0, probe.size - totalRead)
                                if (n <= 0) break
                                totalRead += n
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArchiveReadException) {
            throw e
        } catch (e: PasswordRequiredException) {
            throw if (!hasPassword) {
                ArchiveReadException(
                    errorType = ArchiveErrorType.PASSWORD_REQUIRED,
                    userMessage = "该 7z 压缩包已加密，请输入解压密码以继续。",
                    technicalDetail = buildDiag(archiveFile, preflight, "engine=7z, ex=PasswordRequiredException"),
                    cause = e
                )
            } else {
                ArchiveReadException(
                    errorType = ArchiveErrorType.WRONG_PASSWORD,
                    userMessage = "解压密码错误，请核对后重新输入。",
                    technicalDetail = buildDiag(archiveFile, preflight, "engine=7z, ex=PasswordRequiredException"),
                    cause = e
                )
            }
        } catch (e: Exception) {
            throw classifySevenZOrRarError(e, archiveFile, preflight, "7z", hasPassword, anyEncrypted, "读取压缩包目录(7z)")
        }

        val rpaEntries = rpaByLeaf.values.toList()
        val noteText = notesBuilder.toString().trim()
        val guessedName = guessNameFromFiles(apkEntry?.safeFileName, archiveFile.nameWithoutExtension)
        val guessedPath = detectTargetRelativePath(
            noteText = noteText,
            hintFileName = apkEntry?.entryName ?: archiveFile.name,
            fallbackGameName = guessedName
        )
        val summary = if (methodLabels.isEmpty()) "7z" else "7z (${methodLabels.joinToString(" / ")})"

        return ZipInspectionResult(
            zipFile = archiveFile,
            apkEntry = apkEntry,
            rpaEntries = rpaEntries,
            noteText = noteText,
            suggestedGameName = guessedName,
            suggestedRelativePath = guessedPath,
            totalExtractBytes = totalBytes,
            isEncrypted = anyEncrypted,
            charsetName = null,
            engine = ZipEngine.SEVEN_Z,
            compressionSummary = summary
        )
    }

    private fun inspectWithRar(
        archiveFile: File,
        preflight: PreflightInfo,
        password: String?,
        isCancelled: () -> Boolean
    ): ZipInspectionResult {
        val hasPassword = !password.isNullOrEmpty()
        var apkEntry: ZipEntryRef? = null
        val rpaByLeaf = LinkedHashMap<String, ZipEntryRef>()
        val notesBuilder = StringBuilder()
        var totalBytes = 0L
        var totalNoteBytes = 0
        var attemptedTxtCount = 0
        var anyEncrypted = false
        var passwordVerified = false
        var firstEncryptedHeader: RarFileHeader? = null

        try {
            openRar(archiveFile, password).use { rar ->
                if (rar.isEncrypted && !hasPassword) {
                    throw ArchiveReadException(
                        errorType = ArchiveErrorType.PASSWORD_REQUIRED,
                        userMessage = "该 RAR 压缩包已加密，请输入解压密码以继续。",
                        technicalDetail = buildDiag(archiveFile, preflight, "engine=rar, headerEncrypted=true")
                    )
                }

                val headers = rar.fileHeaders ?: emptyList()
                for ((index, header) in headers.withIndex()) {
                    if (isCancelled()) throw CancellationException("用户取消分析")
                    if (header.isDirectory) continue

                    val rawName = header.fileName.orEmpty()
                    val normalized = normalizeEntryPath(rawName)
                    val safeLeaf = extractSafeLeafName(normalized) ?: continue
                    if (isMacOsJunk(normalized, safeLeaf)) continue

                    val entryEncrypted = header.isEncrypted
                    if (entryEncrypted) {
                        anyEncrypted = true
                        if (firstEncryptedHeader == null) {
                            firstEncryptedHeader = header
                        }
                    }

                    val lower = safeLeaf.lowercase(Locale.ROOT)
                    val size = header.fullUnpackSize.coerceAtLeast(0L)

                    when {
                        lower.endsWith(".apk") -> {
                            if (apkEntry == null) {
                                apkEntry = ZipEntryRef(
                                    headerIndex = index,
                                    rawHeaderName = rawName,
                                    entryName = normalized,
                                    safeFileName = safeLeaf,
                                    uncompressedSize = size,
                                    crc = -1L,
                                    isEncrypted = entryEncrypted
                                )
                                totalBytes = safeAddBytes(totalBytes, size)
                            }
                        }
                        lower.endsWith(".rpa") -> {
                            val existing = rpaByLeaf[safeLeaf]
                            if (existing == null) {
                                rpaByLeaf[safeLeaf] = ZipEntryRef(
                                    headerIndex = index,
                                    rawHeaderName = rawName,
                                    entryName = normalized,
                                    safeFileName = safeLeaf,
                                    uncompressedSize = size,
                                    crc = -1L,
                                    isEncrypted = entryEncrypted
                                )
                                totalBytes = safeAddBytes(totalBytes, size)
                            } else if (size > existing.uncompressedSize) {
                                totalBytes = safeAddBytes((totalBytes - existing.uncompressedSize).coerceAtLeast(0L), size)
                                rpaByLeaf[safeLeaf] = ZipEntryRef(
                                    headerIndex = index,
                                    rawHeaderName = rawName,
                                    entryName = normalized,
                                    safeFileName = safeLeaf,
                                    uncompressedSize = size,
                                    crc = -1L,
                                    isEncrypted = entryEncrypted
                                )
                            }
                        }
                        lower.endsWith(".txt") &&
                            size in 1..MAX_SINGLE_NOTE_BYTES &&
                            totalNoteBytes < MAX_TOTAL_NOTE_BYTES &&
                            attemptedTxtCount < MAX_TXT_ENTRIES &&
                            (!entryEncrypted || hasPassword) -> {
                            attemptedTxtCount++
                            try {
                                val remaining = (MAX_TOTAL_NOTE_BYTES - totalNoteBytes)
                                    .coerceAtMost(MAX_SINGLE_NOTE_BYTES)
                                val bounded = ByteArrayOutputStream()
                                val limitedOut = object : OutputStream() {
                                    override fun write(b: Int) {
                                        if (bounded.size() < remaining) {
                                            bounded.write(b)
                                        }
                                    }

                                    override fun write(b: ByteArray, off: Int, len: Int) {
                                        if (isCancelled()) throw CancellationException("用户取消分析")
                                        val space = remaining - bounded.size()
                                        if (space > 0) {
                                            bounded.write(b, off, minOf(len, space))
                                        }
                                    }
                                }
                                rar.extractFile(header, limitedOut)
                                if (entryEncrypted) {
                                    passwordVerified = true
                                }
                                val bytes = bounded.toByteArray()
                                if (bytes.isNotEmpty()) {
                                    totalNoteBytes += bytes.size
                                    notesBuilder.append(decodeTextBytesSmart(bytes)).append("\n")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (entryEncrypted && hasPassword) {
                                    throw e
                                }
                                Log.w(TAG, "Skip unreadable txt entry(rar): $safeLeaf (${e.message})")
                            }
                        }
                    }
                }

                if (anyEncrypted && hasPassword && !passwordVerified) {
                    val verifyHeader = firstEncryptedHeader
                    if (verifyHeader != null) {
                        rar.getInputStream(verifyHeader).use { input ->
                            val probe = ByteArray(4096)
                            var totalRead = 0
                            while (totalRead < probe.size) {
                                if (isCancelled()) throw CancellationException("用户取消分析")
                                val n = input.read(probe, 0, probe.size - totalRead)
                                if (n <= 0) break
                                totalRead += n
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArchiveReadException) {
            throw e
        } catch (e: Exception) {
            throw classifySevenZOrRarError(e, archiveFile, preflight, "RAR", hasPassword, anyEncrypted, "读取压缩包目录(RAR)")
        }

        val rpaEntries = rpaByLeaf.values.toList()
        val noteText = notesBuilder.toString().trim()
        val guessedName = guessNameFromFiles(apkEntry?.safeFileName, archiveFile.nameWithoutExtension)
        val guessedPath = detectTargetRelativePath(
            noteText = noteText,
            hintFileName = apkEntry?.entryName ?: archiveFile.name,
            fallbackGameName = guessedName
        )

        return ZipInspectionResult(
            zipFile = archiveFile,
            apkEntry = apkEntry,
            rpaEntries = rpaEntries,
            noteText = noteText,
            suggestedGameName = guessedName,
            suggestedRelativePath = guessedPath,
            totalExtractBytes = totalBytes,
            isEncrypted = anyEncrypted,
            charsetName = null,
            engine = ZipEngine.RAR,
            compressionSummary = "RAR"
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
            val segments = raw.replace('\\', '/').split('/').filter { it.isNotEmpty() }
            if (segments.none { it == ".." || it == "." }) {
                return raw.replaceFirst(Regex("(?i)^documents/"), "Documents/")
            }
        }

        val lower = "$hintFileName $fallbackGameName $noteText".lowercase(Locale.ROOT)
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

    fun loadGameIcon(
        context: Context,
        packageName: String,
        cachedApkPath: String
    ): Drawable? {
        val pm = context.packageManager
        if (packageName.isNotBlank()) {
            try {
                return pm.getApplicationIcon(packageName)
            } catch (_: Exception) {
            }
        }
        if (cachedApkPath.isNotBlank()) {
            val apkFile = File(cachedApkPath)
            if (apkFile.exists() && apkFile.isFile) {
                try {
                    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageArchiveInfo(
                            apkFile.absolutePath,
                            PackageManager.PackageInfoFlags.of(0)
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
                    }
                    val appInfo = info?.applicationInfo
                    if (appInfo != null) {
                        appInfo.sourceDir = apkFile.absolutePath
                        appInfo.publicSourceDir = apkFile.absolutePath
                        return appInfo.loadIcon(pm)
                    }
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    fun extractFromZip(
        inspection: ZipInspectionResult,
        targetDataDir: File,
        apkCacheDir: File,
        password: String? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (percent: Int, statusText: String) -> Unit
    ): File? {
        val preflight = preflightCheck(inspection.zipFile)

        if (inspection.isEncrypted && password.isNullOrEmpty()) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.PASSWORD_REQUIRED,
                userMessage = "该压缩包已加密，请输入解压密码后再试。",
                technicalDetail = buildDiag(inspection.zipFile, preflight, "encrypted=true, password=empty")
            )
        }

        apkCacheDir.mkdirs()
        if (inspection.rpaEntries.isNotEmpty()) {
            targetDataDir.mkdirs()
        }

        val rpaBytes = inspection.rpaEntries.fold(0L) { acc, item ->
            safeAddBytes(acc, item.uncompressedSize.coerceAtLeast(0L))
        }
        val apkBytes = inspection.apkEntry?.uncompressedSize?.coerceAtLeast(0L) ?: 0L
        val combinedBytes = safeAddBytes(rpaBytes, apkBytes)

        if (combinedBytes > 0L) {
            val availApk = FileUtils.getAvailableBytes(apkCacheDir)
            val availData = if (inspection.rpaEntries.isNotEmpty()) {
                FileUtils.getAvailableBytes(targetDataDir)
            } else {
                availApk
            }
            val effectiveAvail = when {
                availData >= 0L && availApk >= 0L -> minOf(availData, availApk)
                availData >= 0L -> availData
                else -> availApk
            }
            val requiredWithMargin = safeAddBytes(combinedBytes, SPACE_SAFETY_MARGIN_BYTES)
            if (effectiveAvail in 0L until requiredWithMargin) {
                throw ArchiveReadException(
                    errorType = ArchiveErrorType.INSUFFICIENT_SPACE,
                    userMessage = "手机存储空间不足：本次解压需要约 ${FileUtils.formatSize(combinedBytes)}，当前剩余 ${FileUtils.formatSize(effectiveAvail)}，请清理空间后再试。",
                    technicalDetail = buildDiag(
                        inspection.zipFile,
                        preflight,
                        "requiredTotal=$combinedBytes, availData=$availData, availApk=$availApk"
                    )
                )
            }
        }

        var extractedApk: File? = null
        val declaredTotalBytes = inspection.totalExtractBytes
        var processedBytes = 0L
        val buffer = ByteArray(256 * 1024)
        val stagedEntries = mutableListOf<Pair<File, File>>() // partFile -> destFile
        val committedBackups = mutableListOf<Pair<File, File?>>() // destFile -> backupFile?

        try {
            val targets = mutableListOf<Pair<ZipEntryRef, File>>()

            inspection.apkEntry?.let { apkRef ->
                val outApk = resolveSafeChildFile(apkCacheDir, apkRef.safeFileName)
                targets.add(apkRef to outApk)
                extractedApk = outApk
            }

            inspection.rpaEntries.forEach { rpaRef ->
                val outRpa = resolveSafeChildFile(targetDataDir, rpaRef.safeFileName)
                targets.add(rpaRef to outRpa)
            }

            val runToken = System.nanoTime()

            when (inspection.engine) {
                ZipEngine.ZIP4J -> {
                    openZip4j(inspection.zipFile, inspection.charsetName, password).use { zip ->
                        val headers = zip.fileHeaders ?: emptyList()

                        for ((idx, pair) in targets.withIndex()) {
                            val (ref, destFile) = pair
                            if (isCancelled()) throw CancellationException("用户取消解压")

                            val header = resolveHeader(headers, ref)
                                ?: throw ArchiveReadException(
                                    errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                                    userMessage = "无法在压缩包内定位文件：${ref.safeFileName}，压缩包可能已被修改或损坏。",
                                    technicalDetail = buildDiag(inspection.zipFile, preflight, "missingHeader=${ref.entryName}")
                                )

                            val parentDir = destFile.parentFile
                                ?: throw IOException("无效的目标目录：${destFile.absolutePath}")
                            parentDir.mkdirs()
                            val partFile = resolveSafeChildFile(parentDir, "${destFile.name}.$runToken.$idx.part")
                            if (partFile.exists()) partFile.delete()
                            stagedEntries.add(partFile to destFile)

                            zip.getInputStream(header).use { input ->
                                FileOutputStream(partFile).use { output ->
                                    var lastReportTime = 0L
                                    while (true) {
                                        if (isCancelled()) throw CancellationException("用户取消解压")
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        output.write(buffer, 0, read)
                                        processedBytes += read
                                        val now = System.currentTimeMillis()
                                        if (now - lastReportTime >= 150L) {
                                            lastReportTime = now
                                            if (declaredTotalBytes > 0L) {
                                                val pct = ((processedBytes * 100L) / declaredTotalBytes)
                                                    .toInt()
                                                    .coerceIn(0, 99)
                                                onProgress(
                                                    pct,
                                                    "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)} / ${FileUtils.formatSize(declaredTotalBytes)})"
                                                )
                                            } else {
                                                onProgress(
                                                    -1,
                                                    "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)})"
                                                )
                                            }
                                        }
                                    }
                                    output.flush()
                                }
                            }
                        }
                    }
                }
                ZipEngine.COMMONS_COMPRESS -> {
                    ApacheZipFile.builder()
                        .setFile(inspection.zipFile)
                        .setCharset(Charsets.UTF_8)
                        .get()
                        .use { apacheZip ->
                            val allEntries = mutableListOf<ApacheZipEntry>()
                            val entriesEnum = apacheZip.entries
                            while (entriesEnum.hasMoreElements()) {
                                allEntries.add(entriesEnum.nextElement())
                            }

                            for ((idx, pair) in targets.withIndex()) {
                                val (ref, destFile) = pair
                                if (isCancelled()) throw CancellationException("用户取消解压")

                                val entry = resolveApacheEntry(allEntries, ref)
                                    ?: throw ArchiveReadException(
                                        errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                                        userMessage = "无法在压缩包内定位文件：${ref.safeFileName}，压缩包可能已被修改或损坏。",
                                        technicalDetail = buildDiag(
                                            inspection.zipFile,
                                            preflight,
                                            "engine=commons-compress, missingEntry=${ref.entryName}"
                                        )
                                    )

                                val parentDir = destFile.parentFile
                                    ?: throw IOException("无效的目标目录：${destFile.absolutePath}")
                                parentDir.mkdirs()
                                val partFile = resolveSafeChildFile(parentDir, "${destFile.name}.$runToken.$idx.part")
                                if (partFile.exists()) partFile.delete()
                                stagedEntries.add(partFile to destFile)

                                val crc32 = CRC32()
                                apacheZip.getInputStream(entry).use { input ->
                                    FileOutputStream(partFile).use { output ->
                                        var lastReportTime = 0L
                                        while (true) {
                                            if (isCancelled()) throw CancellationException("用户取消解压")
                                            val read = input.read(buffer)
                                            if (read <= 0) break
                                            output.write(buffer, 0, read)
                                            crc32.update(buffer, 0, read)
                                            processedBytes += read
                                            val now = System.currentTimeMillis()
                                            if (now - lastReportTime >= 150L) {
                                                lastReportTime = now
                                                if (declaredTotalBytes > 0L) {
                                                    val pct = ((processedBytes * 100L) / declaredTotalBytes)
                                                        .toInt()
                                                        .coerceIn(0, 99)
                                                    onProgress(
                                                        pct,
                                                        "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)} / ${FileUtils.formatSize(declaredTotalBytes)})"
                                                    )
                                                } else {
                                                    onProgress(
                                                        -1,
                                                        "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)})"
                                                    )
                                                }
                                            }
                                        }
                                        output.flush()
                                    }
                                }

                                if (ref.crc >= 0L && entry.crc >= 0L && crc32.value != ref.crc) {
                                    throw ArchiveReadException(
                                        errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                                        userMessage = "文件「${ref.safeFileName}」解压校验失败（CRC 不匹配），压缩包可能已损坏。",
                                        technicalDetail = buildDiag(
                                            inspection.zipFile,
                                            preflight,
                                            "engine=commons-compress, entry=${ref.safeFileName}, expectedCrc=${ref.crc}, actualCrc=${crc32.value}"
                                        )
                                    )
                                }
                            }
                        }
                }
                ZipEngine.SEVEN_Z -> {
                    val orderedTargets = targets.sortedBy { it.first.headerIndex }
                    val targetByIndex = LinkedHashMap<Int, Pair<ZipEntryRef, File>>()
                    orderedTargets.forEach { pair -> targetByIndex[pair.first.headerIndex] = pair }
                    val extractedIndices = HashSet<Int>()

                    openSevenZ(inspection.zipFile, password).use { sevenZ ->
                        var index = 0
                        for (entry in sevenZ.entries) {
                            if (isCancelled()) throw CancellationException("用户取消解压")
                            val currentIndex = index++
                            val pair = targetByIndex[currentIndex] ?: continue
                            val (ref, destFile) = pair

                            if (entry.isDirectory ||
                                entry.name.orEmpty() != ref.rawHeaderName ||
                                entry.size.coerceAtLeast(0L) != ref.uncompressedSize
                            ) {
                                throw ArchiveReadException(
                                    errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                                    userMessage = "无法在 7z 压缩包内准确匹配文件：${ref.safeFileName}，文件可能已被修改。",
                                    technicalDetail = buildDiag(
                                        inspection.zipFile,
                                        preflight,
                                        "engine=7z, mismatchIndex=$currentIndex, expected=${ref.rawHeaderName}, actual=${entry.name}"
                                    )
                                )
                            }

                            val parentDir = destFile.parentFile
                                ?: throw IOException("无效的目标目录：${destFile.absolutePath}")
                            parentDir.mkdirs()
                            val partFile = resolveSafeChildFile(parentDir, "${destFile.name}.$runToken.$currentIndex.part")
                            if (partFile.exists()) partFile.delete()
                            stagedEntries.add(partFile to destFile)

                            sevenZ.getInputStream(entry).use { input ->
                                FileOutputStream(partFile).use { output ->
                                    var lastReportTime = 0L
                                    while (true) {
                                        if (isCancelled()) throw CancellationException("用户取消解压")
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        output.write(buffer, 0, read)
                                        processedBytes += read
                                        val now = System.currentTimeMillis()
                                        if (now - lastReportTime >= 150L) {
                                            lastReportTime = now
                                            if (declaredTotalBytes > 0L) {
                                                val pct = ((processedBytes * 100L) / declaredTotalBytes)
                                                    .toInt()
                                                    .coerceIn(0, 99)
                                                onProgress(
                                                    pct,
                                                    "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)} / ${FileUtils.formatSize(declaredTotalBytes)})"
                                                )
                                            } else {
                                                onProgress(
                                                    -1,
                                                    "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)})"
                                                )
                                            }
                                        }
                                    }
                                    output.flush()
                                }
                            }
                            extractedIndices.add(currentIndex)
                        }
                    }

                    if (extractedIndices.size != targetByIndex.size) {
                        val missingRef = targetByIndex.entries.firstOrNull { it.key !in extractedIndices }?.value?.first
                        throw ArchiveReadException(
                            errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                            userMessage = "7z 压缩包内缺少文件：${missingRef?.safeFileName ?: "未知文件"}，压缩包可能已损坏。",
                            technicalDetail = buildDiag(
                                inspection.zipFile,
                                preflight,
                                "engine=7z, extracted=${extractedIndices.size}, expected=${targetByIndex.size}"
                            )
                        )
                    }
                }
                ZipEngine.RAR -> {
                    openRar(inspection.zipFile, password).use { rar ->
                        val headers = rar.fileHeaders ?: emptyList()

                        for ((idx, pair) in targets.withIndex()) {
                            val (ref, destFile) = pair
                            if (isCancelled()) throw CancellationException("用户取消解压")

                            val header = resolveRarHeader(headers, ref)
                                ?: throw ArchiveReadException(
                                    errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                                    userMessage = "无法在 RAR 压缩包内定位文件：${ref.safeFileName}，压缩包可能已被修改或损坏。",
                                    technicalDetail = buildDiag(
                                        inspection.zipFile,
                                        preflight,
                                        "engine=rar, missingHeader=${ref.entryName}"
                                    )
                                )

                            val parentDir = destFile.parentFile
                                ?: throw IOException("无效的目标目录：${destFile.absolutePath}")
                            parentDir.mkdirs()
                            val partFile = resolveSafeChildFile(parentDir, "${destFile.name}.$runToken.$idx.part")
                            if (partFile.exists()) partFile.delete()
                            stagedEntries.add(partFile to destFile)

                            FileOutputStream(partFile).use { fos ->
                                val progressOut = object : FilterOutputStream(fos) {
                                    private var lastReportTime = 0L

                                    override fun write(b: Int) {
                                        if (isCancelled()) throw CancellationException("用户取消解压")
                                        out.write(b)
                                        processedBytes++
                                        reportIfNeeded()
                                    }

                                    override fun write(b: ByteArray, off: Int, len: Int) {
                                        if (isCancelled()) throw CancellationException("用户取消解压")
                                        out.write(b, off, len)
                                        processedBytes += len
                                        reportIfNeeded()
                                    }

                                    private fun reportIfNeeded() {
                                        val now = System.currentTimeMillis()
                                        if (now - lastReportTime >= 150L) {
                                            lastReportTime = now
                                            if (declaredTotalBytes > 0L) {
                                                val pct = ((processedBytes * 100L) / declaredTotalBytes)
                                                    .toInt()
                                                    .coerceIn(0, 99)
                                                onProgress(
                                                    pct,
                                                    "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)} / ${FileUtils.formatSize(declaredTotalBytes)})"
                                                )
                                            } else {
                                                onProgress(
                                                    -1,
                                                    "正在释放 ${ref.safeFileName} (${FileUtils.formatSize(processedBytes)})"
                                                )
                                            }
                                        }
                                    }
                                }
                                rar.extractFile(header, progressOut)
                                progressOut.flush()
                            }
                        }
                    }
                }
            }

            if (isCancelled()) throw CancellationException("用户取消解压")

            for ((idx, stagePair) in stagedEntries.withIndex()) {
                if (isCancelled()) throw CancellationException("用户取消解压")
                val (partFile, destFile) = stagePair
                var backupFile: File? = null
                if (destFile.exists()) {
                    val bak = resolveSafeChildFile(destFile.parentFile!!, "${destFile.name}.$runToken.$idx.bak")
                    if (!destFile.renameTo(bak)) {
                        throw IOException("无法备份已有目标文件：${destFile.absolutePath}")
                    }
                    backupFile = bak
                }
                if (!partFile.renameTo(destFile)) {
                    backupFile?.renameTo(destFile)
                    throw IOException("无法写入目标文件：${destFile.absolutePath}")
                }
                committedBackups.add(destFile to backupFile)
            }

            committedBackups.forEach { (_, bak) -> bak?.delete() }
        } catch (e: CancellationException) {
            rollbackExtraction(stagedEntries, committedBackups)
            throw e
        } catch (e: ArchiveReadException) {
            rollbackExtraction(stagedEntries, committedBackups)
            throw e
        } catch (e: Exception) {
            rollbackExtraction(stagedEntries, committedBackups)
            throw classifyZipError(
                e = e,
                zipFile = inspection.zipFile,
                preflight = preflight,
                stage = "解压文件",
                isEncryptedFlow = inspection.isEncrypted
            )
        }

        onProgress(100, "解压完成")
        return extractedApk
    }

    private fun preflightCheck(zipFile: File): PreflightInfo {
        if (!zipFile.exists()) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.FILE_NOT_FOUND,
                userMessage = "压缩包文件不存在或已被移动/删除，请重新扫描后再试。",
                technicalDetail = "path=${zipFile.absolutePath}, exists=false"
            )
        }
        if (!zipFile.isFile) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                userMessage = "所选目标不是有效文件。",
                technicalDetail = "path=${zipFile.absolutePath}, isFile=false"
            )
        }
        if (!zipFile.canRead()) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.PERMISSION_DENIED,
                userMessage = "没有权限读取该压缩包。\n\n请确认已授予「所有文件访问权限」，且该文件不在受系统隔离的应用私有目录中。",
                technicalDetail = "path=${zipFile.absolutePath}, canRead=false, sdk=${Build.VERSION.SDK_INT}"
            )
        }

        val length = zipFile.length()
        if (length <= 0L) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.EMPTY_FILE,
                userMessage = "该压缩包大小为 0 B，可能是尚未下载完成或下载失败的空文件。",
                technicalDetail = "path=${zipFile.absolutePath}, size=$length"
            )
        }

        val headerBytes = ByteArray(16)
        val readLen = try {
            FileInputStream(zipFile).use { it.read(headerBytes) }.coerceAtLeast(0)
        } catch (e: SecurityException) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.PERMISSION_DENIED,
                userMessage = "系统拒绝读取该文件，请确认已开启「所有文件访问权限」。",
                technicalDetail = "path=${zipFile.absolutePath}, err=${e.javaClass.simpleName}: ${e.message}",
                cause = e
            )
        } catch (e: IOException) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.PERMISSION_DENIED,
                userMessage = "读取文件头失败：${e.message ?: "I/O 错误"}",
                technicalDetail = "path=${zipFile.absolutePath}, err=${e.javaClass.simpleName}: ${e.message}",
                cause = e
            )
        }

        val magicHex = (0 until readLen).joinToString(" ") { idx ->
            String.format(Locale.US, "%02X", headerBytes[idx].toInt() and 0xFF)
        }

        val hasZipMagic = readLen >= 4 &&
            headerBytes[0] == 0x50.toByte() &&
            headerBytes[1] == 0x4B.toByte() &&
            (
                (headerBytes[2] == 0x03.toByte() && headerBytes[3] == 0x04.toByte()) ||
                    (headerBytes[2] == 0x05.toByte() && headerBytes[3] == 0x06.toByte()) ||
                    (headerBytes[2] == 0x07.toByte() && headerBytes[3] == 0x08.toByte()) ||
                    (headerBytes[2] == 0x30.toByte() && headerBytes[3] == 0x30.toByte())
                )

        val hasSevenZMagic = readLen >= 6 &&
            headerBytes[0] == 0x37.toByte() &&
            headerBytes[1] == 0x7A.toByte() &&
            headerBytes[2] == 0xBC.toByte() &&
            headerBytes[3] == 0xAF.toByte() &&
            headerBytes[4] == 0x27.toByte() &&
            headerBytes[5] == 0x1C.toByte()

        val hasRarMagic = readLen >= 6 &&
            headerBytes[0] == 0x52.toByte() &&
            headerBytes[1] == 0x61.toByte() &&
            headerBytes[2] == 0x72.toByte() &&
            headerBytes[3] == 0x21.toByte() &&
            headerBytes[4] == 0x1A.toByte() &&
            headerBytes[5] == 0x07.toByte()

        val extLower = zipFile.extension.lowercase(Locale.ROOT)
        val detectedFormat = when {
            hasSevenZMagic -> DetectedFormat.SEVEN_Z
            hasRarMagic -> DetectedFormat.RAR
            hasZipMagic -> DetectedFormat.ZIP
            extLower == "7z" -> DetectedFormat.SEVEN_Z
            extLower == "rar" -> DetectedFormat.RAR
            else -> DetectedFormat.UNKNOWN
        }

        val info = PreflightInfo(
            fileSize = length,
            magicHex = magicHex,
            hasZipMagic = hasZipMagic,
            detectedFormat = detectedFormat
        )

        val asciiPrefix = String(headerBytes, 0, readLen, Charsets.ISO_8859_1)
            .trimStart()
            .lowercase(Locale.ROOT)
        if (!hasZipMagic && !hasSevenZMagic && !hasRarMagic &&
            (
                asciiPrefix.startsWith("<!doc") ||
                    asciiPrefix.startsWith("<html") ||
                    asciiPrefix.startsWith("<?xml") ||
                    asciiPrefix.startsWith("{\"")
                )
        ) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.NOT_A_ZIP_HTML,
                userMessage = "该文件内容实际是网页或文本（常见于下载链接失效或网盘跳转页），并非真正的压缩包，请重新下载。",
                technicalDetail = buildDiag(zipFile, info, "detectedFormat=HTML/Text")
            )
        }

        return info
    }

    private fun loadZipHeaders(
        zipFile: File,
        preflight: PreflightInfo,
        isCancelled: () -> Boolean
    ): LoadedHeaders {
        return try {
            if (isCancelled()) throw CancellationException("用户取消分析")
            val defaultLoaded = openZip4j(zipFile, null, null).use { zf ->
                val headers = zf.fileHeaders ?: emptyList()
                val split = zf.isSplitArchive
                val parts = if (split) (zf.splitZipFiles ?: emptyList()) else emptyList()
                LoadedHeaders(headers, headers.map { it.fileName.orEmpty() }, null, split, parts)
            }

            val hasUnflaggedNonAscii = defaultLoaded.headers.any { header ->
                !header.isFileNameUTF8Encoded && containsNonAscii(header.fileName.orEmpty())
            }
            if (!hasUnflaggedNonAscii) {
                return defaultLoaded
            }

            if (isCancelled()) throw CancellationException("用户取消分析")
            val utf8Loaded = openZip4j(zipFile, Charsets.UTF_8.name(), null).use { zf ->
                val headers = zf.fileHeaders ?: emptyList()
                val split = zf.isSplitArchive
                val parts = if (split) (zf.splitZipFiles ?: emptyList()) else emptyList()
                LoadedHeaders(headers, headers.map { it.fileName.orEmpty() }, Charsets.UTF_8.name(), split, parts)
            }

            val utf8Names = utf8Loaded.displayNames
            val hasReplacementChar = utf8Names.any { it.indexOf('\uFFFD') >= 0 }
            if (!hasReplacementChar) {
                return utf8Loaded
            }

            if (isCancelled()) throw CancellationException("用户取消分析")
            val chineseCharset = resolveChineseCharset()
            openZip4j(zipFile, chineseCharset.name(), null).use { zf ->
                val gbkHeaders = zf.fileHeaders ?: emptyList()
                val mergedNames = gbkHeaders.mapIndexed { idx, header ->
                    val utf8Name = utf8Names.getOrNull(idx)
                    if (utf8Name != null && utf8Name.indexOf('\uFFFD') < 0) {
                        utf8Name
                    } else {
                        header.fileName.orEmpty()
                    }
                }
                val split = zf.isSplitArchive
                val parts = if (split) (zf.splitZipFiles ?: emptyList()) else emptyList()
                LoadedHeaders(
                    headers = gbkHeaders,
                    displayNames = mergedNames,
                    charsetName = chineseCharset.name(),
                    isSplitArchive = split,
                    splitFiles = parts
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArchiveReadException) {
            throw e
        } catch (e: Exception) {
            throw classifyZipError(e, zipFile, preflight, stage = "读取压缩包目录")
        }
    }

    private fun readNotesAndVerifyPassword(
        zipFile: File,
        preflight: PreflightInfo,
        headers: List<FileHeader>,
        charsetName: String?,
        password: String?,
        apkEntry: ZipEntryRef?,
        rpaEntries: List<ZipEntryRef>,
        txtIndices: List<Int>,
        isEncrypted: Boolean,
        isCancelled: () -> Boolean
    ): String {
        val hasPassword = !password.isNullOrEmpty()
        val hasReadableTxt = txtIndices.any { idx ->
            val header = headers.getOrNull(idx)
            header != null && (!header.isEncrypted || hasPassword)
        }
        val needOpenStream = hasReadableTxt || (isEncrypted && hasPassword)
        if (!needOpenStream) return ""

        val notesBuilder = StringBuilder()
        var totalNoteBytes = 0
        var attemptedTxtCount = 0
        var passwordVerified = false

        try {
            openZip4j(zipFile, charsetName, password).use { zip ->
                val freshHeaders = zip.fileHeaders ?: emptyList()

                for (txtIndex in txtIndices) {
                    if (isCancelled()) throw CancellationException("用户取消分析")
                    if (totalNoteBytes >= MAX_TOTAL_NOTE_BYTES || attemptedTxtCount >= MAX_TXT_ENTRIES) break
                    val header = freshHeaders.getOrNull(txtIndex) ?: continue
                    if (header.isEncrypted && !hasPassword) continue

                    attemptedTxtCount++
                    try {
                        val remaining = (MAX_TOTAL_NOTE_BYTES - totalNoteBytes).coerceAtMost(MAX_SINGLE_NOTE_BYTES)
                        val bytes = zip.getInputStream(header).use { readBoundedBytes(it, remaining, isCancelled) }
                        if (header.isEncrypted) {
                            passwordVerified = true
                        }
                        if (bytes.isNotEmpty()) {
                            totalNoteBytes += bytes.size
                            notesBuilder.append(decodeTextBytesSmart(bytes)).append("\n")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ZipException) {
                        if (e.type == ZipException.Type.WRONG_PASSWORD) {
                            throw e
                        }
                        Log.w(TAG, "Skip unreadable txt entry ${header.fileName}: ${e.message}")
                    } catch (e: Exception) {
                        if (isEncrypted && hasPassword && !passwordVerified && looksLikeWrongPassword(e)) {
                            throw e
                        }
                        Log.w(TAG, "Skip unreadable txt entry ${header.fileName}: ${e.message}")
                    }
                }

                if (isEncrypted && hasPassword && !passwordVerified) {
                    if (isCancelled()) throw CancellationException("用户取消分析")
                    val verifyRef = listOfNotNull(apkEntry).firstOrNull { it.isEncrypted }
                        ?: rpaEntries.firstOrNull { it.isEncrypted }
                    val verifyHeader = if (verifyRef != null) {
                        resolveHeader(freshHeaders, verifyRef)
                    } else {
                        txtIndices.mapNotNull { freshHeaders.getOrNull(it) }.firstOrNull { it.isEncrypted }
                    }
                    if (verifyHeader != null) {
                        zip.getInputStream(verifyHeader).use { input ->
                            val probe = ByteArray(4096)
                            var totalRead = 0
                            while (totalRead < probe.size) {
                                if (isCancelled()) throw CancellationException("用户取消分析")
                                val n = input.read(probe, 0, probe.size - totalRead)
                                if (n <= 0) break
                                totalRead += n
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArchiveReadException) {
            throw e
        } catch (e: Exception) {
            throw classifyZipError(
                e = e,
                zipFile = zipFile,
                preflight = preflight,
                stage = "校验密码或读取说明文档",
                isEncryptedFlow = isEncrypted && hasPassword
            )
        }

        return notesBuilder.toString().trim()
    }

    private fun openSevenZ(file: File, password: String?): SevenZFile {
        val builder = SevenZFile.builder()
            .setFile(file)
            .setMaxMemoryLimitKb(256 * 1024)
        if (!password.isNullOrEmpty()) {
            builder.setPassword(password.toCharArray())
        }
        return builder.get()
    }

    private fun openRar(file: File, password: String?): RarArchive {
        return RarArchive(FileVolumeManager(file), null, password)
    }

    private fun resolveRarHeader(headers: List<RarFileHeader>, ref: ZipEntryRef): RarFileHeader? {
        fun matches(header: RarFileHeader): Boolean {
            return !header.isDirectory &&
                header.fileName.orEmpty() == ref.rawHeaderName &&
                header.fullUnpackSize.coerceAtLeast(0L) == ref.uncompressedSize &&
                header.isEncrypted == ref.isEncrypted
        }

        val byIndex = headers.getOrNull(ref.headerIndex)
        if (byIndex != null && matches(byIndex)) {
            return byIndex
        }
        val candidates = headers.filter { matches(it) }
        return if (candidates.size == 1) candidates.first() else null
    }

    private fun classifySevenZOrRarError(
        e: Exception,
        archiveFile: File,
        preflight: PreflightInfo,
        formatLabel: String,
        hasPassword: Boolean,
        isEncryptedFlow: Boolean,
        stage: String
    ): ArchiveReadException {
        Log.e(TAG, "$formatLabel error at stage=$stage, file=${archiveFile.name}", e)
        val rawMsg = e.message.orEmpty()
        val lower = rawMsg.lowercase(Locale.ROOT)
        val detail = buildDiag(
            archiveFile,
            preflight,
            "engine=${formatLabel.lowercase(Locale.ROOT)}, stage=$stage, ex=${e.javaClass.simpleName}, msg=$rawMsg"
        )

        if (e is PasswordRequiredException ||
            (!hasPassword && (lower.contains("password") || lower.contains("encrypted")))
        ) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.PASSWORD_REQUIRED,
                userMessage = "该 $formatLabel 压缩包已加密，请输入解压密码以继续。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (hasPassword && (
                isEncryptedFlow ||
                    looksLikeWrongPassword(e) ||
                    lower.contains("corrupt") ||
                    lower.contains("password") ||
                    lower.contains("padding") ||
                    lower.contains("decrypt") ||
                    lower.contains("bad")
                )
        ) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.WRONG_PASSWORD,
                userMessage = "解压密码错误（或加密校验失败），请核对后重新输入。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (lower.contains("volume") || lower.contains("part") || lower.contains("split")) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.SPLIT_ARCHIVE_INCOMPLETE,
                userMessage = "该 $formatLabel 文件属于分卷压缩包，但缺少其他分卷文件，请将全部分卷下载到同一目录后再导入。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (e is SecurityException || lower.contains("eacces") || lower.contains("permission denied")) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.PERMISSION_DENIED,
                userMessage = "系统拒绝访问该文件，请确认已开启「所有文件访问权限」。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (lower.contains("enospc") || lower.contains("no space left")) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.INSUFFICIENT_SPACE,
                userMessage = "手机存储空间不足，无法继续解压，请清理空间后重试。",
                technicalDetail = detail,
                cause = e
            )
        }

        return ArchiveReadException(
            errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
            userMessage = "$formatLabel 压缩包读取失败（$stage）：${rawMsg.ifBlank { e.javaClass.simpleName }}\n\n可能文件未下载完整、已损坏，或使用了暂不支持的特殊参数。",
            technicalDetail = detail,
            cause = e
        )
    }

    private fun openZip4j(zipFile: File, charsetName: String?, password: String?): ZipFile {
        val zf = ZipFile(zipFile)
        if (!charsetName.isNullOrBlank()) {
            zf.setCharset(Charset.forName(charsetName))
        }
        if (!password.isNullOrEmpty()) {
            zf.setPassword(password.toCharArray())
        }
        return zf
    }

    private fun resolveHeader(headers: List<FileHeader>, ref: ZipEntryRef): FileHeader? {
        fun matches(header: FileHeader): Boolean {
            return !header.isDirectory &&
                header.fileName.orEmpty() == ref.rawHeaderName &&
                header.uncompressedSize.coerceAtLeast(0L) == ref.uncompressedSize &&
                header.crc == ref.crc &&
                header.isEncrypted == ref.isEncrypted
        }

        val byIndex = headers.getOrNull(ref.headerIndex)
        if (byIndex != null && matches(byIndex)) {
            return byIndex
        }
        val candidates = headers.filter { matches(it) }
        return if (candidates.size == 1) candidates.first() else null
    }

    private fun resolveApacheEntry(entries: List<ApacheZipEntry>, ref: ZipEntryRef): ApacheZipEntry? {
        fun matches(entry: ApacheZipEntry): Boolean {
            return !entry.isDirectory &&
                entry.name.orEmpty() == ref.rawHeaderName &&
                entry.crc == ref.crc &&
                entry.method == ref.compressionMethod &&
                (entry.size < 0L || entry.size == ref.uncompressedSize)
        }

        val byIndex = entries.getOrNull(ref.headerIndex)
        if (byIndex != null && matches(byIndex)) {
            return byIndex
        }
        val candidates = entries.filter { matches(it) }
        return if (candidates.size == 1) candidates.first() else null
    }

    private fun decodeApacheEntryName(entry: ApacheZipEntry): String {
        if (entry.generalPurposeBit?.usesUTF8ForNames() == true) {
            return entry.name.orEmpty()
        }
        val raw = entry.rawName ?: return entry.name.orEmpty()
        return decodeTextBytesSmart(raw)
    }

    private fun verifyApacheEntryReadable(
        apacheZip: ApacheZipFile,
        entry: ApacheZipEntry,
        safeLeaf: String,
        zipFile: File,
        preflight: PreflightInfo
    ) {
        val encrypted = entry.generalPurposeBit?.usesEncryption() == true
        if (!apacheZip.canReadEntryData(entry)) {
            val methodLabel = formatZipMethod(entry.method)
            if (encrypted) {
                throw ArchiveReadException(
                    errorType = ArchiveErrorType.UNSUPPORTED_COMPRESSION,
                    userMessage = "该压缩包同时使用了加密和扩展压缩算法（$methodLabel），暂不支持直接解密解压。\n\n请尝试重新下载标准压缩包，或导出零散 APK/RPA 后导入。",
                    technicalDetail = buildDiag(
                        zipFile,
                        preflight,
                        "engine=commons-compress, entry=$safeLeaf, method=${entry.method}($methodLabel), encrypted=true"
                    )
                )
            } else {
                throw ArchiveReadException(
                    errorType = ArchiveErrorType.UNSUPPORTED_COMPRESSION,
                    userMessage = "该 ZIP 内的文件「$safeLeaf」使用了暂不支持的压缩算法（$methodLabel，method=${entry.method}）。\n\n请尝试重新下载标准压缩包，或导出零散 APK/RPA 后导入。",
                    technicalDetail = buildDiag(
                        zipFile,
                        preflight,
                        "engine=commons-compress, entry=$safeLeaf, method=${entry.method}($methodLabel), encrypted=false"
                    )
                )
            }
        }
    }

    private fun formatZipMethod(code: Int): String {
        return when (code) {
            0 -> "STORE"
            1 -> "Shrink"
            6 -> "Implode"
            8 -> "DEFLATE"
            9 -> "Deflate64"
            12 -> "BZIP2"
            14 -> "LZMA"
            20 -> "Zstd"
            93 -> "Zstd"
            95 -> "XZ"
            98 -> "PPMd"
            99 -> "AES"
            else -> ApacheZipMethod.getMethodByCode(code)?.name ?: "Unknown($code)"
        }
    }

    private fun rollbackExtraction(
        stagedEntries: List<Pair<File, File>>,
        committedBackups: List<Pair<File, File?>>
    ) {
        for ((destFile, backupFile) in committedBackups.asReversed()) {
            try {
                if (destFile.exists()) destFile.delete()
                if (backupFile != null && backupFile.exists()) {
                    backupFile.renameTo(destFile)
                }
            } catch (_: Exception) {
            }
        }
        for ((partFile, _) in stagedEntries) {
            try {
                if (partFile.exists()) partFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun safeAddBytes(a: Long, b: Long): Long {
        if (a <= 0L) return b.coerceAtLeast(0L)
        if (b <= 0L) return a
        return if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b
    }

    private fun verifySupportedCompression(
        header: FileHeader,
        safeLeaf: String,
        zipFile: File,
        preflight: PreflightInfo
    ) {
        val methodName = header.compressionMethod?.name ?: return
        val supported = methodName == "STORE" || methodName == "DEFLATE" || methodName == "AES_INTERNAL_ONLY"
        if (!supported) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.UNSUPPORTED_COMPRESSION,
                userMessage = "该 ZIP 内的文件「$safeLeaf」使用了不受支持的压缩算法（$methodName，常见于 Deflate64 / LZMA）。\n\n请尝试重新下载标准压缩包，或导出零散 APK/RPA 后导入。",
                technicalDetail = buildDiag(zipFile, preflight, "entry=$safeLeaf, method=$methodName")
            )
        }
    }

    private fun classifyZipError(
        e: Exception,
        zipFile: File,
        preflight: PreflightInfo,
        stage: String,
        isEncryptedFlow: Boolean = false
    ): ArchiveReadException {
        Log.e(TAG, "Zip error at stage=$stage, file=${zipFile.name}, size=${preflight.fileSize}", e)
        val rawMsg = e.message.orEmpty()
        val lower = rawMsg.lowercase(Locale.ROOT)
        val detail = buildDiag(
            zipFile,
            preflight,
            "stage=$stage, ex=${e.javaClass.simpleName}, msg=$rawMsg"
        )

        if (e is ZipException && e.type == ZipException.Type.WRONG_PASSWORD) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.WRONG_PASSWORD,
                userMessage = "解压密码错误，请核对后重新输入。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (isEncryptedFlow && looksLikeWrongPassword(e)) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.WRONG_PASSWORD,
                userMessage = "解压密码错误（或加密校验失败），请核对后重新输入。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (e is SecurityException || lower.contains("eacces") || lower.contains("permission denied")) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.PERMISSION_DENIED,
                userMessage = "系统拒绝访问该文件，请确认已开启「所有文件访问权限」。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (lower.contains("enospc") || lower.contains("no space left")) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.INSUFFICIENT_SPACE,
                userMessage = "手机存储空间不足，无法继续解压，请清理空间后重试。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (lower.contains("split") || lower.contains(".z01")) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.SPLIT_ARCHIVE_INCOMPLETE,
                userMessage = "该文件属于分卷压缩包，但缺少其他分卷文件，请将全部分卷放在同一目录后重试。",
                technicalDetail = detail,
                cause = e
            )
        }

        val zipExceptionTypeName = (e as? ZipException)?.type?.name
        if (zipExceptionTypeName == "UNKNOWN_COMPRESSION_METHOD" ||
            zipExceptionTypeName == "UNSUPPORTED_ENCRYPTION" ||
            (lower.contains("unsupported") && (lower.contains("compression") || lower.contains("encryption")))
        ) {
            return ArchiveReadException(
                errorType = ArchiveErrorType.UNSUPPORTED_COMPRESSION,
                userMessage = "该压缩包使用了暂不支持的压缩或加密方式（例如 Deflate64 / LZMA / Zstd）。\n\n请尝试重新下载标准压缩包，或导出零散 APK/RPA 后导入。",
                technicalDetail = detail,
                cause = e
            )
        }

        if (lower.contains("zip headers not found") ||
            lower.contains("probably not a zip") ||
            lower.contains("end of central directory") ||
            lower.contains("minimum expected") ||
            lower.contains("corrupted")
        ) {
            val userMsg = if (preflight.hasZipMagic) {
                "压缩包不完整或已损坏（文件头是 ZIP，但缺少尾部目录索引，常见于浏览器/网盘未下载完整），请重新下载后再导入。"
            } else {
                "该文件不是标准的压缩包，或已损坏/未下载完整。\n\n请检查文件是否完整，或重新下载后重试。"
            }
            return ArchiveReadException(
                errorType = ArchiveErrorType.TRUNCATED_OR_CORRUPTED,
                userMessage = userMsg,
                technicalDetail = detail,
                cause = e
            )
        }

        return ArchiveReadException(
            errorType = ArchiveErrorType.UNKNOWN,
            userMessage = "压缩包处理失败（$stage）：${rawMsg.ifBlank { e.javaClass.simpleName }}",
            technicalDetail = detail,
            cause = e
        )
    }

    private fun looksLikeWrongPassword(e: Throwable): Boolean {
        var curr: Throwable? = e
        while (curr != null) {
            if (curr is ZipException && curr.type == ZipException.Type.WRONG_PASSWORD) {
                return true
            }
            val msg = curr.message.orEmpty().lowercase(Locale.ROOT)
            if (msg.contains("wrong password") ||
                msg.contains("invalid stored block") ||
                msg.contains("invalid block type") ||
                msg.contains("invalid distance") ||
                msg.contains("bad password") ||
                msg.contains("crc")
            ) {
                return true
            }
            curr = curr.cause
        }
        return false
    }

    private fun buildDiag(zipFile: File, preflight: PreflightInfo, extra: String): String {
        return "file=${zipFile.name}, size=${FileUtils.formatSize(preflight.fileSize)} (${preflight.fileSize}B), " +
            "magic=[${preflight.magicHex}], sdk=${Build.VERSION.SDK_INT}, $extra"
    }

    private fun readBoundedBytes(
        input: java.io.InputStream,
        maxBytes: Int,
        isCancelled: () -> Boolean = { false }
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            if (isCancelled()) throw CancellationException("用户取消分析")
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun decodeTextBytesSmart(bytes: ByteArray): String {
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, resolveChineseCharset())
        }
    }

    private fun resolveChineseCharset(): Charset {
        return when {
            Charset.isSupported("GB18030") -> Charset.forName("GB18030")
            Charset.isSupported("GBK") -> Charset.forName("GBK")
            else -> Charsets.ISO_8859_1
        }
    }

    private fun containsNonAscii(text: String): Boolean {
        for (ch in text) {
            if (ch.code > 127) return true
        }
        return false
    }

    private fun normalizeEntryPath(rawName: String): String {
        return rawName.replace('\\', '/')
    }

    private fun extractSafeLeafName(normalizedPath: String): String? {
        if (normalizedPath.indexOf('\u0000') >= 0) return null
        val leaf = normalizedPath.substringAfterLast('/').trim()
        if (leaf.isEmpty() || leaf == "." || leaf == "..") return null
        if (leaf.contains('/') || leaf.contains('\\')) return null
        return leaf
    }

    private fun isMacOsJunk(normalizedPath: String, leaf: String): Boolean {
        return normalizedPath.startsWith("__MACOSX/", ignoreCase = true) ||
            normalizedPath.contains("/__MACOSX/", ignoreCase = true) ||
            leaf.startsWith("._")
    }

    private fun resolveSafeChildFile(parentDir: File, fileName: String): File {
        val canonicalParent = parentDir.canonicalFile
        val candidate = File(canonicalParent, fileName).canonicalFile
        val parentPrefix = canonicalParent.path.trimEnd(File.separatorChar) + File.separatorChar
        if (!candidate.path.startsWith(parentPrefix)) {
            throw ArchiveReadException(
                errorType = ArchiveErrorType.UNSAFE_PATH,
                userMessage = "压缩包包含不安全的文件路径（$fileName），已拒绝提取。",
                technicalDetail = "unsafeTarget=${candidate.path}, parent=${canonicalParent.path}"
            )
        }
        return candidate
    }

    private fun guessNameFromFiles(apkFileName: String?, zipBaseName: String): String {
        val raw = (apkFileName?.substringBeforeLast('.') ?: zipBaseName)
        return raw
            .replace(Regex("(?i)-release.*$"), "")
            .replace(Regex("(?i)android"), "")
            .replace('_', ' ')
            .trim(' ', '-', '.')
            .ifBlank { zipBaseName }
    }
}
