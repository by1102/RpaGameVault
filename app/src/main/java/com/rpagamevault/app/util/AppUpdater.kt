package com.rpagamevault.app.util

import android.content.Context
import com.rpagamevault.app.BuildConfig
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale

data class UpdateReleaseInfo(
    val tagName: String,
    val versionName: String,
    val versionCode: Int,
    val releaseNotes: String,
    val apkName: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val expectedSha256: String?
)

data class UpdateCheckResult(
    val hasUpdate: Boolean,
    val release: UpdateReleaseInfo
)

object AppUpdater {

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 6

    private val versionCodeRegex = Regex("(?i)versionCode\\s*[:=]\\s*(\\d+)")
    private val sha256Regex = Regex("(?i)sha256\\s*[:=]\\s*([0-9a-f]{64})")
    private val htmlCommentRegex = Regex("<!--[\\s\\S]*?-->")

    fun checkLatestRelease(
        repo: String = BuildConfig.GITHUB_REPO,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentVersionName: String = BuildConfig.VERSION_NAME
    ): UpdateCheckResult {
        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        var conn: HttpURLConnection? = null
        val responseBody = try {
            conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "LuYou-Android/$currentVersionName")
            }

            val code = conn.responseCode
            when {
                code == HttpURLConnection.HTTP_OK -> {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                code == HttpURLConnection.HTTP_NOT_FOUND -> {
                    throw IOException("暂未检测到已发布的线上版本")
                }
                code == HttpURLConnection.HTTP_FORBIDDEN -> {
                    throw IOException("GitHub 接口请求过于频繁，请稍后再试")
                }
                else -> {
                    throw IOException("检查更新失败（HTTP $code）")
                }
            }
        } catch (e: UnknownHostException) {
            throw IOException("无法连接 GitHub，请检查网络或代理后重试", e)
        } catch (e: SocketTimeoutException) {
            throw IOException("连接 GitHub 超时，请检查网络或代理后重试", e)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("检查更新失败：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            conn?.disconnect()
        }

        val json = try {
            JSONObject(responseBody)
        } catch (e: Exception) {
            throw IOException("解析版本信息失败", e)
        }

        val tagName = json.optString("tag_name").trim()
        if (tagName.isEmpty()) {
            throw IOException("线上版本信息不完整（缺少 tag_name）")
        }
        val remoteVersionName = tagName.removePrefix("v").removePrefix("V").trim()
        val rawBody = json.optString("body", "")

        val remoteVersionCode = versionCodeRegex.find(rawBody)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val expectedSha256 = sha256Regex.find(rawBody)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        val cleanNotes = htmlCommentRegex.replace(rawBody, "")
            .replace("\r\n", "\n")
            .trim()
            .take(1200)

        val assets = json.optJSONArray("assets")
            ?: throw IOException("该版本未包含可下载的 APK 安装包")

        var apkName = ""
        var apkUrl = ""
        var apkSizeBytes = 0L
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (name.lowercase(Locale.ROOT).endsWith(".apk")) {
                apkName = name
                apkUrl = asset.optString("browser_download_url")
                apkSizeBytes = asset.optLong("size", 0L)
                break
            }
        }
        if (apkUrl.isBlank()) {
            throw IOException("最新版本（$tagName）尚未上传 APK 文件")
        }

        val release = UpdateReleaseInfo(
            tagName = tagName,
            versionName = remoteVersionName,
            versionCode = remoteVersionCode,
            releaseNotes = cleanNotes,
            apkName = sanitizeApkFileName(apkName),
            apkUrl = apkUrl,
            apkSizeBytes = apkSizeBytes,
            expectedSha256 = expectedSha256
        )

        val isNewer = if (remoteVersionCode > 0) {
            remoteVersionCode > currentVersionCode ||
                (remoteVersionCode == currentVersionCode &&
                    compareSemVer(remoteVersionName, currentVersionName) > 0)
        } else {
            compareSemVer(remoteVersionName, currentVersionName) > 0
        }

        return UpdateCheckResult(hasUpdate = isNewer, release = release)
    }

    fun downloadApk(
        context: Context,
        release: UpdateReleaseInfo,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val updatesDir = File(context.cacheDir, "updates").apply {
            if (exists()) {
                listFiles()?.forEach { it.delete() }
            }
            mkdirs()
        }

        val destFile = File(updatesDir, release.apkName)
        val partFile = File(updatesDir, "${release.apkName}.part")

        var currentUrl = release.apkUrl
        var redirects = 0
        var conn: HttpURLConnection? = null

        try {
            while (true) {
                if (isCancelled()) throw CancellationException("用户取消下载")
                conn?.disconnect()
                val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "LuYou-Android/${BuildConfig.VERSION_NAME}")
                    setRequestProperty("Accept", "application/octet-stream,*/*")
                }
                conn = nextConn
                val code = nextConn.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 || code == 308
                ) {
                    if (redirects >= MAX_REDIRECTS) {
                        throw IOException("下载重定向次数过多")
                    }
                    val location = nextConn.getHeaderField("Location")
                        ?: throw IOException("下载跳转地址为空")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IOException("下载安装包失败（HTTP $code）")
                }
                break
            }

            val activeConn = conn ?: throw IOException("无法建立下载连接")
            val headerLength = activeConn.contentLengthLong
            val totalBytes = when {
                headerLength > 0L -> headerLength
                release.apkSizeBytes > 0L -> release.apkSizeBytes
                else -> -1L
            }

            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var downloaded = 0L
            var lastReportMs = 0L

            activeConn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        if (isCancelled()) throw CancellationException("用户取消下载")
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 150L) {
                            lastReportMs = now
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            } else {
                                -1
                            }
                            onProgress(pct, downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            if (downloaded <= 0L) {
                throw IOException("下载到的安装包为空")
            }

            val expectedSha = release.expectedSha256
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IOException("安装包 SHA-256 校验失败，请重试")
                }
            }

            if (destFile.exists()) {
                destFile.delete()
            }
            if (!partFile.renameTo(destFile)) {
                throw IOException("无法保存下载的安装包")
            }

            onProgress(100, downloaded, if (totalBytes > 0L) totalBytes else downloaded)
            return destFile
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: UnknownHostException) {
            partFile.delete()
            throw IOException("下载连接失败，请检查网络或代理后重试", e)
        } catch (e: SocketTimeoutException) {
            partFile.delete()
            throw IOException("下载超时，请稍后重试", e)
        } catch (e: IOException) {
            partFile.delete()
            throw e
        } catch (e: Exception) {
            partFile.delete()
            throw IOException("下载失败：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun sanitizeApkFileName(raw: String): String {
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
        return if (leaf.lowercase(Locale.ROOT).endsWith(".apk")) leaf else "LuYou-update.apk"
    }

    private fun compareSemVer(a: String, b: String): Int {
        val partsA = a.split('.', '-', '_').mapNotNull { it.toIntOrNull() }
        val partsB = b.split('.', '-', '_').mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
