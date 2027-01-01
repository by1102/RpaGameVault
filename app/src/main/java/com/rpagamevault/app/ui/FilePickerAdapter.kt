package com.rpagamevault.app.ui

import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.rpagamevault.app.R
import com.rpagamevault.app.databinding.ItemFilePickerBinding
import com.rpagamevault.app.util.FileUtils
import com.rpagamevault.app.util.ScannedFile
import java.util.Locale

class FilePickerAdapter(
    private val allItems: List<ScannedFile>,
    private val multiSelect: Boolean,
    private val onSingleClick: ((ScannedFile) -> Unit)? = null,
    private val onSelectionChanged: ((selectedItems: List<ScannedFile>) -> Unit)? = null
) : RecyclerView.Adapter<FilePickerAdapter.FileViewHolder>() {

    private val selectedPaths = LinkedHashSet<String>()
    private var filteredItems: List<ScannedFile> = allItems

    fun filter(query: String): Int {
        val trimmed = query.trim().lowercase(Locale.ROOT)
        filteredItems = if (trimmed.isEmpty()) {
            allItems
        } else {
            allItems.filter { item ->
                item.name.lowercase(Locale.ROOT).contains(trimmed) ||
                    item.displayParentPath.lowercase(Locale.ROOT).contains(trimmed)
            }
        }
        notifyDataSetChanged()
        return filteredItems.size
    }

    fun getSelectedItems(): List<ScannedFile> {
        return allItems.filter { it.file.absolutePath in selectedPaths }
    }

    fun areAllFilteredSelected(): Boolean {
        if (filteredItems.isEmpty()) return false
        return filteredItems.all { it.file.absolutePath in selectedPaths }
    }

    fun toggleSelectAllFiltered() {
        if (filteredItems.isEmpty()) return
        if (areAllFilteredSelected()) {
            filteredItems.forEach { selectedPaths.remove(it.file.absolutePath) }
        } else {
            filteredItems.forEach { selectedPaths.add(it.file.absolutePath) }
        }
        notifyDataSetChanged()
        onSelectionChanged?.invoke(getSelectedItems())
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val binding = ItemFilePickerBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return FileViewHolder(binding)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        holder.bind(filteredItems[position])
    }

    override fun getItemCount(): Int = filteredItems.size

    inner class FileViewHolder(private val binding: ItemFilePickerBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ScannedFile) {
            val ctx = binding.root.context
            val extLower = item.extension.lowercase(Locale.ROOT)
            val badgeColorRes = when (extLower) {
                "zip" -> R.color.badge_zip
                "7z" -> R.color.badge_7z
                "rar" -> R.color.badge_rar
                "apk" -> R.color.badge_apk
                "rpa" -> R.color.badge_rpa
                else -> R.color.badge_other
            }

            binding.tvExtBadge.text = item.extension.uppercase(Locale.ROOT).take(4).ifBlank { "FILE" }
            binding.tvExtBadge.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(ctx, badgeColorRes))

            binding.tvFileName.text = item.name
            binding.tvFileSize.text = FileUtils.formatSize(item.sizeBytes)
            binding.tvFileTime.text = item.displayTime
            binding.tvFilePath.text = "📁 ${item.displayParentPath}"

            if (multiSelect) {
                val path = item.file.absolutePath
                val isSelected = path in selectedPaths
                binding.cbSelect.visibility = View.VISIBLE
                binding.cbSelect.isChecked = isSelected

                val strokeColor = if (isSelected) R.color.accent_primary else R.color.divider_color
                val cardBg = if (isSelected) R.color.bg_card_elevated else R.color.bg_card
                val strokeDp = if (isSelected) 1.5f else 1f
                val strokePx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    strokeDp,
                    ctx.resources.displayMetrics
                ).toInt().coerceAtLeast(1)

                binding.cardFile.strokeColor = ContextCompat.getColor(ctx, strokeColor)
                binding.cardFile.strokeWidth = strokePx
                binding.cardFile.setCardBackgroundColor(ContextCompat.getColor(ctx, cardBg))

                binding.cardFile.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    if (path in selectedPaths) {
                        selectedPaths.remove(path)
                    } else {
                        selectedPaths.add(path)
                    }
                    notifyItemChanged(pos)
                    onSelectionChanged?.invoke(getSelectedItems())
                }
            } else {
                binding.cbSelect.visibility = View.GONE
                val strokePx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    1f,
                    ctx.resources.displayMetrics
                ).toInt().coerceAtLeast(1)
                binding.cardFile.strokeColor = ContextCompat.getColor(ctx, R.color.divider_color)
                binding.cardFile.strokeWidth = strokePx
                binding.cardFile.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_card))
                binding.cardFile.setOnClickListener { onSingleClick?.invoke(item) }
            }
        }
    }
}
