package com.czplayer.ui.browser

import android.graphics.Bitmap
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.czplayer.R
import com.czplayer.data.repository.FolderGroup
import com.czplayer.data.repository.VideoItem
import com.czplayer.databinding.ItemFolderBinding
import com.czplayer.databinding.ItemFolderGridBinding
import com.czplayer.databinding.ItemVideoBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

class FolderAdapter(
    private val onClick: (FolderGroup) -> Unit
) : ListAdapter<FolderGroup, RecyclerView.ViewHolder>(Diff) {

    var isGridMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    var highlightedFolderPath: String? = null
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    override fun getItemViewType(position: Int): Int = if (isGridMode) VIEW_GRID else VIEW_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_GRID) {
            GridHolder(ItemFolderGridBinding.inflate(inflater, parent, false))
        } else {
            ListHolder(ItemFolderBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = getItem(position)
        when (holder) {
            is ListHolder -> holder.bind(item)
            is GridHolder -> holder.bind(item)
        }
    }

    inner class ListHolder(private val binding: ItemFolderBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FolderGroup) {
            val ctx = binding.root.context
            val isHighlighted = item.folderPath == highlightedFolderPath
            binding.tvFolderName.text = item.folderName
            binding.tvFolderName.setTextColor(
                ContextCompat.getColor(ctx, if (isHighlighted) R.color.cz_primary else R.color.cz_text_primary)
            )
            val pbfCount = item.videos.count { it.hasPbf }
            binding.tvFolderMeta.text = if (pbfCount > 0) {
                "${item.videos.size} video • $pbfCount PBF"
            } else {
                "${item.videos.size} video"
            }
            binding.tvNewBadge.isVisible = item.newCount > 0
            binding.tvNewBadge.text = item.newCount.toString()
            binding.root.setOnClickListener { onClick(item) }
        }
    }

    inner class GridHolder(private val binding: ItemFolderGridBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FolderGroup) {
            val ctx = binding.root.context
            val isHighlighted = item.folderPath == highlightedFolderPath
            binding.tvFolderName.text = item.folderName
            binding.tvFolderName.setTextColor(
                ContextCompat.getColor(ctx, if (isHighlighted) R.color.cz_primary else R.color.cz_text_primary)
            )
            binding.tvFolderMeta.text = "${item.videos.size} video"
            binding.tvNewBadge.isVisible = item.newCount > 0
            binding.tvNewBadge.text = item.newCount.toString()
            binding.root.setOnClickListener { onClick(item) }
        }
    }

    private object Diff : DiffUtil.ItemCallback<FolderGroup>() {
        override fun areItemsTheSame(oldItem: FolderGroup, newItem: FolderGroup): Boolean =
            oldItem.folderPath == newItem.folderPath

        override fun areContentsTheSame(oldItem: FolderGroup, newItem: FolderGroup): Boolean =
            oldItem == newItem
    }

    companion object {
        private const val VIEW_LIST = 0
        private const val VIEW_GRID = 1
    }
}

class VideoAdapter(
    private val scope: CoroutineScope,
    private val thumbnailLoader: suspend (VideoItem) -> Bitmap?,
    private val onClick: (VideoItem) -> Unit
) : ListAdapter<VideoItem, VideoAdapter.Holder>(Diff) {

    var highlightedVideoUri: String? = null
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: Holder) {
        holder.cancelThumb()
        super.onViewRecycled(holder)
    }

    inner class Holder(private val binding: ItemVideoBinding) : RecyclerView.ViewHolder(binding.root) {
        private var thumbJob: Job? = null
        private var boundUri: android.net.Uri? = null

        fun cancelThumb() {
            thumbJob?.cancel()
            thumbJob = null
        }

        fun bind(item: VideoItem) {
            cancelThumb()
            boundUri = item.uri
            val ctx = binding.root.context
            val isHighlighted = item.uri.toString() == highlightedVideoUri
            binding.tvTitle.text = item.displayName
            binding.tvTitle.setTextColor(
                ContextCompat.getColor(ctx, if (isHighlighted) R.color.cz_primary else R.color.cz_text_primary)
            )
            val sizeText = Formatter.formatShortFileSize(ctx, item.sizeBytes)
            binding.tvTechMeta.text = "${item.resolutionLabel} • $sizeText"
            binding.tvDuration.text = formatDuration(item.durationMs)
            binding.tvBadgeNew.isVisible = item.isNew
            binding.tvBadgePbf.isVisible = item.hasPbf
            binding.tvBadgeSub.isVisible = item.externalSubtitles.isNotEmpty()

            val fraction = item.progressFraction
            binding.progressResume.isVisible = fraction > 0.01f
            binding.progressResume.progress = (fraction * 1000).toInt()

            binding.ivThumb.setImageResource(R.drawable.ic_video)
            val targetUri = item.uri
            thumbJob = scope.launch {
                val bmp = thumbnailLoader(item)
                if (bmp != null && boundUri == targetUri) {
                    binding.ivThumb.setImageBitmap(bmp)
                }
            }
            binding.root.setOnClickListener { onClick(item) }
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private object Diff : DiffUtil.ItemCallback<VideoItem>() {
        override fun areItemsTheSame(oldItem: VideoItem, newItem: VideoItem): Boolean =
            oldItem.uri == newItem.uri

        override fun areContentsTheSame(oldItem: VideoItem, newItem: VideoItem): Boolean =
            oldItem == newItem
    }
}
