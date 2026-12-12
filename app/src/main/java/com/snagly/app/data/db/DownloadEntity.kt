package com.snagly.app.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.snagly.app.domain.DownloadStatus
import com.snagly.app.domain.MediaStreamKind

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val id: String,
    val title: String,
    val sourceUrl: String,
    val streamUrl: String,
    val thumbnailUrl: String?,
    val qualityLabel: String,
    val streamKind: String = MediaStreamKind.MP4.name,
    val status: String = DownloadStatus.QUEUED.name,
    val progress: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Long = 0L,
    val trimStartSec: Long? = null,
    val trimEndSec: Long? = null,
    val outputUri: String? = null,
    val errorMessage: String? = null,
    val referer: String? = null,
    val origin: String? = null,
    val userAgent: String? = null,
    val cookies: String? = null,
    val audioUrl: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)
