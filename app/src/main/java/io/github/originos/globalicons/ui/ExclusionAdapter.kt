package io.github.originos.globalicons.ui

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.originos.globalicons.R
import io.github.originos.globalicons.databinding.ItemExclusionAppBinding

class ExclusionAdapter(
    private val onToggleExcluded: (AppItem, Boolean) -> Unit
) : ListAdapter<ExclusionAdapter.AppItem, ExclusionAdapter.ViewHolder>(DIFF_CALLBACK) {

    data class AppItem(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
        val isSystemApp: Boolean,
        val isExcluded: Boolean
    )

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemExclusionAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding, onToggleExcluded)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ViewHolder(
        private val binding: ItemExclusionAppBinding,
        private val onToggleExcluded: (AppItem, Boolean) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: AppItem) {
            val ctx = binding.root.context
            binding.ivAppIcon.setImageDrawable(item.icon)
            binding.tvAppLabel.text = item.label
            binding.tvPackageName.text = item.packageName

            if (item.isSystemApp) {
                binding.tvAppBadge.setText(R.string.exclusion_badge_system)
                binding.tvAppBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.og_badge_system_bg))
                binding.tvAppBadge.setTextColor(
                    ContextCompat.getColor(ctx, R.color.og_badge_system_fg)
                )
            } else {
                binding.tvAppBadge.setText(R.string.exclusion_badge_third_party)
                binding.tvAppBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.og_badge_3p_bg))
                binding.tvAppBadge.setTextColor(
                    ContextCompat.getColor(ctx, R.color.og_badge_3p_fg)
                )
            }

            binding.switchExcluded.setOnCheckedChangeListener(null)
            binding.switchExcluded.isChecked = item.isExcluded
            binding.switchExcluded.setOnCheckedChangeListener { _, isChecked ->
                onToggleExcluded(item, isChecked)
            }

            binding.root.setOnClickListener {
                binding.switchExcluded.toggle()
            }
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<AppItem>() {
            override fun areItemsTheSame(oldItem: AppItem, newItem: AppItem): Boolean =
                oldItem.packageName == newItem.packageName

            override fun areContentsTheSame(oldItem: AppItem, newItem: AppItem): Boolean =
                oldItem.packageName == newItem.packageName &&
                    oldItem.label == newItem.label &&
                    oldItem.isSystemApp == newItem.isSystemApp &&
                    oldItem.isExcluded == newItem.isExcluded
        }
    }
}
