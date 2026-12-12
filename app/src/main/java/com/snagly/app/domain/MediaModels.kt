package com.snagly.app.domain

enum class MediaStreamKind {
    MP4,
    HLS,
    DASH,
    AUDIO
}

data class VideoQualityOption(
    val id: String,
    val label: String,
    val height: Int,
    val streamUrl: String,
    val kind: MediaStreamKind,
    val estimatedBytes: Long = 0L,
    val bitrateBps: Long = 0L,
    val isAudioOnly: Boolean = false,
    val referer: String? = null,
    val origin: String? = null,
    val userAgent: String? = null,
    val cookies: String? = null,
    val audioUrl: String? = null,
    val codecLabel: String? = null
)

data class TrimRange(
    val startSec: Long,
    val endSec: Long
) {
    val durationSec: Long get() = (endSec - startSec).coerceAtLeast(1L)
}

data class FetchedVideoInfo(
    val pageUrl: String,
    val title: String,
    val thumbnailUrl: String?,
    val durationSec: Long,
    val qualities: List<VideoQualityOption>,
    val isLive: Boolean = false
)

enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    TRIMMING,
    COMPLETED,
    FAILED,
    CANCELLED
}
