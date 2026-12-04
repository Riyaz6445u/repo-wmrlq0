package com.example.ui.browser

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemFileEntryBinding
import com.example.model.FileEntry
import com.example.util.ExternalAppHelper
import com.example.util.FileCategory
import com.example.util.FormatUtils

class FileListAdapter(
    private val onEntryClick: (FileEntry) -> Unit,
    private val onEntryMoreClick: (FileEntry, View) -> Unit,
    private val onToggleSelect: ((FileEntry) -> Unit)? = null
) : ListAdapter<FileEntry, FileListAdapter.FileViewHolder>(DiffCallback) {

    companion object {
        private const val PAYLOAD_SELECTION = "payload_selection"
    }

    var isSelectionMode: Boolean = false
        private set

    var selectedIds: Set<String> = emptySet()
        private set

    private var searchBasePath: String? = null
    private var selectableBgResId: Int? = null

    fun setSearchBasePath(basePath: String?) {
        searchBasePath = basePath
    }

    fun updateSelectionState(selectionMode: Boolean, selected: Set<String>) {
        val changed = isSelectionMode != selectionMode || selectedIds != selected
        isSelectionMode = selectionMode
        selectedIds = selected
        if (changed && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        if (selectableBgResId == null) {
            val outValue = android.util.TypedValue()
            val resolved = parent.context.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                outValue,
                true
            )
            selectableBgResId = if (resolved) outValue.resourceId else 0
        }
        val binding = ItemFileEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return FileViewHolder(binding)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(
        holder: FileViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_SELECTION)) {
            holder.bindSelection(getItem(position))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class FileViewHolder(
        private val binding: ItemFileEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bindSelection(entry: FileEntry) {
            val ctx = binding.root.context
            val isSelected = isSelectionMode && (entry.id in selectedIds)
            binding.checkboxSelect.visibility = if (isSelectionMode) View.VISIBLE else View.GONE
            binding.checkboxSelect.isChecked = isSelected
            binding.btnEntryMore.visibility = if (isSelectionMode) View.GONE else View.VISIBLE

            if (isSelected) {
                binding.itemEntryRoot.setBackgroundColor(
                    ContextCompat.getColor(ctx, R.color.md_primary_container)
                )
            } else {
                val resId = selectableBgResId ?: 0
                if (resId != 0) {
                    binding.itemEntryRoot.setBackgroundResource(resId)
                } else {
                    binding.itemEntryRoot.background = null
                }
            }
        }

        fun bind(entry: FileEntry) {
            val ctx = binding.root.context
            binding.textEntryName.text = entry.name
            bindSelection(entry)

            val dateStr = FormatUtils.formatDate(entry.lastModifiedMillis)
            val relativeFolder = computeRelativeFolderHint(entry)
            if (entry.isDirectory) {
                val countStr = ctx.getString(R.string.count_items_format, entry.sizeBytes.toInt())
                binding.textEntryMeta.text = if (relativeFolder != null) {
                    "$countStr  •  $relativeFolder"
                } else {
                    "$countStr  •  $dateStr"
                }
                binding.textEntryExt.visibility = View.GONE
                binding.imageEntryIcon.setImageResource(R.drawable.ic_folder)
                binding.imageEntryIcon.setColorFilter(
                    ContextCompat.getColor(ctx, R.color.badge_folder)
                )
            } else {
                val sizeStr = FormatUtils.formatFileSize(entry.sizeBytes)
                binding.textEntryMeta.text = if (relativeFolder != null) {
                    "$sizeStr  •  $relativeFolder"
                } else {
                    "$sizeStr  •  $dateStr"
                }
                if (entry.extension.isNotEmpty()) {
                    binding.textEntryExt.visibility = View.VISIBLE
                    binding.textEntryExt.text = entry.extension.uppercase().take(6)
                } else {
                    binding.textEntryExt.visibility = View.GONE
                }

                val (iconRes, tintRes) = iconAndColorForEntry(entry)
                binding.imageEntryIcon.setImageResource(iconRes)
                binding.imageEntryIcon.setColorFilter(ContextCompat.getColor(ctx, tintRes))
            }

            binding.root.setOnClickListener {
                if (isSelectionMode) {
                    onToggleSelect?.invoke(entry)
                } else {
                    onEntryClick(entry)
                }
            }
            binding.root.setOnLongClickListener {
                if (isSelectionMode) {
                    onToggleSelect?.invoke(entry)
                } else {
                    onEntryMoreClick(entry, binding.btnEntryMore)
                }
                true
            }
            binding.btnEntryMore.setOnClickListener {
                onEntryMoreClick(entry, binding.btnEntryMore)
            }
        }

        private fun computeRelativeFolderHint(entry: FileEntry): String? {
            val base = searchBasePath ?: return null
            val path = entry.localPath ?: return null
            val parentPath = java.io.File(path).parent ?: return null
            if (parentPath == base) return null
            val rel = parentPath.removePrefix(base).trimStart(java.io.File.separatorChar)
            return rel.ifBlank { null }
        }

        private fun iconAndColorForEntry(entry: FileEntry): Pair<Int, Int> {
            return when (ExternalAppHelper.getFileCategory(entry)) {
                FileCategory.PDF -> R.drawable.ic_pdf to R.color.badge_unsaved
                FileCategory.AUDIO -> R.drawable.ic_audio to R.color.accent_recent
                FileCategory.IMAGE -> R.drawable.ic_image to R.color.badge_data
                FileCategory.VIDEO -> R.drawable.ic_video to R.color.badge_code
                FileCategory.APK, FileCategory.XAPK_BUNDLE -> R.drawable.ic_apk to R.color.badge_data
                FileCategory.ARCHIVE -> R.drawable.ic_archive to R.color.accent_favorite
                FileCategory.TEXT_OR_CODE -> when (entry.extension) {
                    "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx", "c", "cpp", "h", "cs", "go", "rs", "sh" ->
                        R.drawable.ic_file_code to R.color.badge_code
                    "json", "json5", "yaml", "yml", "toml", "ini", "conf", "properties", "sql", "env" ->
                        R.drawable.ic_file_code to R.color.badge_data
                    "xml", "html", "htm", "css", "scss", "svg" ->
                        R.drawable.ic_file_code to R.color.badge_web
                    else -> R.drawable.ic_file_text to R.color.badge_text
                }
                else -> R.drawable.ic_file_text to R.color.badge_text
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<FileEntry>() {
        override fun areItemsTheSame(oldItem: FileEntry, newItem: FileEntry): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: FileEntry, newItem: FileEntry): Boolean =
            oldItem == newItem
    }
}
