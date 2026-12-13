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
    val isLive: Boolean = false,
    val alternatives: List<FetchedVideoInfo> = emptyList(),
    val matchedPlayer: Boolean = false,
    val tag: String? = null
)

/**
 * Snapshot of one <video> element as seen by the page (from any frame).
 * This is the ground truth for "which video is actually being watched":
 * its real duration, real decoded height, whether it is playing and whether it sits inside an ad container.
 */
data class PlayerState(
    val key: String,
    val url: String? = null,
    val frameUrl: String? = null,
    val durationSec: Long = 0L,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val areaPct: Int = 0,
    val playing: Boolean = false,
    val playedSec: Double = 0.0,
    val inAd: Boolean = false,
    val previewLike: Boolean = false,
    val isBlob: Boolean = false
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
