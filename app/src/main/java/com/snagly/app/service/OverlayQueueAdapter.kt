package com.snagly.app.service

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.snagly.app.R
import com.snagly.app.data.db.DownloadEntity
import com.snagly.app.domain.DownloadStatus
import java.util.Locale

class OverlayQueueAdapter(
    private val onPauseResume: (DownloadEntity) -> Unit,
    private val onCancel: (DownloadEntity) -> Unit
) : ListAdapter<DownloadEntity, OverlayQueueAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_overlay_download, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvTitle: TextView = itemView.findViewById(R.id.tvItemTitle)
        private val tvQuality: TextView = itemView.findViewById(R.id.tvItemQuality)
        private val pbProgress: ProgressBar = itemView.findViewById(R.id.pbItemProgress)
        private val tvStats: TextView = itemView.findViewById(R.id.tvItemStats)
        private val btnPauseResume: TextView = itemView.findViewById(R.id.btnItemPauseResume)
        private val btnCancel: TextView = itemView.findViewById(R.id.btnItemCancel)

        fun bind(item: DownloadEntity) {
            tvTitle.text = item.title
            tvQuality.text = if (item.trimStartSec != null && item.trimEndSec != null) {
                "${item.qualityLabel} · Trim"
            } else {
                item.qualityLabel
            }

            pbProgress.progress = item.progress.coerceIn(0, 100)
            pbProgress.isIndeterminate = item.status == DownloadStatus.QUEUED.name ||
                item.status == DownloadStatus.TRIMMING.name

            val speedText = formatSpeed(item.speedBps)
            val statusLine = when (item.status) {
                DownloadStatus.QUEUED.name -> "Queued..."
                DownloadStatus.DOWNLOADING.name -> if (item.speedBps > 0) "${item.progress}% · $speedText" else "Downloading ${item.progress}%..."
                DownloadStatus.PAUSED.name -> "Paused (${item.progress}%)"
                DownloadStatus.TRIMMING.name -> "Muxing / Saving clip..."
                DownloadStatus.COMPLETED.name -> "Saved to Movies/Snagly"
                DownloadStatus.FAILED.name -> item.errorMessage ?: "Failed"
                else -> "Cancelled"
            }
            tvStats.text = statusLine

            val isPaused = item.status == DownloadStatus.PAUSED.name || item.status == DownloadStatus.FAILED.name
            btnPauseResume.text = if (isPaused) "Resume" else "Pause"
            btnPauseResume.visibility = if (
                item.status == DownloadStatus.COMPLETED.name ||
                item.status == DownloadStatus.CANCELLED.name
            ) View.GONE else View.VISIBLE

            btnPauseResume.setOnClickListener { onPauseResume(item) }
            btnCancel.setOnClickListener { onCancel(item) }
        }
    }

    private fun formatSpeed(bps: Long): String {
        if (bps <= 0L) return "0 KB/s"
        val kbps = bps / 1024.0
        return if (kbps >= 1024.0) {
            String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
        } else {
            String.format(Locale.US, "%d KB/s", kbps.toInt())
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DownloadEntity>() {
        override fun areItemsTheSame(oldItem: DownloadEntity, newItem: DownloadEntity): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: DownloadEntity, newItem: DownloadEntity): Boolean =
            oldItem == newItem
    }
}
