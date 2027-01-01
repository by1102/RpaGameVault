package com.rpagamevault.app.ui

import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.rpagamevault.app.R
import com.rpagamevault.app.databinding.ItemGameBinding
import com.rpagamevault.app.model.GameRecord
import com.rpagamevault.app.util.FileUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GameUiItem(
    val record: GameRecord,
    val isInstalled: Boolean,
    val dataSizeBytes: Long,
    val hasCachedApk: Boolean,
    val appIcon: Drawable? = null
)

class GameAdapter(
    private val onCardClick: (GameUiItem) -> Unit,
    private val onMoreClick: (GameUiItem, View) -> Unit
) : RecyclerView.Adapter<GameAdapter.GameViewHolder>() {

    private val items = mutableListOf<GameUiItem>()
    private val dateFormatter = SimpleDateFormat("MM-dd", Locale.getDefault())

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

    private fun formatRelativeTime(timestampMs: Long): String {
        val diffMs = (System.currentTimeMillis() - timestampMs).coerceAtLeast(0L)
        val minutes = diffMs / 60_000L
        val hours = diffMs / 3_600_000L
        val days = diffMs / 86_400_000L
        return when {
            minutes < 1L -> "刚刚"
            minutes < 60L -> "${minutes}分钟前"
            hours < 24L -> "${hours}小时前"
            days < 7L -> "${days}天前"
            else -> dateFormatter.format(Date(timestampMs))
        }
    }

    inner class GameViewHolder(private val binding: ItemGameBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: GameUiItem) {
            val ctx = binding.root.context
            val rec = item.record

            if (item.appIcon != null) {
                binding.ivGameIcon.setImageDrawable(item.appIcon)
            } else {
                binding.ivGameIcon.setImageResource(R.drawable.ic_game_placeholder)
            }

            binding.tvGameName.text = rec.name.ifBlank { rec.packageName }
            binding.tvPinBadge.visibility = if (rec.pinned) View.VISIBLE else View.GONE

            val strokeColorRes = if (rec.pinned) R.color.accent_primary else R.color.divider_color
            val strokeDp = if (rec.pinned) 1.2f else 1f
            binding.cardGame.strokeColor = ContextCompat.getColor(ctx, strokeColorRes)
            binding.cardGame.strokeWidth = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                strokeDp,
                ctx.resources.displayMetrics
            ).toInt().coerceAtLeast(1)

            if (item.isInstalled) {
                binding.tvStatus.text = "已安装"
                binding.tvStatus.setTextColor(ContextCompat.getColor(ctx, R.color.accent_secondary))
            } else {
                binding.tvStatus.text = "未装APK"
                binding.tvStatus.setTextColor(ContextCompat.getColor(ctx, R.color.accent_warning))
            }

            binding.tvPlayStats.text = when {
                rec.launchCount > 0 && rec.lastPlayedAt > 0L ->
                    "最近游玩 ${formatRelativeTime(rec.lastPlayedAt)} · 启动 ${rec.launchCount} 次"
                item.isInstalled -> "点击卡片直接启动"
                item.hasCachedApk -> "点击卡片安装 APK"
                else -> "未安装 APK · 点右侧 ⋮ 管理"
            }

            if (rec.dataDirPath.isNotBlank()) {
                binding.tvDataMeta.text =
                    "外置数据 ${FileUtils.formatSize(item.dataSizeBytes)} · ${FileUtils.toDisplayRelativePath(rec.dataDirPath)}"
                binding.tvDataMeta.setTextColor(ContextCompat.getColor(ctx, R.color.accent_primary))
            } else {
                binding.tvDataMeta.text = "本机游戏 · ${rec.packageName.ifBlank { "未识别包名" }}"
                binding.tvDataMeta.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }

            binding.cardGame.setOnClickListener { onCardClick(item) }
            binding.btnMore.setOnClickListener { onMoreClick(item, it) }
        }
    }
}
