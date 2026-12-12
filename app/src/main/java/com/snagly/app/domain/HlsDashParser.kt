package com.snagly.app.domain

import java.net.URI

/**
 * Parses HLS (.m3u8) and DASH (.mpd) manifests for playable resolutions and checks
 * for non-AES-128 / Widevine / PlayReady / FairPlay DRM encryption.
 */
object HlsDashParser {

    class DrmProtectedException(message: String) : Exception(message)

    private val drmKeyRegex = Regex(
        """#EXT-X-(?:SESSION-)?KEY:([^\r\n]+)""",
        RegexOption.IGNORE_CASE
    )
    private val dashDrmRegex = Regex(
        """<ContentProtection[^>]*?(?:widevine|playready|fairplay|edef8ba9|9a04f079)[^>]*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val streamInfRegex = Regex("""#EXT-X-STREAM-INF:([^\r\n]+)""")
    private val resolutionAttrRegex = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
    private val bandwidthAttrRegex = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
    private val extInfRegex = Regex("""#EXTINF:([\d.]+)""")

    fun assertNoDrmInHls(playlist: String) {
        for (match in drmKeyRegex.findAll(playlist)) {
            val attrs = match.groupValues[1]
            val method = Regex("""METHOD=([^,\s]+)""", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1)?.uppercase() ?: "NONE"
            val keyFormat = Regex("""KEYFORMAT="([^"]+)"""", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1)?.lowercase() ?: "identity"

            if (method != "NONE" && method != "AES-128") {
                throw DrmProtectedException("Encrypted HLS stream ($method) is DRM-protected and blocked.")
            }
            if (keyFormat != "identity") {
                throw DrmProtectedException("DRM key format ($keyFormat) is not supported.")
            }
        }
    }

    fun parseHlsMasterOrMedia(
        manifestUrl: String,
        body: String,
        titleHint: String
    ): FetchedVideoInfo {
        assertNoDrmInHls(body)

        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val options = mutableListOf<VideoQualityOption>()
        var index = 0

        if (body.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            while (index < lines.size) {
                val line = lines[index]
                val match = streamInfRegex.find(line)
                if (match != null && index + 1 < lines.size) {
                    val attrs = match.groupValues[1]
                    var nextIdx = index + 1
                    while (nextIdx < lines.size && lines[nextIdx].startsWith("#")) {
                        nextIdx++
                    }
                    if (nextIdx < lines.size) {
                        val variantUrl = resolveRelative(manifestUrl, lines[nextIdx])
                        val resMatch = resolutionAttrRegex.find(attrs)
                        val height = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 720
                        val bw = bandwidthAttrRegex.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        val label = snapHeightLabel(height)
                        options.add(
                            VideoQualityOption(
                                id = "hls_${height}_$nextIdx",
                                label = label,
                                height = height,
                                streamUrl = variantUrl,
                                kind = MediaStreamKind.HLS,
                                bitrateBps = bw
                            )
                        )
                    }
                    index = nextIdx
                }
                index++
            }
        }

        val durationSec = extInfRegex.findAll(body)
            .sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
            .toLong()

        val sorted = options
            .distinctBy { it.height }
            .sortedByDescending { it.height }
            .ifEmpty {
                listOf(
                    VideoQualityOption(
                        id = "hls_auto",
                        label = "Auto HD",
                        height = 720,
                        streamUrl = manifestUrl,
                        kind = MediaStreamKind.HLS
                    )
                )
            }
            .toMutableList()

        sorted.add(
            VideoQualityOption(
                id = "hls_audio",
                label = "Audio",
                height = 0,
                streamUrl = sorted.first().streamUrl,
                kind = MediaStreamKind.AUDIO,
                isAudioOnly = true
            )
        )

        return FetchedVideoInfo(
            pageUrl = manifestUrl,
            title = titleHint,
            thumbnailUrl = null,
            durationSec = durationSec,
            qualities = sorted,
            isLive = body.contains("#EXT-X-PLAYLIST-TYPE:EVENT", true).not() &&
                !body.contains("#EXT-X-ENDLIST", true) &&
                !body.contains("#EXT-X-STREAM-INF", true)
        )
    }

    fun parseDashMpd(
        mpdUrl: String,
        xml: String,
        titleHint: String
    ): FetchedVideoInfo {
        if (dashDrmRegex.containsMatchIn(xml)) {
            throw DrmProtectedException("DASH stream uses Widevine/PlayReady DRM protection and is blocked.")
        }

        val repRegex = Regex("""<Representation\b([^>]*)>""", RegexOption.IGNORE_CASE)
        val widthHeightRegex = Regex("""height="(\d+)"""")
        val bandwidthRegex = Regex("""bandwidth="(\d+)"""")
        val mimeRegex = Regex("""mimeType="([^"]+)"""")

        val options = mutableListOf<VideoQualityOption>()
        repRegex.findAll(xml).forEachIndexed { idx, match ->
            val attrs = match.groupValues[1]
            val mime = mimeRegex.find(attrs)?.groupValues?.get(1).orEmpty()
            val bw = bandwidthRegex.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val height = widthHeightRegex.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (!mime.startsWith("audio/", ignoreCase = true) && height > 0) {
                options.add(
                    VideoQualityOption(
                        id = "dash_${height}_$idx",
                        label = snapHeightLabel(height),
                        height = height,
                        streamUrl = mpdUrl,
                        kind = MediaStreamKind.DASH,
                        bitrateBps = bw
                    )
                )
            }
        }

        val sorted = options
            .distinctBy { it.height }
            .sortedByDescending { it.height }
            .ifEmpty {
                listOf(
                    VideoQualityOption(
                        id = "dash_default",
                        label = "720p",
                        height = 720,
                        streamUrl = mpdUrl,
                        kind = MediaStreamKind.DASH
                    )
                )
            }
            .toMutableList()

        sorted.add(
            VideoQualityOption(
                id = "dash_audio",
                label = "Audio",
                height = 0,
                streamUrl = mpdUrl,
                kind = MediaStreamKind.AUDIO,
                isAudioOnly = true
            )
        )

        return FetchedVideoInfo(
            pageUrl = mpdUrl,
            title = titleHint,
            thumbnailUrl = null,
            durationSec = parseIso8601Duration(xml),
            qualities = sorted
        )
    }

    private fun parseIso8601Duration(xml: String): Long {
        val m = Regex("""mediaPresentationDuration="P(?:\d+D)?T(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?"""")
            .find(xml) ?: return 0L
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val s = m.groupValues[3].toDoubleOrNull()?.toLong() ?: 0L
        return h * 3600 + min * 60 + s
    }

    private fun snapHeightLabel(h: Int): String = when {
        h >= 2050 -> "4K"
        h >= 1370 -> "1440p"
        h >= 1020 -> "1080p"
        h >= 680 -> "720p"
        h >= 450 -> "480p"
        h >= 340 -> "360p"
        else -> "${h}p"
    }

    fun resolveRelative(base: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        return runCatching { URI(base).resolve(ref).toString() }.getOrDefault(ref)
    }
}
