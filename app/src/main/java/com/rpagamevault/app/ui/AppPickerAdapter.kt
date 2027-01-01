package com.rpagamevault.app.ui

import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.rpagamevault.app.R
import com.rpagamevault.app.databinding.ItemAppPickerBinding
import com.rpagamevault.app.util.InstalledAppItem
import java.util.Locale

class AppPickerAdapter(
    private val allItems: List<InstalledAppItem>,
    private val onSelectionChanged: (List<InstalledAppItem>) -> Unit
) : RecyclerView.Adapter<AppPickerAdapter.AppViewHolder>() {

    private val selectedPackages = LinkedHashSet<String>()
    private val iconCache = HashMap<String, Drawable?>()
    private var filteredItems: List<InstalledAppItem> = allItems

    fun filter(query: String): Int {
        val trimmed = query.trim().lowercase(Locale.ROOT)
        filteredItems = if (trimmed.isEmpty()) {
            allItems
        } else {
            allItems.filter { item ->
                item.appName.lowercase(Locale.ROOT).contains(trimmed) ||
                    item.packageName.lowercase(Locale.ROOT).contains(trimmed)
            }
        }
        notifyDataSetChanged()
        return filteredItems.size
    }

    fun getSelectedItems(): List<InstalledAppItem> {
        return allItems.filter { it.packageName in selectedPackages }
    }

    fun areAllFilteredSelected(): Boolean {
        if (filteredItems.isEmpty()) return false
        return filteredItems.all { it.packageName in selectedPackages }
    }

    fun toggleSelectAllFiltered() {
        if (filteredItems.isEmpty()) return
        if (areAllFilteredSelected()) {
            filteredItems.forEach { selectedPackages.remove(it.packageName) }
        } else {
            filteredItems.forEach { selectedPackages.add(it.packageName) }
        }
        notifyDataSetChanged()
        onSelectionChanged(getSelectedItems())
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemAppPickerBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AppViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(filteredItems[position])
    }

    override fun getItemCount(): Int = filteredItems.size

    inner class AppViewHolder(private val binding: ItemAppPickerBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: InstalledAppItem) {
            val ctx = binding.root.context
            val pkg = item.packageName

            val icon = if (iconCache.containsKey(pkg)) {
                iconCache[pkg]
            } else {
                val loaded = try {
                    ctx.packageManager.getApplicationIcon(pkg)
                } catch (_: Exception) {
                    null
                }
                iconCache[pkg] = loaded
                loaded
            }

            if (icon != null) {
                binding.ivAppIcon.setImageDrawable(icon)
            } else {
                binding.ivAppIcon.setImageResource(R.drawable.ic_game_placeholder)
            }

            binding.tvAppName.text = item.appName
            binding.tvPackageName.text = pkg
            binding.tvGameTag.visibility = if (item.isGameCategory) View.VISIBLE else View.GONE

            val isSelected = pkg in selectedPackages
            binding.cbSelect.isChecked = isSelected

            val strokeColor = if (isSelected) R.color.accent_primary else R.color.divider_color
            val cardBg = if (isSelected) R.color.bg_card_elevated else R.color.bg_card
            val strokeDp = if (isSelected) 1.5f else 1f
            binding.cardApp.strokeColor = ContextCompat.getColor(ctx, strokeColor)
            binding.cardApp.strokeWidth = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                strokeDp,
                ctx.resources.displayMetrics
            ).toInt().coerceAtLeast(1)
            binding.cardApp.setCardBackgroundColor(ContextCompat.getColor(ctx, cardBg))

            binding.cardApp.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                if (pkg in selectedPackages) {
                    selectedPackages.remove(pkg)
                } else {
                    selectedPackages.add(pkg)
                }
                notifyItemChanged(pos)
                onSelectionChanged(getSelectedItems())
            }
        }
    }
}
