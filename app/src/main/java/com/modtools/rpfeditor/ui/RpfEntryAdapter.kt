package com.modtools.rpfeditor.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.modtools.rpfeditor.R
import com.modtools.rpfeditor.databinding.ItemRpfEntryBinding
import com.modtools.rpfeditor.rpf.RpfEntry
import java.util.Locale

class RpfEntryAdapter(
    private val onClick: (RpfEntry) -> Unit
) : RecyclerView.Adapter<RpfEntryAdapter.VH>() {

    private var items: List<RpfEntry> = emptyList()

    fun submitList(newItems: List<RpfEntry>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemRpfEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class VH(private val binding: ItemRpfEntryBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(entry: RpfEntry) {
            binding.tvName.text = entry.name

            when (entry) {
                is RpfEntry.Directory -> {
                    binding.ivIcon.setImageResource(R.drawable.ic_folder)
                    binding.tvMeta.text = "${entry.entriesCount} item"
                    binding.tvTag.visibility = View.GONE
                }
                is RpfEntry.BinaryFile -> {
                    val lower = entry.name.lowercase(Locale.ROOT)
                    when {
                        lower.endsWith(".rpf") -> binding.ivIcon.setImageResource(R.drawable.ic_file_archive)
                        lower.endsWith(".awc") || lower.endsWith(".wav") || lower.endsWith(".ogg") || lower.endsWith(".mp3") ->
                            binding.ivIcon.setImageResource(R.drawable.ic_file_audio)
                        else -> binding.ivIcon.setImageResource(R.drawable.ic_file_binary)
                    }
                    val sizeText = formatBytes(entry.uncompressedSize)
                    val mode = if (entry.isCompressed) "ZLIB (${formatBytes(entry.compressedSize.toLong())})" else "RAW"
                    binding.tvMeta.text = "$sizeText • $mode • offset 0x${entry.byteOffset.toString(16).uppercase()}"
                    binding.tvTag.visibility = if (lower.endsWith(".rpf")) View.VISIBLE else View.GONE
                    binding.tvTag.text = "NESTED"
                }
                is RpfEntry.ResourceFile -> {
                    binding.ivIcon.setImageResource(R.drawable.ic_file_binary)
                    val sizeText = if (entry.isExtendedSize) ">16 MB" else formatBytes(entry.fileSize.toLong())
                    binding.tvMeta.text = "RSC7 • $sizeText • offset 0x${entry.byteOffset.toString(16).uppercase()}"
                    binding.tvTag.visibility = View.VISIBLE
                    binding.tvTag.text = "RSC"
                }
            }

            binding.root.setOnClickListener { onClick(entry) }
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024) return String.format(Locale.US, "%.2f MB", mb)
            return String.format(Locale.US, "%.2f GB", mb / 1024.0)
        }
    }
}
