package com.rpagamevault.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rpagamevault.app.data.LedgerRepository
import com.rpagamevault.app.databinding.ActivityMainBinding
import com.rpagamevault.app.databinding.DialogInstallConfigBinding
import com.rpagamevault.app.databinding.DialogProgressBinding
import com.rpagamevault.app.model.GameRecord
import com.rpagamevault.app.ui.GameAdapter
import com.rpagamevault.app.ui.GameUiItem
import com.rpagamevault.app.util.FileScanner
import com.rpagamevault.app.util.FileUtils
import com.rpagamevault.app.util.GameAnalyzer
import com.rpagamevault.app.util.ZipInspectionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: LedgerRepository
    private lateinit var adapter: GameAdapter

    private val apkCacheDir: File
        get() = File(filesDir, "cached_apks").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = LedgerRepository(this)
        adapter = GameAdapter(
            onLaunch = { launchGame(it) },
            onReinstallApk = { triggerApkInstall(File(it.record.tempApkPath)) },
            onUninstall = { confirmThoroughUninstall(it) }
        )

        binding.recyclerGames.layoutManager = LinearLayoutManager(this)
        binding.recyclerGames.adapter = adapter

        binding.btnGrantStorage.setOnClickListener { requestStoragePermission() }
        binding.btnGrantInstall.setOnClickListener { requestInstallPermission() }
        binding.btnImportZip.setOnClickListener { startZipImportFlow() }
        binding.btnImportLoose.setOnClickListener { startLooseFilesImportFlow() }
        binding.btnScanResiduals.setOnClickListener { showResidualCleanerDialog() }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionCard()
        refreshGameList()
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
        lifecycleScope.launch {
            val uiItems = withContext(Dispatchers.IO) {
                repository.loadAll().map { record ->
                    val installed = GameAnalyzer.isPackageInstalled(this@MainActivity, record.packageName)
                    val dataSize = if (record.dataDirPath.isNotBlank()) {
                        FileUtils.calculateSize(File(record.dataDirPath))
                    } else 0L
                    GameUiItem(record, installed, dataSize)
                }
            }

            adapter.submitList(uiItems)
            binding.emptyView.visibility = if (uiItems.isEmpty()) View.VISIBLE else View.GONE

            val totalSize = uiItems.sumOf { it.dataSizeBytes }
            binding.tvSummary.text = "已托管 ${uiItems.size} 款 · 外置数据 ${FileUtils.formatSize(totalSize)}"
        }
    }

    // ==================== 模式 A: 导入 ZIP 压缩包 ====================

    private fun startZipImportFlow() {
        if (!ensurePermissionsReady()) return

        lifecycleScope.launch {
            val zips = withContext(Dispatchers.IO) {
                FileScanner.scanByExtensions(setOf("zip"))
            }

            if (zips.isEmpty()) {
                Toast.makeText(
                    this@MainActivity,
                    "在 Download 及常见浏览器下载目录中未找到 .zip 文件",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            val labels = zips.map { file ->
                "${file.name}\n${FileUtils.formatSize(file.length())} · ${FileUtils.toDisplayRelativePath(file.parent ?: "")}"
            }.toTypedArray()

            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("选择要安装的游戏 ZIP 包")
                .setItems(labels) { _, which ->
                    inspectAndConfirmZip(zips[which])
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun inspectAndConfirmZip(zipFile: File) {
        val progressUi = showProgressDialog("正在分析压缩包结构...")
        lifecycleScope.launch {
            val inspection = try {
                withContext(Dispatchers.IO) { GameAnalyzer.inspectZip(zipFile) }
            } catch (e: Exception) {
                progressUi.dialog.dismiss()
                Toast.makeText(this@MainActivity, "压缩包读取失败：${e.message}", Toast.LENGTH_LONG).show()
                return@launch
            }
            progressUi.dialog.dismiss()

            if (inspection.apkEntryName == null && inspection.rpaEntryNames.isEmpty()) {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("未识别到安卓游戏文件")
                    .setMessage("该压缩包里没有找到 .apk 或 .rpa 文件。\n请确认它不是电脑版（.exe）或纯语言补丁包。")
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }

            showZipConfirmDialog(inspection)
        }
    }

    private fun showZipConfirmDialog(inspection: ZipInspectionResult) {
        val dialogBinding = DialogInstallConfigBinding.inflate(LayoutInflater.from(this))

        val apkLabel = inspection.apkEntryName?.substringAfterLast('/') ?: "未检测到 APK"
        val rpaLabel = if (inspection.rpaEntryNames.isEmpty()) {
            "无外置 .rpa（单 APK 直装版）"
        } else {
            inspection.rpaEntryNames.joinToString(", ") { it.substringAfterLast('/') }
        }

        dialogBinding.tvDetectedInfo.text = buildString {
            append("源文件：${inspection.zipFile.name}\n")
            append("安装包：$apkLabel\n")
            append("数据包：$rpaLabel\n")
            append("预计释放：${FileUtils.formatSize(inspection.totalExtractBytes)}")
        }
        dialogBinding.etGameName.setText(inspection.suggestedGameName)

        if (inspection.rpaEntryNames.isEmpty()) {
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
                val deleteSource = dialogBinding.cbDeleteSource.isChecked
                executeZipInstall(inspection, gameName, relativePath, deleteSource)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun executeZipInstall(
        inspection: ZipInspectionResult,
        gameName: String,
        relativeDataPath: String,
        deleteSourceZip: Boolean
    ) {
        val progressUi = showProgressDialog("正在解压，请保持屏幕常亮...")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        lifecycleScope.launch {
            try {
                val targetDir = if (relativeDataPath.isNotBlank() && inspection.rpaEntryNames.isNotEmpty()) {
                    FileUtils.resolveRelativePath(relativeDataPath)
                } else null

                val extractedApk = withContext(Dispatchers.IO) {
                    GameAnalyzer.extractFromZip(
                        inspection = inspection,
                        targetDataDir = targetDir ?: apkCacheDir,
                        apkCacheDir = apkCacheDir
                    ) { percent, status ->
                        runOnUiThread {
                            progressUi.binding.progressBar.isIndeterminate = false
                            progressUi.binding.progressBar.progress = percent
                            progressUi.binding.tvProgressDetail.text = "$percent% · $status"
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

                progressUi.dialog.dismiss()
                refreshGameList()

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
            } catch (e: Exception) {
                progressUi.dialog.dismiss()
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("安装过程出错")
                    .setMessage(e.message ?: "解压失败，请检查手机剩余空间是否足够。")
                    .setPositiveButton("确定", null)
                    .show()
            } finally {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // ==================== 模式 B: 导入零散 APK + RPA ====================

    private fun startLooseFilesImportFlow() {
        if (!ensurePermissionsReady()) return

        lifecycleScope.launch {
            val apks = withContext(Dispatchers.IO) { FileScanner.scanByExtensions(setOf("apk")) }
            val rpas = withContext(Dispatchers.IO) { FileScanner.scanByExtensions(setOf("rpa")) }

            if (apks.isEmpty()) {
                Toast.makeText(
                    this@MainActivity,
                    "未在下载目录中找到 .apk 文件，请先下载游戏启动器 APK",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            val apkLabels = apks.map {
                "${it.name}\n${FileUtils.formatSize(it.length())} · ${FileUtils.toDisplayRelativePath(it.parent ?: "")}"
            }.toTypedArray()

            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("第 1 步：选择游戏 APK 安装包")
                .setItems(apkLabels) { _, which ->
                    val chosenApk = apks[which]
                    if (rpas.isEmpty()) {
                        showLooseConfirmDialog(chosenApk, emptyList())
                    } else {
                        pickRpaFilesForLooseImport(chosenApk, rpas)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun pickRpaFilesForLooseImport(chosenApk: File, rpas: List<File>) {
        val checked = BooleanArray(rpas.size) { false }
        val rpaLabels = rpas.map {
            "${it.name} (${FileUtils.formatSize(it.length())})"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("第 2 步：勾选配套的 .rpa 数据包（没有可直接点下一步）")
            .setMultiChoiceItems(rpaLabels, checked) { _, index, isChecked ->
                checked[index] = isChecked
            }
            .setPositiveButton("下一步") { _, _ ->
                val selectedRpas = rpas.filterIndexed { index, _ -> checked[index] }
                showLooseConfirmDialog(chosenApk, selectedRpas)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showLooseConfirmDialog(apkFile: File, rpaFiles: List<File>) {
        val apkMeta = GameAnalyzer.readApkMeta(this, apkFile)
        val suggestedPath = GameAnalyzer.detectTargetRelativePath(
            noteText = "",
            hintFileName = "${apkFile.name} ${apkMeta.packageName}",
            fallbackGameName = apkMeta.appName
        )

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
        val progressUi = showProgressDialog("正在移动数据包...")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        lifecycleScope.launch {
            try {
                val targetDir = if (rpaFiles.isNotEmpty() && relativeDataPath.isNotBlank()) {
                    FileUtils.resolveRelativePath(relativeDataPath).apply { mkdirs() }
                } else null

                val cachedApk = withContext(Dispatchers.IO) {
                    if (targetDir != null) {
                        rpaFiles.forEachIndexed { idx, rpa ->
                            val dst = File(targetDir, rpa.name)
                            FileUtils.moveOrCopyFile(rpa, dst) { copied, total ->
                                val pct = if (total > 0) ((copied * 100L) / total).toInt() else 100
                                runOnUiThread {
                                    progressUi.binding.progressBar.isIndeterminate = false
                                    progressUi.binding.progressBar.progress = pct
                                    progressUi.binding.tvProgressDetail.text =
                                        "移动数据包 (${idx + 1}/${rpaFiles.size}) ${rpa.name}"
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

                progressUi.dialog.dismiss()
                refreshGameList()
                triggerApkInstall(cachedApk)
            } catch (e: Exception) {
                progressUi.dialog.dismiss()
                Toast.makeText(this@MainActivity, "操作失败：${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // ==================== 启动 / 安装 / 彻底卸载 ====================

    private fun launchGame(item: GameUiItem) {
        val pkg = item.record.packageName
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            startActivity(launchIntent)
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
        val msg = buildString {
            append("即将彻底清理《${rec.name}》：\n\n")
            if (item.isInstalled) {
                append("1. 拉起系统卸载程序：${rec.packageName}\n")
            }
            if (rec.dataDirPath.isNotBlank()) {
                append("2. 永久删除数据目录：${FileUtils.toDisplayRelativePath(rec.dataDirPath)}（${FileUtils.formatSize(item.dataSizeBytes)}）\n")
            }
            append("3. 清除缓存安装包及托管记录\n\n")
            append("注意：该操作会一并删除该目录下的数据文件，无法从回收站恢复。")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("确认彻底卸载？")
            .setMessage(msg)
            .setPositiveButton("彻底卸载") { _, _ ->
                executeThoroughUninstall(item)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun executeThoroughUninstall(item: GameUiItem) {
        val rec = item.record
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
                Toast.makeText(
                    this@MainActivity,
                    "已清理 ${FileUtils.formatSize(freedBytes)} 残留文件，请在弹窗中确认卸载应用",
                    Toast.LENGTH_LONG
                ).show()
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

        lifecycleScope.launch {
            val largeFiles = withContext(Dispatchers.IO) {
                FileScanner.scanResidualLargeFiles(minBytes = 50L * 1024L * 1024L)
            }

            if (largeFiles.isEmpty()) {
                Toast.makeText(this@MainActivity, "下载目录很干净，没有超过 50MB 的游戏安装包残留", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val checked = BooleanArray(largeFiles.size) { false }
            val labels = largeFiles.map {
                "${it.name} (${FileUtils.formatSize(it.length())})"
            }.toTypedArray()

            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("清理下载目录大文件残留（>50MB）")
                .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                    checked[index] = isChecked
                }
                .setPositiveButton("永久删除选中项") { _, _ ->
                    val toDelete = largeFiles.filterIndexed { index, _ -> checked[index] }
                    if (toDelete.isEmpty()) return@setPositiveButton
                    lifecycleScope.launch {
                        val freed = withContext(Dispatchers.IO) {
                            var sum = 0L
                            toDelete.forEach { file ->
                                val len = file.length()
                                if (file.delete()) sum += len
                            }
                            sum
                        }
                        Toast.makeText(
                            this@MainActivity,
                            "已彻底删除 ${toDelete.size} 个文件，释放 ${FileUtils.formatSize(freed)}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    // ==================== 辅助进度弹窗 ====================

    private data class ProgressUi(
        val dialog: AlertDialog,
        val binding: DialogProgressBinding
    )

    private fun showProgressDialog(title: String): ProgressUi {
        val progressBinding = DialogProgressBinding.inflate(LayoutInflater.from(this))
        progressBinding.tvProgressTitle.text = title
        progressBinding.progressBar.isIndeterminate = true
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(progressBinding.root)
            .setCancelable(false)
            .create()
        dialog.show()
        return ProgressUi(dialog, progressBinding)
    }
}
