package com.rpagamevault.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.rpagamevault.app.R
import com.rpagamevault.app.databinding.ItemGameBinding
import com.rpagamevault.app.model.GameRecord
import com.rpagamevault.app.util.FileUtils
import java.io.File

data class GameUiItem(
    val record: GameRecord,
    val isInstalled: Boolean,
    val dataSizeBytes: Long
)

class GameAdapter(
    private val onLaunch: (GameUiItem) -> Unit,
    private val onReinstallApk: (GameUiItem) -> Unit,
    private val onUninstall: (GameUiItem) -> Unit
) : RecyclerView.Adapter<GameAdapter.GameViewHolder>() {

    private val items = mutableListOf<GameUiItem>()

    fun submitList(newItems: List<GameUiItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GameViewHolder {
        val binding = ItemGameBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return GameViewHolder(binding)
    }

    override fun onBindViewHolder(holder: GameViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class GameViewHolder(private val binding: ItemGameBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: GameUiItem) {
            val ctx = binding.root.context
            val rec = item.record

            binding.tvGameName.text = rec.name.ifBlank { rec.packageName }
            binding.tvPackageName.text = rec.packageName.ifBlank { "未识别包名（仅数据包）" }

            if (item.isInstalled) {
                binding.tvStatus.text = "已安装"
                binding.tvStatus.setTextColor(ContextCompat.getColor(ctx, R.color.accent_secondary))
            } else {
                binding.tvStatus.text = "未装APK"
                binding.tvStatus.setTextColor(ContextCompat.getColor(ctx, R.color.accent_warning))
            }

            binding.tvDataPath.text = if (rec.dataDirPath.isNotBlank()) {
                "数据目录: ${FileUtils.toDisplayRelativePath(rec.dataDirPath)}"
            } else {
                "数据目录: 单 APK 直装版（无外置数据包）"
            }

            binding.tvDataSize.text = "外置数据占用: ${FileUtils.formatSize(item.dataSizeBytes)}"

            val hasCachedApk = rec.tempApkPath.isNotBlank() && File(rec.tempApkPath).exists()
            binding.btnReinstall.visibility = if (hasCachedApk) View.VISIBLE else View.GONE
            binding.btnLaunch.isEnabled = item.isInstalled

            binding.btnLaunch.setOnClickListener { onLaunch(item) }
            binding.btnReinstall.setOnClickListener { onReinstallApk(item) }
            binding.btnUninstall.setOnClickListener { onUninstall(item) }
        }
    }
}
