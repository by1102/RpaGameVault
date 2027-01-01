package com.rpagamevault.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rpagamevault.app.data.LedgerRepository
import com.rpagamevault.app.databinding.ActivityMainBinding
import com.rpagamevault.app.databinding.DialogFilePickerBinding
import com.rpagamevault.app.databinding.DialogInstallConfigBinding
import com.rpagamevault.app.databinding.DialogPasswordBinding
import com.rpagamevault.app.databinding.DialogProgressBinding
import com.rpagamevault.app.model.GameRecord
import com.rpagamevault.app.ui.AppPickerAdapter
import com.rpagamevault.app.ui.FilePickerAdapter
import com.rpagamevault.app.ui.GameAdapter
import com.rpagamevault.app.ui.GameUiItem
import com.rpagamevault.app.util.ApkMeta
import com.rpagamevault.app.util.AppScanner
import com.rpagamevault.app.util.AppUpdater
import com.rpagamevault.app.util.ArchiveErrorType
import com.rpagamevault.app.util.ArchiveReadException
import com.rpagamevault.app.util.FileScanner
import com.rpagamevault.app.util.FileUtils
import com.rpagamevault.app.util.GameAnalyzer
import com.rpagamevault.app.util.InstalledAppItem
import com.rpagamevault.app.util.ScannedFile
import com.rpagamevault.app.util.UpdateReleaseInfo
import com.rpagamevault.app.util.ZipInspectionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private companion object {
        const val MENU_PIN = 1
        const val MENU_LAUNCH = 2
        const val MENU_INSTALL_APK = 3
        const val MENU_DETAILS = 4
        const val MENU_REMOVE_ONLY = 5
        const val MENU_UNINSTALL = 6
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: LedgerRepository
    private lateinit var adapter: GameAdapter

    private var isOperationBusy = false
    private var activeOperationJob: Job? = null
    private var refreshJob: Job? = null
    private var cachedAvailableUpdate: UpdateReleaseInfo? = null

    private val apkCacheDir: File
        get() = File(filesDir, "cached_apks").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        repository = LedgerRepository(this)
        adapter = GameAdapter(
            onCardClick = { handleGameCardClick(it) },
            onMoreClick = { item, anchor -> showGameMoreMenu(item, anchor) }
        )

        binding.recyclerGames.layoutManager = LinearLayoutManager(this)
        binding.recyclerGames.adapter = adapter

        binding.tvVersionBadge.text = "v${BuildConfig.VERSION_NAME}"
        binding.tvVersionBadge.setOnClickListener { handleVersionBadgeClick() }

        binding.btnGrantStorage.setOnClickListener { requestStoragePermission() }
        binding.btnGrantInstall.setOnClickListener { requestInstallPermission() }
        binding.btnImportZip.setOnClickListener { startZipImportFlow() }
        binding.btnImportLoose.setOnClickListener { startLooseFilesImportFlow() }
        binding.btnAdoptApps.setOnClickListener { startAdoptInstalledAppsFlow() }
        binding.btnScanResiduals.setOnClickListener { showResidualCleanerDialog() }

        checkForUpdateSilently()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionCard()
        refreshGameList()
    }

    private fun setActionButtonsEnabled(enabled: Boolean) {
        binding.btnImportZip.isEnabled = enabled
        binding.btnImportLoose.isEnabled = enabled
        binding.btnAdoptApps.isEnabled = enabled
        binding.btnScanResiduals.isEnabled = enabled
        binding.tvVersionBadge.isEnabled = enabled
    }

    private fun beginBusyOperation(): Boolean {
        if (isOperationBusy) return false
        isOperationBusy = true
        setActionButtonsEnabled(false)
        return true
    }

    private fun endBusyOperation() {
        isOperationBusy = false
        activeOperationJob = null
        setActionButtonsEnabled(true)
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasInstallPermission(): Boolean {
        return packageManager.canRequestPackageInstalls()
    }

    private fun updatePermissionCard() {
        val storageOk = hasStoragePermission()
        val installOk = hasInstallPermission()

        binding.cardPermissions.visibility = if (storageOk && installOk) View.GONE else View.VISIBLE
        binding.btnGrantStorage.isEnabled = !storageOk
        binding.btnGrantStorage.text = if (storageOk) "文件权限已开启" else "开启文件权限"
        binding.btnGrantInstall.isEnabled = !installOk
        binding.btnGrantInstall.text = if (installOk) "安装权限已开启" else "开启安装权限"
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                1001
            )
        }
    }

    private fun requestInstallPermission() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:$packageName")
        }
        startActivity(intent)
    }

    private fun ensurePermissionsReady(): Boolean {
        if (!hasStoragePermission()) {
            Toast.makeText(this, "请先开启“所有文件访问权限”", Toast.LENGTH_SHORT).show()
            requestStoragePermission()
            return false
        }
        if (!hasInstallPermission()) {
            Toast.makeText(this, "请先开启“安装未知应用权限”", Toast.LENGTH_SHORT).show()
            requestInstallPermission()
            return false
        }
        return true
    }

    private fun refreshGameList() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val uiItems = withContext(Dispatchers.IO) {
                repository.loadAll().map { record ->
                    val installed = GameAnalyzer.isPackageInstalled(this@MainActivity, record.packageName)
                    val dataSize = if (record.dataDirPath.isNotBlank()) {
                        FileUtils.calculateSize(File(record.dataDirPath))
                    } else 0L
                    val hasCachedApk = record.tempApkPath.isNotBlank() && File(record.tempApkPath).exists()
                    val appIcon = GameAnalyzer.loadGameIcon(
                        this@MainActivity,
                        record.packageName,
                        record.tempApkPath
                    )
                    GameUiItem(record, installed, dataSize, hasCachedApk, appIcon)
                }
            }

            if (isFinishing || isDestroyed) return@launch
            adapter.submitList(uiItems)
            binding.emptyView.visibility = if (uiItems.isEmpty()) View.VISIBLE else View.GONE

            val totalSize = uiItems.sumOf { it.dataSizeBytes }
            binding.tvSummary.text = "已收录 ${uiItems.size} 款 · 外置数据 ${FileUtils.formatSize(totalSize)}"
        }
    }

    // ==================== 模式 A: 导入游戏压缩包 (ZIP / 7z / RAR) ====================

    private fun startZipImportFlow() {
        if (!ensurePermissionsReady()) return
        if (!beginBusyOperation()) return

        val cancelled = AtomicBoolean(false)
        val progressUi = showProgressDialog(
            title = "正在扫描下载目录中的压缩包...",
            initialDetail = "正在检索常见下载目录..."
        ) {
            cancelled.set(true)
            activeOperationJob?.cancel()
        }

        activeOperationJob = lifecycleScope.launch {
            val archives = try {
                withContext(Dispatchers.IO) {
                    FileScanner.scanByExtensions(
                        extensions = setOf("zip", "7z", "rar"),
                        shouldContinue = { !cancelled.get() && isActive }
                    ) { dirs, matched ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                progressUi.binding.tvProgressDetail.text =
                                    "已扫描 $dirs 个目录 · 发现 $matched 个压缩包"
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "扫描目录失败：${e.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            } finally {
                safeDismiss(progressUi.dialog)
                endBusyOperation()
            }

            if (cancelled.get() || isFinishing || isDestroyed) return@launch

            if (archives.isEmpty()) {
                Toast.makeText(
                    this@MainActivity,
                    "在 Download、Quark、BaiduNetdisk 等常见下载目录中未找到 .zip / .7z / .rar 文件",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            showSingleFilePickerDialog(
                title = "选择游戏压缩包（共 ${archives.size} 个）",
                subtitle = "支持 ZIP / 7z / RAR · 按修改时间从新到旧",
                files = archives
            ) { chosen ->
                inspectAndConfirmZip(chosen.file)
            }
        }
    }

    private fun inspectAndConfirmZip(zipFile: File, password: String? = null) {
        if (!beginBusyOperation()) return

        val cancelled = AtomicBoolean(false)
        val progressUi = showProgressDialog(
            title = if (password.isNullOrEmpty()) "正在分析压缩包结构..." else "正在验证密码并读取说明...",
            initialDetail = zipFile.name
        ) {
            cancelled.set(true)
            activeOperationJob?.cancel()
        }

        activeOperationJob = lifecycleScope.launch {
            var inspection: ZipInspectionResult? = null
            var archiveError: ArchiveReadException? = null
            var genericError: Exception? = null

            try {
                inspection = withContext(Dispatchers.IO) {
                    GameAnalyzer.inspectZip(
                        zipFile = zipFile,
                        password = password,
                        isCancelled = { cancelled.get() || !isActive }
                    )
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: ArchiveReadException) {
                archiveError = e
            } catch (e: Exception) {
                genericError = e
            } finally {
                safeDismiss(progressUi.dialog)
                endBusyOperation()
            }

            if (cancelled.get() || isFinishing || isDestroyed) return@launch

            archiveError?.let { e ->
                when (e.errorType) {
                    ArchiveErrorType.PASSWORD_REQUIRED -> {
                        promptZipPassword(zipFile, errorHint = null)
                    }
                    ArchiveErrorType.WRONG_PASSWORD -> {
                        Toast.makeText(this@MainActivity, "解压密码错误，请重新输入", Toast.LENGTH_SHORT).show()
                        promptZipPassword(zipFile, errorHint = e.userMessage)
                    }
                    else -> {
                        showArchiveErrorDialog("压缩包读取失败", e.userMessage, e.technicalDetail)
                    }
                }
                return@launch
            }

            genericError?.let { e ->
                showArchiveErrorDialog(
                    title = "压缩包读取失败",
                    userMessage = e.message?.ifBlank { e.javaClass.simpleName } ?: e.javaClass.simpleName,
                    technicalDetail = "file=${zipFile.name}, ex=${e.javaClass.name}, msg=${e.message}"
                )
                return@launch
            }

            val result = inspection ?: return@launch

            if (result.apkEntry == null && result.rpaEntries.isEmpty()) {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("未识别到安卓游戏文件")
                    .setMessage("该压缩包里没有找到 .apk 或 .rpa 文件。\n请确认它不是电脑版（.exe）或纯语言补丁包。")
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }

            if (result.isEncrypted && password.isNullOrEmpty()) {
                promptZipPassword(zipFile, errorHint = null)
                return@launch
            }

            showZipConfirmDialog(result, password)
        }
    }

    private fun promptZipPassword(zipFile: File, errorHint: String?) {
        val passwordBinding = DialogPasswordBinding.inflate(LayoutInflater.from(this))
        passwordBinding.tvPasswordHint.text = errorHint
            ?: "压缩包「${zipFile.name}」已加密，请输入解压密码以继续。"

        passwordBinding.cbShowPassword.setOnCheckedChangeListener { _, isChecked ->
            val cursor = passwordBinding.etPassword.selectionEnd.coerceAtLeast(0)
            passwordBinding.etPassword.inputType = if (isChecked) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val safeCursor = cursor.coerceAtMost(passwordBinding.etPassword.text.length)
            passwordBinding.etPassword.setSelection(safeCursor)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("需要解压密码")
            .setView(passwordBinding.root)
            .setPositiveButton("确定") { _, _ ->
                val entered = passwordBinding.etPassword.text.toString()
                if (entered.isEmpty()) {
                    Toast.makeText(this, "密码不能为空", Toast.LENGTH_SHORT).show()
                    promptZipPassword(zipFile, errorHint = "请输入有效的解压密码。")
                } else {
                    inspectAndConfirmZip(zipFile, entered)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showZipConfirmDialog(inspection: ZipInspectionResult, password: String?) {
        val dialogBinding = DialogInstallConfigBinding.inflate(LayoutInflater.from(this))

        val apkLabel = inspection.apkEntry?.safeFileName ?: "未检测到 APK"
        val rpaLabel = if (inspection.rpaEntries.isEmpty()) {
            "无外置 .rpa（单 APK 直装版）"
        } else {
            inspection.rpaEntries.joinToString(", ") { it.safeFileName }
        }

        dialogBinding.tvDetectedInfo.text = buildString {
            append("源文件：${inspection.zipFile.name}\n")
            append("安装包：$apkLabel\n")
            append("数据包：$rpaLabel\n")
            if (inspection.totalExtractBytes > 0L) {
                append("预计释放：${FileUtils.formatSize(inspection.totalExtractBytes)}")
            } else {
                append("预计释放：未知大小")
            }
            if (inspection.isEncrypted) {
                append("\n加密状态：已加密（密码已校验）")
            }
            if (!inspection.charsetName.isNullOrBlank()) {
                append("\n文件名编码：${inspection.charsetName}")
            }
            if (inspection.compressionSummary.isNotBlank()) {
                append("\n压缩方式：${inspection.compressionSummary}")
            }
        }
        dialogBinding.etGameName.setText(inspection.suggestedGameName)

        if (inspection.rpaEntries.isEmpty()) {
            dialogBinding.etTargetPath.setText("")
            dialogBinding.etTargetPath.isEnabled = false
            dialogBinding.tvNoteHint.text = "单 APK 游戏，无需配置外置数据路径。"
        } else {
            dialogBinding.etTargetPath.setText(inspection.suggestedRelativePath)
            dialogBinding.tvNoteHint.text = if (inspection.noteText.isNotBlank()) {
                "已从包内说明文件自动解析路径，确认无误即可开始。"
            } else {
                "未找到说明文档，已生成默认路径，请按游戏页面说明核对。"
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("确认安装信息")
            .setView(dialogBinding.root)
            .setPositiveButton("开始解压并安装") { _, _ ->
                val gameName = dialogBinding.etGameName.text.toString().trim()
                    .ifBlank { inspection.suggestedGameName }
                val relativePath = dialogBinding.etTargetPath.text.toString().trim()
                    .ifBlank { if (inspection.rpaEntries.isNotEmpty()) inspection.suggestedRelativePath else "" }
                val deleteSource = dialogBinding.cbDeleteSource.isChecked
                executeZipInstall(inspection, gameName, relativePath, deleteSource, password)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun executeZipInstall(
        inspection: ZipInspectionResult,
        gameName: String,
        relativeDataPath: String,
        deleteSourceZip: Boolean,
        password: String?
    ) {
        if (!beginBusyOperation()) return

        val cancelled = AtomicBoolean(false)
        val progressUi = showProgressDialog(
            title = "正在解压，请保持屏幕常亮...",
            initialDetail = "准备写入文件..."
        ) {
            cancelled.set(true)
            activeOperationJob?.cancel()
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        activeOperationJob = lifecycleScope.launch {
            try {
                val targetDir = if (relativeDataPath.isNotBlank() && inspection.rpaEntries.isNotEmpty()) {
                    FileUtils.resolveRelativePath(relativeDataPath)
                } else null

                val extractedApk = withContext(Dispatchers.IO) {
                    GameAnalyzer.extractFromZip(
                        inspection = inspection,
                        targetDataDir = targetDir ?: apkCacheDir,
                        apkCacheDir = apkCacheDir,
                        password = password,
                        isCancelled = { cancelled.get() || !isActive }
                    ) { percent, status ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                if (percent < 0) {
                                    progressUi.binding.progressBar.isIndeterminate = true
                                    progressUi.binding.tvProgressDetail.text = status
                                } else {
                                    progressUi.binding.progressBar.isIndeterminate = false
                                    progressUi.binding.progressBar.progress = percent
                                    progressUi.binding.tvProgressDetail.text = "$percent% · $status"
                                }
                            }
                        }
                    }
                }

                val apkMeta = withContext(Dispatchers.IO) {
                    if (extractedApk != null && extractedApk.exists()) {
                        GameAnalyzer.readApkMeta(this@MainActivity, extractedApk)
                    } else null
                }

                if (deleteSourceZip) {
                    withContext(Dispatchers.IO) { inspection.zipFile.delete() }
                }

                val finalName = gameName.ifBlank { apkMeta?.appName ?: "未知游戏" }
                val record = GameRecord(
                    id = UUID.randomUUID().toString(),
                    name = finalName,
                    packageName = apkMeta?.packageName ?: "",
                    dataDirPath = targetDir?.absolutePath ?: "",
                    tempApkPath = extractedApk?.absolutePath ?: "",
                    installedAt = System.currentTimeMillis(),
                    notes = inspection.noteText.take(500)
                )
                withContext(Dispatchers.IO) { repository.upsert(record) }

                safeDismiss(progressUi.dialog)
                refreshGameList()

                if (!isFinishing && !isDestroyed) {
                    if (extractedApk != null && extractedApk.exists()) {
                        Toast.makeText(
                            this@MainActivity,
                            "数据包已归位，正在拉起安装 APK（装完请先打开一次授予存储权限）",
                            Toast.LENGTH_LONG
                        ).show()
                        triggerApkInstall(extractedApk)
                    } else {
                        Toast.makeText(this@MainActivity, "数据包已归位并记账完成", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: CancellationException) {
                safeDismiss(progressUi.dialog)
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "已取消解压，临时文件已清理", Toast.LENGTH_SHORT).show()
                }
            } catch (e: ArchiveReadException) {
                safeDismiss(progressUi.dialog)
                if (!isFinishing && !isDestroyed) {
                    if (e.errorType == ArchiveErrorType.WRONG_PASSWORD) {
                        Toast.makeText(this@MainActivity, "解压密码错误，请重新输入", Toast.LENGTH_SHORT).show()
                        promptZipPassword(inspection.zipFile, errorHint = e.userMessage)
                    } else {
                        showArchiveErrorDialog("安装过程出错", e.userMessage, e.technicalDetail)
                    }
                }
            } catch (e: Exception) {
                safeDismiss(progressUi.dialog)
                if (!isFinishing && !isDestroyed) {
                    showArchiveErrorDialog(
                        title = "安装过程出错",
                        userMessage = e.message ?: "解压失败，请检查手机剩余空间是否足够。",
                        technicalDetail = "file=${inspection.zipFile.name}, ex=${e.javaClass.name}, msg=${e.message}"
                    )
                }
            } finally {
                safeDismiss(progressUi.dialog)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                endBusyOperation()
            }
        }
    }

    // ==================== 模式 B: 导入零散 APK + RPA ====================

    private fun startLooseFilesImportFlow() {
        if (!ensurePermissionsReady()) return
        if (!beginBusyOperation()) return

        val cancelled = AtomicBoolean(false)
        val progressUi = showProgressDialog(
            title = "正在扫描下载目录中的 APK 和 RPA...",
            initialDetail = "正在检索常见下载目录..."
        ) {
            cancelled.set(true)
            activeOperationJob?.cancel()
        }

        activeOperationJob = lifecycleScope.launch {
            val scanBundle = try {
                withContext(Dispatchers.IO) {
                    val matched = FileScanner.scanByExtensions(
                        extensions = setOf("apk", "rpa"),
                        shouldContinue = { !cancelled.get() && isActive }
                    ) { dirs, count ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                progressUi.binding.tvProgressDetail.text =
                                    "已扫描 $dirs 个目录 · 发现 $count 个候选文件"
                            }
                        }
                    }
                    val apks = matched.filter { it.extension == "apk" }
                    val rpas = matched.filter { it.extension == "rpa" }
                    LooseScanBundle(apks, rpas)
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "扫描目录失败：${e.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            } finally {
                safeDismiss(progressUi.dialog)
                endBusyOperation()
            }

            if (cancelled.get() || isFinishing || isDestroyed) return@launch

            if (scanBundle.apks.isEmpty()) {
                Toast.makeText(
                    this@MainActivity,
                    "未在常见下载目录中找到 .apk 文件，请先下载游戏启动器 APK",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            showSingleFilePickerDialog(
                title = "第 1 步：选择游戏 APK（共 ${scanBundle.apks.size} 个）",
                subtitle = "按修改时间从新到旧",
                files = scanBundle.apks
            ) { chosen ->
                val chosenApk = chosen.file
                if (scanBundle.rpas.isEmpty()) {
                    prepareLooseConfirmDialog(chosenApk, emptyList())
                } else {
                    pickRpaFilesForLooseImport(chosenApk, scanBundle.rpas)
                }
            }
        }
    }

    private data class LooseScanBundle(
        val apks: List<ScannedFile>,
        val rpas: List<ScannedFile>
    )

    private fun pickRpaFilesForLooseImport(
        chosenApk: File,
        rpas: List<ScannedFile>
    ) {
        showMultiFilePickerDialog(
            title = "第 2 步：勾选 .rpa 数据包",
            emptySelectionHint = "未勾选将按单 APK 安装",
            positiveButtonText = "下一步",
            files = rpas,
            allowEmptyConfirm = true
        ) { selectedRpas ->
            prepareLooseConfirmDialog(chosenApk, selectedRpas.map { it.file })
        }
    }

    private fun prepareLooseConfirmDialog(apkFile: File, rpaFiles: List<File>) {
        if (!beginBusyOperation()) return

        val progressUi = showProgressDialog(
            title = "正在读取 APK 信息...",
            initialDetail = apkFile.name
        )

        activeOperationJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val apkMeta = GameAnalyzer.readApkMeta(this@MainActivity, apkFile)
                    val suggestedPath = GameAnalyzer.detectTargetRelativePath(
                        noteText = "",
                        hintFileName = "${apkFile.name} ${apkMeta.packageName}",
                        fallbackGameName = apkMeta.appName
                    )
                    apkMeta to suggestedPath
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "读取 APK 信息失败：${e.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            } finally {
                safeDismiss(progressUi.dialog)
                endBusyOperation()
            }

            if (isFinishing || isDestroyed) return@launch
            showLooseConfirmDialog(apkFile, rpaFiles, result.first, result.second)
        }
    }

    private fun showLooseConfirmDialog(
        apkFile: File,
        rpaFiles: List<File>,
        apkMeta: ApkMeta,
        suggestedPath: String
    ) {
        val dialogBinding = DialogInstallConfigBinding.inflate(LayoutInflater.from(this))
        dialogBinding.tvDetectedInfo.text = buildString {
            append("APK 文件：${apkFile.name}\n")
            append("真实包名：${apkMeta.packageName.ifBlank { "未知" }}\n")
            append("数据包：${if (rpaFiles.isEmpty()) "无外置数据包" else rpaFiles.joinToString(", ") { it.name }}")
        }
        dialogBinding.etGameName.setText(apkMeta.appName)

        if (rpaFiles.isEmpty()) {
            dialogBinding.etTargetPath.setText("")
            dialogBinding.etTargetPath.isEnabled = false
            dialogBinding.tvNoteHint.text = "未选择 .rpa，将作为单 APK 游戏直接安装并记账。"
        } else {
            dialogBinding.etTargetPath.setText(suggestedPath)
            dialogBinding.tvNoteHint.text = "已根据 APK 包名智能匹配路径，如有出入请直接修改。"
        }
        dialogBinding.cbDeleteSource.text = "归位完成后删除下载目录里的原始 APK（数据包将直接移动，不占双倍空间）"

        MaterialAlertDialogBuilder(this)
            .setTitle("确认安装信息")
            .setView(dialogBinding.root)
            .setPositiveButton("开始归位并安装") { _, _ ->
                val gameName = dialogBinding.etGameName.text.toString().trim()
                    .ifBlank { apkMeta.appName }
                val relativePath = dialogBinding.etTargetPath.text.toString().trim()
                    .ifBlank { if (rpaFiles.isNotEmpty()) suggestedPath else "" }
                val deleteOriginalApk = dialogBinding.cbDeleteSource.isChecked
                executeLooseInstall(apkFile, rpaFiles, apkMeta.packageName, gameName, relativePath, deleteOriginalApk)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun executeLooseInstall(
        apkFile: File,
        rpaFiles: List<File>,
        packageName: String,
        gameName: String,
        relativeDataPath: String,
        deleteOriginalApk: Boolean
    ) {
        if (!beginBusyOperation()) return

        val progressUi = showProgressDialog("正在移动数据包...")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        activeOperationJob = lifecycleScope.launch {
            try {
                val targetDir = if (rpaFiles.isNotEmpty() && relativeDataPath.isNotBlank()) {
                    FileUtils.resolveRelativePath(relativeDataPath).apply { mkdirs() }
                } else null

                val cachedApk = withContext(Dispatchers.IO) {
                    if (targetDir != null) {
                        rpaFiles.forEachIndexed { idx, rpa ->
                            val dst = File(targetDir, rpa.name)
                            FileUtils.moveOrCopyFile(rpa, dst) { copied, total ->
                                val pct = if (total > 0) ((copied * 100L) / total).toInt().coerceIn(0, 100) else 100
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        progressUi.binding.progressBar.isIndeterminate = false
                                        progressUi.binding.progressBar.progress = pct
                                        progressUi.binding.tvProgressDetail.text =
                                            "移动数据包 (${idx + 1}/${rpaFiles.size}) ${rpa.name}"
                                    }
                                }
                            }
                        }
                    }
                    val destApk = File(apkCacheDir, apkFile.name)
                    apkFile.copyTo(destApk, overwrite = true)
                    if (deleteOriginalApk) {
                        apkFile.delete()
                    }
                    destApk
                }

                val record = GameRecord(
                    id = UUID.randomUUID().toString(),
                    name = gameName,
                    packageName = packageName,
                    dataDirPath = targetDir?.absolutePath ?: "",
                    tempApkPath = cachedApk.absolutePath,
                    installedAt = System.currentTimeMillis()
                )
                withContext(Dispatchers.IO) { repository.upsert(record) }

                safeDismiss(progressUi.dialog)
                refreshGameList()
                if (!isFinishing && !isDestroyed) {
                    triggerApkInstall(cachedApk)
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                safeDismiss(progressUi.dialog)
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "操作失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                safeDismiss(progressUi.dialog)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                endBusyOperation()
            }
        }
    }

    // ==================== 收录手机中已安装的游戏 / 应用 ====================

    private fun startAdoptInstalledAppsFlow() {
        if (!beginBusyOperation()) return

        val cancelled = AtomicBoolean(false)
        val progressUi = showProgressDialog(
            title = "正在扫描已安装的游戏与应用...",
            initialDetail = "请稍候..."
        ) {
            cancelled.set(true)
            activeOperationJob?.cancel()
        }

        activeOperationJob = lifecycleScope.launch {
            val apps = try {
                withContext(Dispatchers.IO) {
                    val existingPackages = repository.loadAll()
                        .mapNotNull { it.packageName.takeIf(String::isNotBlank) }
                        .toSet()
                    AppScanner.scanLaunchableUserApps(
                        context = this@MainActivity,
                        excludedPackages = existingPackages,
                        isCancelled = { cancelled.get() || !isActive }
                    )
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "扫描应用失败：${e.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            } finally {
                safeDismiss(progressUi.dialog)
                endBusyOperation()
            }

            if (cancelled.get() || isFinishing || isDestroyed) return@launch

            if (apps.isEmpty()) {
                Toast.makeText(this@MainActivity, "手机里可收录的第三方应用都已在启动器中", Toast.LENGTH_SHORT).show()
                return@launch
            }

            showAppPickerDialog(apps) { selected ->
                lifecycleScope.launch {
                    val now = System.currentTimeMillis()
                    val added = withContext(Dispatchers.IO) {
                        val records = selected.map { app ->
                            GameRecord(
                                id = UUID.randomUUID().toString(),
                                name = app.appName,
                                packageName = app.packageName,
                                dataDirPath = "",
                                tempApkPath = "",
                                installedAt = app.firstInstallTime.takeIf { it > 0L } ?: now
                            )
                        }
                        repository.upsertAll(records)
                    }
                    refreshGameList()
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@MainActivity, "已收录 $added 款到启动器", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showAppPickerDialog(
        apps: List<InstalledAppItem>,
        onConfirmed: (List<InstalledAppItem>) -> Unit
    ) {
        val pickerBinding = DialogFilePickerBinding.inflate(LayoutInflater.from(this))
        pickerBinding.btnToggleAll.visibility = View.VISIBLE
        pickerBinding.etSearch.hint = "搜索游戏名或包名..."

        lateinit var pickerAdapter: AppPickerAdapter
        fun updateHeader() {
            val selected = pickerAdapter.getSelectedItems()
            pickerBinding.tvPickerSubtitle.text = if (selected.isEmpty()) {
                "勾选要加入启动器的已装游戏（共 ${apps.size} 款）"
            } else {
                "已选 ${selected.size} / ${apps.size} 款（游戏已优先排在前面）"
            }
            pickerBinding.btnToggleAll.text =
                if (pickerAdapter.areAllFilteredSelected()) "取消全选" else "全选"
        }

        pickerAdapter = AppPickerAdapter(
            allItems = apps,
            onSelectionChanged = { updateHeader() }
        )

        updateHeader()
        pickerBinding.btnToggleAll.setOnClickListener {
            pickerAdapter.toggleSelectAllFiltered()
        }

        pickerBinding.rvFiles.layoutManager = LinearLayoutManager(this)
        pickerBinding.rvFiles.adapter = pickerAdapter
        if (apps.size > 4) {
            val lp = pickerBinding.rvFiles.layoutParams
            lp.height = (resources.displayMetrics.heightPixels * 0.55f).toInt()
            pickerBinding.rvFiles.layoutParams = lp
        }

        if (apps.size >= 4) {
            pickerBinding.etSearch.visibility = View.VISIBLE
            pickerBinding.etSearch.doAfterTextChanged { text ->
                val count = pickerAdapter.filter(text?.toString().orEmpty())
                pickerBinding.tvFilterEmpty.text = "没有匹配的游戏或应用"
                pickerBinding.tvFilterEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
                updateHeader()
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("收录已安装游戏")
            .setView(pickerBinding.root)
            .setPositiveButton("收录到启动器") { _, _ ->
                val selected = pickerAdapter.getSelectedItems()
                if (selected.isEmpty()) {
                    Toast.makeText(this, "请至少勾选一款游戏或应用", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                onConfirmed(selected)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ==================== 启动 / 菜单 / 安装 / 彻底卸载 ====================

    private fun handleGameCardClick(item: GameUiItem) {
        when {
            item.isInstalled -> launchGame(item)
            item.hasCachedApk -> {
                Toast.makeText(this, "尚未安装 APK，正在拉起安装...", Toast.LENGTH_SHORT).show()
                triggerApkInstall(File(item.record.tempApkPath))
            }
            else -> {
                Toast.makeText(this, "该游戏未安装且无缓存 APK，可点右侧 ⋮ 管理", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showGameMoreMenu(item: GameUiItem, anchor: View) {
        val rec = item.record
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, MENU_PIN, 0, if (rec.pinned) "取消置顶" else "置顶到顶部")
        if (item.isInstalled) {
            popup.menu.add(0, MENU_LAUNCH, 1, "启动游戏")
        }
        if (item.hasCachedApk) {
            popup.menu.add(0, MENU_INSTALL_APK, 2, "安装 / 重装 APK")
        }
        popup.menu.add(0, MENU_DETAILS, 3, "查看详情")
        popup.menu.add(0, MENU_REMOVE_ONLY, 4, "仅移出启动器")
        val hasManagedFiles = rec.dataDirPath.isNotBlank() || rec.tempApkPath.isNotBlank()
        val uninstallLabel = if (hasManagedFiles) "彻底卸载" else "卸载应用"
        if (item.isInstalled || hasManagedFiles) {
            popup.menu.add(0, MENU_UNINSTALL, 5, uninstallLabel)
        }

        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                MENU_PIN -> {
                    lifecycleScope.launch {
                        val nowPinned = withContext(Dispatchers.IO) {
                            repository.togglePin(rec.id)
                        }
                        refreshGameList()
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@MainActivity,
                                if (nowPinned) "已置顶《${rec.name}》" else "已取消置顶",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    true
                }
                MENU_LAUNCH -> {
                    launchGame(item)
                    true
                }
                MENU_INSTALL_APK -> {
                    triggerApkInstall(File(rec.tempApkPath))
                    true
                }
                MENU_DETAILS -> {
                    showGameDetailsDialog(item)
                    true
                }
                MENU_REMOVE_ONLY -> {
                    confirmRemoveFromLauncherOnly(item)
                    true
                }
                MENU_UNINSTALL -> {
                    confirmThoroughUninstall(item)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showGameDetailsDialog(item: GameUiItem) {
        val rec = item.record
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val lastPlayedText = if (rec.lastPlayedAt > 0L) timeFmt.format(Date(rec.lastPlayedAt)) else "尚未启动"
        val details = buildString {
            append("游戏名称：${rec.name.ifBlank { "未命名" }}\n")
            append("包名：${rec.packageName.ifBlank { "未识别" }}\n")
            append("安装状态：${if (item.isInstalled) "已安装" else "未安装 APK"}\n")
            append("是否置顶：${if (rec.pinned) "已置顶" else "否"}\n")
            append("启动次数：${rec.launchCount} 次\n")
            append("上次游玩：$lastPlayedText\n")
            if (rec.dataDirPath.isNotBlank()) {
                append("外置目录：${FileUtils.toDisplayRelativePath(rec.dataDirPath)}\n")
                append("数据占用：${FileUtils.formatSize(item.dataSizeBytes)}\n")
            } else {
                append("类型：本机应用 / 单 APK 游戏\n")
            }
            if (item.hasCachedApk) {
                append("缓存 APK：存在\n")
            }
            if (rec.notes.isNotBlank()) {
                append("\n—— 备注/说明 ——\n")
                append(rec.notes)
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("游戏详情")
            .setMessage(details.trimEnd())
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun confirmRemoveFromLauncherOnly(item: GameUiItem) {
        val rec = item.record
        MaterialAlertDialogBuilder(this)
            .setTitle("仅移出启动器？")
            .setMessage("此操作只会把《${rec.name}》从「路游」列表中移除，不会卸载手机里的应用，也不会删除任何外置数据文件。")
            .setPositiveButton("移出") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repository.removeById(rec.id) }
                    refreshGameList()
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@MainActivity, "已移出启动器", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun launchGame(item: GameUiItem) {
        val pkg = item.record.packageName
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { repository.recordLaunch(item.record.id) }
                refreshGameList()
            }
            try {
                startActivity(launchIntent)
            } catch (e: Exception) {
                Toast.makeText(this, "启动失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "未找到该应用，请先完成 APK 安装", Toast.LENGTH_SHORT).show()
        }
    }

    private fun triggerApkInstall(apkFile: File) {
        if (!apkFile.exists()) {
            Toast.makeText(this, "缓存的 APK 文件已不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }

    private fun confirmThoroughUninstall(item: GameUiItem) {
        val rec = item.record
        val hasManagedFiles = rec.dataDirPath.isNotBlank() || rec.tempApkPath.isNotBlank()
        val title = if (hasManagedFiles) "确认彻底卸载？" else "确认卸载应用？"
        val positiveText = if (hasManagedFiles) "彻底卸载" else "卸载"
        val msg = if (hasManagedFiles) {
            buildString {
                append("即将彻底清理《${rec.name}》：\n\n")
                if (item.isInstalled) {
                    append("1. 拉起系统卸载程序：${rec.packageName}\n")
                }
                if (rec.dataDirPath.isNotBlank()) {
                    append("2. 永久删除数据目录：${FileUtils.toDisplayRelativePath(rec.dataDirPath)}（${FileUtils.formatSize(item.dataSizeBytes)}）\n")
                }
                append("3. 清除缓存安装包及启动器记录\n\n")
                append("注意：该操作会一并删除该目录下的数据文件，无法从回收站恢复。")
            }
        } else {
            buildString {
                append("即将卸载《${rec.name}》：\n\n")
                if (item.isInstalled && rec.packageName.isNotBlank()) {
                    append("1. 拉起系统卸载程序：${rec.packageName}\n")
                }
                append("2. 从「路游」启动器列表中移除记录\n\n")
                append("如果只是不想在启动器里看到它，请选择「仅移出启动器」。")
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton(positiveText) { _, _ ->
                executeThoroughUninstall(item)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun executeThoroughUninstall(item: GameUiItem) {
        val rec = item.record
        val hasManagedFiles = rec.dataDirPath.isNotBlank() || rec.tempApkPath.isNotBlank()
        lifecycleScope.launch {
            val freedBytes = withContext(Dispatchers.IO) {
                var freed = 0L
                if (rec.dataDirPath.isNotBlank()) {
                    freed += FileUtils.safeDeleteGameDataDir(rec.dataDirPath)
                }
                if (rec.tempApkPath.isNotBlank()) {
                    val apk = File(rec.tempApkPath)
                    if (apk.exists()) {
                        freed += apk.length()
                        apk.delete()
                    }
                }
                repository.removeById(rec.id)
                freed
            }

            refreshGameList()

            if (item.isInstalled && rec.packageName.isNotBlank()) {
                val toastMsg = if (hasManagedFiles) {
                    "已清理 ${FileUtils.formatSize(freedBytes)} 残留文件，请在弹窗中确认卸载应用"
                } else {
                    "已移出列表，请在弹窗中确认卸载应用"
                }
                Toast.makeText(this@MainActivity, toastMsg, Toast.LENGTH_LONG).show()
                val uninstallIntent = Intent(Intent.ACTION_DELETE).apply {
                    data = Uri.parse("package:${rec.packageName}")
                }
                startActivity(uninstallIntent)
            } else {
                Toast.makeText(
                    this@MainActivity,
                    "清理完成，已释放 ${FileUtils.formatSize(freedBytes)}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // ==================== 一键扫描清理历史大文件残留 ====================

    private fun showResidualCleanerDialog() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        if (!beginBusyOperation()) return

        val cancelled = AtomicBoolean(false)
        val progressUi = showProgressDialog(
            title = "正在扫描大文件残留...",
            initialDetail = "正在检索常见下载目录..."
        ) {
            cancelled.set(true)
            activeOperationJob?.cancel()
        }

        activeOperationJob = lifecycleScope.launch {
            val largeFiles = try {
                withContext(Dispatchers.IO) {
                    FileScanner.scanResidualLargeFiles(
                        minBytes = 50L * 1024L * 1024L,
                        shouldContinue = { !cancelled.get() && isActive }
                    ) { dirs, count ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                progressUi.binding.tvProgressDetail.text =
                                    "已扫描 $dirs 个目录 · 检索到 $count 个候选"
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "扫描残留失败：${e.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            } finally {
                safeDismiss(progressUi.dialog)
                endBusyOperation()
            }

            if (cancelled.get() || isFinishing || isDestroyed) return@launch

            if (largeFiles.isEmpty()) {
                Toast.makeText(this@MainActivity, "下载目录很干净，没有超过 50MB 的游戏安装包残留", Toast.LENGTH_SHORT).show()
                return@launch
            }

            showMultiFilePickerDialog(
                title = "清理下载目录大文件残留（>50MB）",
                emptySelectionHint = "请勾选要删除的大文件",
                positiveButtonText = "永久删除选中项",
                files = largeFiles,
                allowEmptyConfirm = false
            ) { toDelete ->
                lifecycleScope.launch {
                    val freed = withContext(Dispatchers.IO) {
                        var sum = 0L
                        toDelete.forEach { item ->
                            if (item.file.delete()) sum += item.sizeBytes
                        }
                        sum
                    }
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            "已彻底删除 ${toDelete.size} 个文件，释放 ${FileUtils.formatSize(freed)}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    // ==================== 卡片式文件选择器弹窗 ====================

    private fun showSingleFilePickerDialog(
        title: String,
        subtitle: String,
        files: List<ScannedFile>,
        onPicked: (ScannedFile) -> Unit
    ) {
        val pickerBinding = DialogFilePickerBinding.inflate(LayoutInflater.from(this))
        pickerBinding.tvPickerSubtitle.text = subtitle
        pickerBinding.btnToggleAll.visibility = View.GONE

        var dialogRef: AlertDialog? = null
        val pickerAdapter = FilePickerAdapter(
            allItems = files,
            multiSelect = false,
            onSingleClick = { chosen ->
                safeDismiss(dialogRef)
                onPicked(chosen)
            }
        )

        pickerBinding.rvFiles.layoutManager = LinearLayoutManager(this)
        pickerBinding.rvFiles.adapter = pickerAdapter
        if (files.size > 4) {
            val lp = pickerBinding.rvFiles.layoutParams
            lp.height = (resources.displayMetrics.heightPixels * 0.55f).toInt()
            pickerBinding.rvFiles.layoutParams = lp
        }

        if (files.size >= 4) {
            pickerBinding.etSearch.visibility = View.VISIBLE
            pickerBinding.etSearch.doAfterTextChanged { text ->
                val count = pickerAdapter.filter(text?.toString().orEmpty())
                pickerBinding.tvFilterEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
            }
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(pickerBinding.root)
            .setNegativeButton("取消", null)
            .create()
        dialogRef = dialog
        dialog.show()
    }

    private fun showMultiFilePickerDialog(
        title: String,
        emptySelectionHint: String,
        positiveButtonText: String,
        files: List<ScannedFile>,
        allowEmptyConfirm: Boolean,
        onConfirmed: (List<ScannedFile>) -> Unit
    ) {
        val pickerBinding = DialogFilePickerBinding.inflate(LayoutInflater.from(this))
        pickerBinding.btnToggleAll.visibility = View.VISIBLE

        lateinit var pickerAdapter: FilePickerAdapter
        fun updateHeader() {
            val selected = pickerAdapter.getSelectedItems()
            if (selected.isEmpty()) {
                pickerBinding.tvPickerSubtitle.text = emptySelectionHint
            } else {
                val totalBytes = selected.sumOf { it.sizeBytes }
                pickerBinding.tvPickerSubtitle.text =
                    "已勾选 ${selected.size} / ${files.size} 项 · 合计 ${FileUtils.formatSize(totalBytes)}"
            }
            pickerBinding.btnToggleAll.text =
                if (pickerAdapter.areAllFilteredSelected()) "取消全选" else "全选"
        }

        pickerAdapter = FilePickerAdapter(
            allItems = files,
            multiSelect = true,
            onSelectionChanged = { updateHeader() }
        )

        updateHeader()
        pickerBinding.btnToggleAll.setOnClickListener {
            pickerAdapter.toggleSelectAllFiltered()
        }

        pickerBinding.rvFiles.layoutManager = LinearLayoutManager(this)
        pickerBinding.rvFiles.adapter = pickerAdapter
        if (files.size > 4) {
            val lp = pickerBinding.rvFiles.layoutParams
            lp.height = (resources.displayMetrics.heightPixels * 0.55f).toInt()
            pickerBinding.rvFiles.layoutParams = lp
        }

        if (files.size >= 4) {
            pickerBinding.etSearch.visibility = View.VISIBLE
            pickerBinding.etSearch.doAfterTextChanged { text ->
                val count = pickerAdapter.filter(text?.toString().orEmpty())
                pickerBinding.tvFilterEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
                updateHeader()
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(pickerBinding.root)
            .setPositiveButton(positiveButtonText) { _, _ ->
                val selected = pickerAdapter.getSelectedItems()
                if (selected.isEmpty() && !allowEmptyConfirm) {
                    Toast.makeText(this, "请至少勾选一个文件", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                onConfirmed(selected)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ==================== 在线检查更新与下载安装 ====================

    private fun checkForUpdateSilently() {
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { AppUpdater.checkLatestRelease() }
            } catch (_: Exception) {
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            if (result.hasUpdate) {
                cachedAvailableUpdate = result.release
                applyUpdateAvailableBadge()
            }
        }
    }

    private fun applyUpdateAvailableBadge() {
        binding.tvVersionBadge.text = "有新版 ↑"
        binding.tvVersionBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_secondary))
        binding.tvVersionBadge.setBackgroundResource(R.drawable.bg_pill_tag_green)
    }

    private fun applyCurrentVersionBadge() {
        binding.tvVersionBadge.text = "v${BuildConfig.VERSION_NAME}"
        binding.tvVersionBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_primary))
        binding.tvVersionBadge.setBackgroundResource(R.drawable.bg_pill_tag)
    }

    private fun handleVersionBadgeClick() {
        val cached = cachedAvailableUpdate
        if (cached != null) {
            showUpdateAvailableDialog(cached, isFromCache = true)
            return
        }
        checkForUpdateInteractive()
    }

    private fun checkForUpdateInteractive() {
        if (!beginBusyOperation()) return

        val progressUi = showProgressDialog(
            title = "正在检查更新...",
            initialDetail = "当前版本 v${BuildConfig.VERSION_NAME}"
        ) {
            activeOperationJob?.cancel()
        }

        activeOperationJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { AppUpdater.checkLatestRelease() }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@MainActivity,
                        e.message ?: "检查更新失败",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@launch
            } finally {
                safeDismiss(progressUi.dialog)
                endBusyOperation()
            }

            if (isFinishing || isDestroyed) return@launch

            if (result.hasUpdate) {
                cachedAvailableUpdate = result.release
                applyUpdateAvailableBadge()
                showUpdateAvailableDialog(result.release, isFromCache = false)
            } else {
                cachedAvailableUpdate = null
                applyCurrentVersionBadge()
                Toast.makeText(
                    this@MainActivity,
                    "当前已是最新版本（v${BuildConfig.VERSION_NAME}）",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showUpdateAvailableDialog(release: UpdateReleaseInfo, isFromCache: Boolean) {
        val sizeText = if (release.apkSizeBytes > 0L) FileUtils.formatSize(release.apkSizeBytes) else "未知大小"
        val message = buildString {
            append("当前版本：v${BuildConfig.VERSION_NAME}\n")
            append("最新版本：${release.tagName}（$sizeText）")
            if (release.releaseNotes.isNotBlank()) {
                append("\n\n—— 更新说明 ——\n")
                append(release.releaseNotes)
            }
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("发现新版本 ${release.tagName}")
            .setMessage(message)
            .setPositiveButton("下载并安装") { _, _ ->
                if (!hasInstallPermission()) {
                    Toast.makeText(this, "请先开启“安装未知应用权限”", Toast.LENGTH_SHORT).show()
                    requestInstallPermission()
                } else {
                    downloadAndInstallUpdate(release)
                }
            }
            .setNegativeButton("稍后再说", null)

        if (isFromCache) {
            builder.setNeutralButton("重新检查") { _, _ ->
                cachedAvailableUpdate = null
                checkForUpdateInteractive()
            }
        }

        builder.show()
    }

    private fun downloadAndInstallUpdate(release: UpdateReleaseInfo) {
        if (!beginBusyOperation()) return

        val cancelled = AtomicBoolean(false)
        val progressUi = showProgressDialog(
            title = "正在下载路游 ${release.tagName}...",
            initialDetail = "正在连接 GitHub Releases..."
        ) {
            cancelled.set(true)
            activeOperationJob?.cancel()
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        activeOperationJob = lifecycleScope.launch {
            val apkFile = try {
                withContext(Dispatchers.IO) {
                    AppUpdater.downloadApk(
                        context = this@MainActivity,
                        release = release,
                        isCancelled = { cancelled.get() || !isActive }
                    ) { pct, downloaded, total ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                if (pct < 0) {
                                    progressUi.binding.progressBar.isIndeterminate = true
                                    progressUi.binding.tvProgressDetail.text =
                                        "已下载 ${FileUtils.formatSize(downloaded)}"
                                } else {
                                    progressUi.binding.progressBar.isIndeterminate = false
                                    progressUi.binding.progressBar.progress = pct
                                    progressUi.binding.tvProgressDetail.text =
                                        "$pct% · ${FileUtils.formatSize(downloaded)} / ${FileUtils.formatSize(total)}"
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "已取消下载更新", Toast.LENGTH_SHORT).show()
                }
                return@launch
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@MainActivity,
                        e.message ?: "下载更新失败",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@launch
            } finally {
                safeDismiss(progressUi.dialog)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                endBusyOperation()
            }

            if (cancelled.get() || isFinishing || isDestroyed) return@launch

            Toast.makeText(this@MainActivity, "下载完成并校验通过，正在拉起安装...", Toast.LENGTH_SHORT).show()
            try {
                triggerApkInstall(apkFile)
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "拉起安装失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ==================== 诊断错误弹窗与辅助进度弹窗 ====================

    private fun showArchiveErrorDialog(
        title: String,
        userMessage: String,
        technicalDetail: String
    ) {
        val fullMessage = buildString {
            append(userMessage)
            if (technicalDetail.isNotBlank()) {
                append("\n\n—— 技术诊断 ——\n")
                append(technicalDetail)
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(fullMessage)
            .setNeutralButton("复制错误详情") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("RpaGameVault Error", fullMessage))
                Toast.makeText(this, "已复制错误详情", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("知道了", null)
            .show()
    }

    private data class ProgressUi(
        val dialog: AlertDialog,
        val binding: DialogProgressBinding
    )

    private fun showProgressDialog(
        title: String,
        initialDetail: String = "准备中...",
        onCancel: (() -> Unit)? = null
    ): ProgressUi {
        val progressBinding = DialogProgressBinding.inflate(LayoutInflater.from(this))
        progressBinding.tvProgressTitle.text = title
        progressBinding.tvProgressDetail.text = initialDetail
        progressBinding.progressBar.isIndeterminate = true

        val builder = MaterialAlertDialogBuilder(this)
            .setView(progressBinding.root)
            .setCancelable(onCancel != null)

        if (onCancel != null) {
            builder.setNegativeButton("取消") { _, _ -> onCancel() }
            builder.setOnCancelListener { onCancel() }
        }

        val dialog = builder.create()
        if (onCancel != null) {
            dialog.setCanceledOnTouchOutside(false)
        }
        dialog.show()
        return ProgressUi(dialog, progressBinding)
    }

    private fun safeDismiss(dialog: AlertDialog?) {
        if (dialog == null) return
        try {
            if (dialog.isShowing && !isDestroyed) {
                dialog.dismiss()
            }
        } catch (_: Exception) {
        }
    }
}
