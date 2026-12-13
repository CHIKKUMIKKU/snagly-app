package com.snagly.app.domain

import java.net.URI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full Kotlin port of Snagly extension's PPHLS & DASH parsers:
 * - Parses HLS master playlists (#EXT-X-STREAM-INF + #EXT-X-MEDIA TYPE=AUDIO)
 * - Parses HLS media playlists (segments, #EXT-X-KEY AES-128, #EXT-X-MAP init, #EXT-X-BYTERANGE, ad-break stripping)
 * - Parses DASH MPD (video & audio AdaptationSets, SegmentBase, SegmentTemplate/$Number$/$Time$/SegmentTimeline)
 */
object HlsDashParser {

    class DrmProtectedException(message: String) : Exception(message)

    data class HlsSegmentSpec(
        val url: String,
        val durationSec: Double,
        val seq: Long,
        val byteRangeStart: Long? = null,
        val byteRangeEnd: Long? = null,
        val mapUrl: String? = null,
        val mapRangeStart: Long? = null,
        val mapRangeEnd: Long? = null,
        val aesKeyUri: String? = null,
        val aesIvHex: String? = null,
        val discontinuity: Int = 0,
        val isCueAd: Boolean = false
    )

    data class HlsMediaPlan(
        val segments: List<HlsSegmentSpec>,
        val isLive: Boolean,
        val hasAes128: Boolean,
        val totalDurationSec: Long
    )

    data class DashMediaPlan(
        val videoInitUrl: String?,
        val videoInitRange: String?,
        val videoSegments: List<DashSegmentSpec>,
        val audioInitUrl: String?,
        val audioInitRange: String?,
        val audioSegments: List<DashSegmentSpec>,
        val isLive: Boolean
    )

    data class DashSegmentSpec(
        val url: String,
        val range: String? = null
    )

    private val attrRegex = Regex("""([A-Za-z0-9-]+)=("([^"]*)"|[^,]*)""")
    private val drmKeyRegex = Regex("""#EXT-X-(?:SESSION-)?KEY:([^\r\n]+)""", RegexOption.IGNORE_CASE)
    private val dashDrmRegex = Regex(
        """<ContentProtection[^>]*?(?:widevine|playready|fairplay|edef8ba9|9a04f079)[^>]*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val extInfRegex = Regex("""#EXTINF:([\d.]+)""")

    private fun parseAttrs(raw: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (m in attrRegex.findAll(raw)) {
            val k = m.groupValues[1].uppercase()
            val v = if (m.groupValues[3].isNotEmpty() || m.groupValues[2].startsWith("\"")) {
                m.groupValues[3]
            } else {
                m.groupValues[2]
            }
            map[k] = v.trim()
        }
        return map
    }

    fun isHlsMaster(body: String): Boolean =
        body.contains("#EXT-X-STREAM-INF", ignoreCase = true)

    fun assertNoDrmInHls(playlist: String) {
        for (match in drmKeyRegex.findAll(playlist)) {
            val attrs = parseAttrs(match.groupValues[1])
            val method = (attrs["METHOD"] ?: "NONE").uppercase()
            val keyFormat = (attrs["KEYFORMAT"] ?: "identity").lowercase()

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
        titleHint: String,
        referer: String? = null,
        origin: String? = null,
        userAgent: String? = null,
        cookies: String? = null,
        hintHeight: Int = 0
    ): FetchedVideoInfo {
        assertNoDrmInHls(body)

        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val audioGroups = mutableMapOf<String, MutableList<Pair<Boolean, String>>>()

        // Pass 1: collect #EXT-X-MEDIA TYPE=AUDIO entries
        for (line in lines) {
            if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) {
                val attrs = parseAttrs(line.substringAfter(':'))
                if (attrs["TYPE"].equals("AUDIO", ignoreCase = true)) {
                    val uri = attrs["URI"]
                    val groupId = attrs["GROUP-ID"].orEmpty()
                    if (!uri.isNullOrBlank() && groupId.isNotBlank()) {
                        val absAudio = resolveRelative(manifestUrl, uri)
                        val isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true)
                        audioGroups.getOrPut(groupId) { mutableListOf() }.add(isDefault to absAudio)
                    }
                }
            }
        }

        val options = mutableListOf<VideoQualityOption>()
        var index = 0
        if (isHlsMaster(body)) {
            while (index < lines.size) {
                val line = lines[index]
                if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                    val attrs = parseAttrs(line.substringAfter(':'))
                    var nextIdx = index + 1
                    while (nextIdx < lines.size && lines[nextIdx].startsWith("#")) {
                        nextIdx++
                    }
                    if (nextIdx < lines.size) {
                        val variantUrl = resolveRelative(manifestUrl, lines[nextIdx])
                        val res = attrs["RESOLUTION"].orEmpty()
                        val dims = res.lowercase().split('x').mapNotNull { it.toIntOrNull() }
                        val bw = (attrs["AVERAGE-BANDWIDTH"] ?: attrs["BANDWIDTH"])?.toLongOrNull() ?: 0L
                        val rawHeight = when {
                            dims.size == 2 -> max(min(dims[0], dims[1]), (max(dims[0], dims[1]) * 9f / 16f).roundToInt())
                            dims.size == 1 -> dims[0]
                            else -> Mp4BoxProbe.inferResFromText(variantUrl).takeIf { it > 0 }
                                ?: Mp4BoxProbe.tierFromBandwidth(bw)
                        }
                        val height = Mp4BoxProbe.snapTier(if (rawHeight > 0) rawHeight else 720)
                        val codecs = formatCodec(attrs["CODECS"])
                        val audioGroupId = attrs["AUDIO"]
                        val matchedAudioUrl = audioGroupId?.let { grp ->
                            val list = audioGroups[grp].orEmpty()
                            (list.firstOrNull { it.first } ?: list.firstOrNull())?.second
                        }

                        options.add(
                            VideoQualityOption(
                                id = "hls_${height}_$nextIdx",
                                label = Mp4BoxProbe.labelForHeight(height),
                                height = height,
                                streamUrl = variantUrl,
                                kind = MediaStreamKind.HLS,
                                bitrateBps = bw,
                                referer = referer,
                                origin = origin,
                                userAgent = userAgent,
                                cookies = cookies,
                                audioUrl = matchedAudioUrl,
                                codecLabel = codecs.ifBlank { null }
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
            .sortedWith(compareByDescending<VideoQualityOption> { it.height }.thenByDescending { it.bitrateBps })
            .distinctBy { it.height }
            .ifEmpty {
                val inferred = if (hintHeight > 0) {
                    Mp4BoxProbe.snapTier(hintHeight)
                } else {
                    Mp4BoxProbe.snapTier(Mp4BoxProbe.inferResFromText(manifestUrl)).let { if (it > 0) it else 720 }
                }
                listOf(
                    VideoQualityOption(
                        id = "hls_auto",
                        label = Mp4BoxProbe.labelForHeight(inferred),
                        height = inferred,
                        streamUrl = manifestUrl,
                        kind = MediaStreamKind.HLS,
                        referer = referer,
                        origin = origin,
                        userAgent = userAgent,
                        cookies = cookies,
                        audioUrl = audioGroups.values.flatten().firstOrNull()?.second
                    )
                )
            }
            .toMutableList()

        val bestForAudio = sorted.first()
        sorted.add(
            VideoQualityOption(
                id = "hls_audio",
                label = "Audio",
                height = 0,
                streamUrl = bestForAudio.audioUrl ?: bestForAudio.streamUrl,
                kind = MediaStreamKind.AUDIO,
                isAudioOnly = true,
                referer = referer,
                origin = origin,
                userAgent = userAgent,
                cookies = cookies
            )
        )

        val isLive = !isHlsMaster(body) &&
            !body.contains("#EXT-X-ENDLIST", ignoreCase = true) &&
            extInfRegex.containsMatchIn(body)

        return FetchedVideoInfo(
            pageUrl = manifestUrl,
            title = titleHint,
            thumbnailUrl = null,
            durationSec = durationSec,
            qualities = sorted,
            isLive = isLive
        )
    }

    fun parseHlsMediaPlaylist(playlistUrl: String, body: String, stripAds: Boolean = true): HlsMediaPlan {
        assertNoDrmInHls(body)

        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var seq = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        var currentKeyUri: String? = null
        var currentIvHex: String? = null
        var currentMapUrl: String? = null
        var currentMapStart: Long? = null
        var currentMapEnd: Long? = null
        var nextSegDuration = 0.0
        var discontinuity = 0
        var cueAd = false
        var cueAdRemSec = 0.0
        var pendingRangeLen: Long? = null
        var pendingRangeOff: Long? = null
        var byteCursor = 0L
        var endList = false
        var hasAes128 = false

        val rawSegments = mutableListOf<HlsSegmentSpec>()

        for (line in lines) {
            if (line.startsWith("#")) {
                when {
                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        nextSegDuration = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                    }
                    line.equals("#EXT-X-ENDLIST", ignoreCase = true) -> {
                        endList = true
                    }
                    line.startsWith("#EXT-X-DISCONTINUITY", ignoreCase = true) &&
                        !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE", ignoreCase = true) -> {
                        discontinuity++
                    }
                    line.startsWith("#EXT-X-CUE-OUT", ignoreCase = true) -> {
                        cueAd = true
                        cueAdRemSec = Regex(""":(\d+(?:\.\d+)?)""").find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                    }
                    line.startsWith("#EXT-X-CUE-IN", ignoreCase = true) -> {
                        cueAd = false
                        cueAdRemSec = 0.0
                    }
                    line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                        val attrs = parseAttrs(line.substringAfter(':'))
                        val method = (attrs["METHOD"] ?: "NONE").uppercase()
                        if (method == "NONE") {
                            currentKeyUri = null
                            currentIvHex = null
                        } else if (method == "AES-128") {
                            val uri = attrs["URI"]
                            if (!uri.isNullOrBlank()) {
                                currentKeyUri = resolveRelative(playlistUrl, uri)
                                currentIvHex = attrs["IV"]?.removePrefix("0x")?.removePrefix("0X")
                                hasAes128 = true
                            }
                        }
                    }
                    line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                        val attrs = parseAttrs(line.substringAfter(':'))
                        val uri = attrs["URI"]
                        if (!uri.isNullOrBlank()) {
                            currentMapUrl = resolveRelative(playlistUrl, uri)
                            val br = attrs["BYTERANGE"]?.split("@")
                            if (br != null && br.isNotEmpty()) {
                                val len = br[0].toLongOrNull() ?: 0L
                                val off = br.getOrNull(1)?.toLongOrNull() ?: 0L
                                if (len > 0L) {
                                    currentMapStart = off
                                    currentMapEnd = off + len - 1L
                                }
                            }
                        }
                    }
                    line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                        val parts = line.substringAfter(':').split("@")
                        pendingRangeLen = parts.getOrNull(0)?.toLongOrNull()
                        pendingRangeOff = parts.getOrNull(1)?.toLongOrNull()
                    }
                }
            } else {
                val segUrl = resolveRelative(playlistUrl, line)
                var rangeStart: Long? = null
                var rangeEnd: Long? = null
                if (pendingRangeLen != null && pendingRangeLen!! > 0L) {
                    val start = pendingRangeOff ?: byteCursor
                    rangeStart = start
                    rangeEnd = start + pendingRangeLen!! - 1L
                    byteCursor = start + pendingRangeLen!!
                    pendingRangeLen = null
                    pendingRangeOff = null
                }

                val isAd = cueAd || cueAdRemSec > 0.1 || BlockedSites.isAdOrPreviewUrl(segUrl)
                if (cueAdRemSec > 0.0) {
                    cueAdRemSec = max(0.0, cueAdRemSec - nextSegDuration)
                    if (cueAdRemSec <= 0.1) cueAd = false
                }

                rawSegments.add(
                    HlsSegmentSpec(
                        url = segUrl,
                        durationSec = nextSegDuration,
                        seq = seq++,
                        byteRangeStart = rangeStart,
                        byteRangeEnd = rangeEnd,
                        mapUrl = currentMapUrl,
                        mapRangeStart = currentMapStart,
                        mapRangeEnd = currentMapEnd,
                        aesKeyUri = currentKeyUri,
                        aesIvHex = currentIvHex,
                        discontinuity = discontinuity,
                        isCueAd = isAd
                    )
                )
                nextSegDuration = 0.0
            }
        }

        val cleanSegments = if (stripAds && rawSegments.isNotEmpty()) {
            val afterCue = rawSegments.filter { !it.isCueAd }
            val baseList = afterCue.ifEmpty { rawSegments }
            stripStitchedAdClusters(baseList)
        } else {
            rawSegments
        }

        val totalDur = cleanSegments.sumOf { it.durationSec }.toLong()
        return HlsMediaPlan(
            segments = cleanSegments,
            isLive = !endList && cleanSegments.isNotEmpty(),
            hasAes128 = hasAes128,
            totalDurationSec = totalDur
        )
    }

    private data class AdCluster(
        val discontinuity: Int,
        val rootHost: String,
        val segments: MutableList<HlsSegmentSpec>,
        var durationSec: Double
    )

    private fun stripStitchedAdClusters(segments: List<HlsSegmentSpec>): List<HlsSegmentSpec> {
        if (segments.size < 4) return segments
        val totalDur = segments.sumOf { it.durationSec }
        if (totalDur <= 0.0) return segments

        val clusters = mutableListOf<AdCluster>()
        for (seg in segments) {
            val host = runCatching { BlockedSites.rootHost(URI(seg.url).host) }.getOrDefault("")
            val prev = clusters.lastOrNull()
            if (prev != null && prev.discontinuity == seg.discontinuity && prev.rootHost == host) {
                prev.segments.add(seg)
                prev.durationSec += seg.durationSec
            } else {
                clusters.add(
                    AdCluster(
                        discontinuity = seg.discontinuity,
                        rootHost = host,
                        segments = mutableListOf(seg),
                        durationSec = seg.durationSec
                    )
                )
            }
        }

        if (clusters.size < 2) return segments
        val mainCluster = clusters.maxByOrNull { it.durationSec } ?: return segments
        if (mainCluster.durationSec < 60.0) return segments

        val kept = mutableListOf<HlsSegmentSpec>()
        for (cluster in clusters) {
            val isSamePrimaryCluster = cluster === mainCluster
            val hasDiscontinuityOrForeignHost =
                cluster.discontinuity != mainCluster.discontinuity ||
                    (cluster.rootHost.isNotEmpty() && cluster.rootHost != mainCluster.rootHost)

            val isShortAdBreak = !isSamePrimaryCluster && hasDiscontinuityOrForeignHost && (
                (cluster.durationSec <= 120.0 && cluster.durationSec < mainCluster.durationSec * 0.45) ||
                    (cluster.rootHost.isNotEmpty() && cluster.rootHost != mainCluster.rootHost && cluster.durationSec <= 180.0)
                )

            if (!isShortAdBreak) {
                kept.addAll(cluster.segments)
            }
        }

        val keptDur = kept.sumOf { it.durationSec }
        return if (kept.isNotEmpty() && keptDur >= totalDur * 0.15) kept else segments
    }

    fun parseDashMpd(
        mpdUrl: String,
        xml: String,
        titleHint: String,
        referer: String? = null,
        origin: String? = null,
        userAgent: String? = null,
        cookies: String? = null
    ): FetchedVideoInfo {
        if (dashDrmRegex.containsMatchIn(xml)) {
            throw DrmProtectedException("DASH stream uses Widevine/PlayReady DRM protection and is blocked.")
        }

        val repRegex = Regex("""<Representation\b([^>]*)>""", RegexOption.IGNORE_CASE)
        val heightRegex = Regex("""height="(\d+)"""")
        val bandwidthRegex = Regex("""bandwidth="(\d+)"""")
        val mimeRegex = Regex("""mimeType="([^"]+)"""")
        val codecsRegex = Regex("""codecs="([^"]+)"""")

        val options = mutableListOf<VideoQualityOption>()
        repRegex.findAll(xml).forEachIndexed { idx, match ->
            val attrs = match.groupValues[1]
            val mime = mimeRegex.find(attrs)?.groupValues?.get(1).orEmpty()
            val bw = bandwidthRegex.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val height = heightRegex.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val codecs = formatCodec(codecsRegex.find(attrs)?.groupValues?.get(1))
            if (!mime.startsWith("audio/", ignoreCase = true) && height > 0) {
                val snapped = Mp4BoxProbe.snapTier(height)
                options.add(
                    VideoQualityOption(
                        id = "dash_${snapped}_$idx",
                        label = Mp4BoxProbe.labelForHeight(snapped),
                        height = snapped,
                        streamUrl = mpdUrl,
                        kind = MediaStreamKind.DASH,
                        bitrateBps = bw,
                        referer = referer,
                        origin = origin,
                        userAgent = userAgent,
                        cookies = cookies,
                        codecLabel = codecs.ifBlank { null }
                    )
                )
            }
        }

        val sorted = options
            .sortedWith(compareByDescending<VideoQualityOption> { it.height }.thenByDescending { it.bitrateBps })
            .distinctBy { it.height }
            .ifEmpty {
                listOf(
                    VideoQualityOption(
                        id = "dash_default",
                        label = "720p",
                        height = 720,
                        streamUrl = mpdUrl,
                        kind = MediaStreamKind.DASH,
                        referer = referer,
                        origin = origin,
                        userAgent = userAgent,
                        cookies = cookies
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
                isAudioOnly = true,
                referer = referer,
                origin = origin,
                userAgent = userAgent,
                cookies = cookies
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

    /**
     * Extracts downloadable DASH segments for the chosen height (video + audio) so DownloadWorker
     * downloads real DASH segments instead of saving the MPD XML text.
     */
    fun extractDashPlan(mpdUrl: String, xml: String, desiredHeight: Int): DashMediaPlan {
        if (dashDrmRegex.containsMatchIn(xml)) {
            throw DrmProtectedException("DASH stream uses Widevine/PlayReady DRM protection and is blocked.")
        }

        val isLive = xml.contains("""type="dynamic"""", ignoreCase = true)
        val totalDurSec = parseIso8601Duration(xml).coerceAtLeast(1L)
        val mpdBase = Regex("""<MPD\b[^>]*>[\s\S]*?<BaseURL>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1)?.trim()
            ?.let { resolveRelative(mpdUrl, it) } ?: mpdUrl

        val adaptationSets = Regex("""<AdaptationSet\b([^>]*)>([\s\S]*?)</AdaptationSet>""", RegexOption.IGNORE_CASE)
            .findAll(xml).toList()

        var bestVideoRep: Pair<Int, DashTrackSegments>? = null
        var bestAudioRep: DashTrackSegments? = null

        for (aset in adaptationSets) {
            val asetAttrs = aset.groupValues[1]
            val asetBody = aset.groupValues[2]
            val asetMime = Regex("""mimeType="([^"]+)"""").find(asetAttrs)?.groupValues?.get(1).orEmpty()
            val contentType = Regex("""contentType="([^"]+)"""").find(asetAttrs)?.groupValues?.get(1).orEmpty()
            val asetBase = Regex("""^\s*(?:<[^>]+>\s*)*<BaseURL>([^<]+)</BaseURL>""")
                .find(asetBody)?.groupValues?.get(1)?.trim()
                ?.let { resolveRelative(mpdBase, it) } ?: mpdBase
            val asetTemplate = extractSegmentTemplate(asetBody)

            val reps = Regex("""<Representation\b([^>]*)>([\s\S]*?)</Representation>""", RegexOption.IGNORE_CASE)
                .findAll(asetBody).toList()

            for (rep in reps) {
                val rAttrs = rep.groupValues[1]
                val rBody = rep.groupValues[2]
                val rMime = Regex("""mimeType="([^"]+)"""").find(rAttrs)?.groupValues?.get(1) ?: asetMime
                val isAudio = rMime.startsWith("audio/", true) || contentType.equals("audio", true)
                val repId = Regex("""id="([^"]+)"""").find(rAttrs)?.groupValues?.get(1).orEmpty()
                val bw = Regex("""bandwidth="(\d+)"""").find(rAttrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val h = Regex("""height="(\d+)"""").find(rAttrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val repBase = Regex("""<BaseURL>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
                    .find(rBody)?.groupValues?.get(1)?.trim()
                    ?.let { resolveRelative(asetBase, it) } ?: asetBase

                val segs = buildDashTrackSegments(
                    repBase = repBase,
                    repBody = rBody,
                    fallbackTemplate = asetTemplate,
                    repId = repId,
                    bandwidth = bw,
                    totalDurationSec = totalDurSec
                ) ?: continue

                if (isAudio) {
                    if (bestAudioRep == null) bestAudioRep = segs
                } else {
                    val snapped = Mp4BoxProbe.snapTier(h)
                    val scoreDiff = kotlin.math.abs(snapped - desiredHeight)
                    if (bestVideoRep == null || scoreDiff < bestVideoRep.first) {
                        bestVideoRep = scoreDiff to segs
                    }
                }
            }
        }

        val v = bestVideoRep?.second
        val a = bestAudioRep
        return DashMediaPlan(
            videoInitUrl = v?.initUrl,
            videoInitRange = v?.initRange,
            videoSegments = v?.segments.orEmpty(),
            audioInitUrl = a?.initUrl,
            audioInitRange = a?.initRange,
            audioSegments = a?.segments.orEmpty(),
            isLive = isLive
        )
    }

    private data class SegmentTemplateInfo(
        val media: String,
        val init: String?,
        val timescale: Long,
        val duration: Long,
        val startNumber: Long,
        val timeline: List<Triple<Long?, Long, Int>>
    )

    private data class DashTrackSegments(
        val initUrl: String?,
        val initRange: String?,
        val segments: List<DashSegmentSpec>
    )

    private fun extractSegmentTemplate(body: String): SegmentTemplateInfo? {
        val m = Regex("""<SegmentTemplate\b([^>]*)(?:/>|>([\s\S]*?)</SegmentTemplate>)""", RegexOption.IGNORE_CASE)
            .find(body) ?: return null
        val attrs = m.groupValues[1]
        val inner = m.groupValues[2]
        val media = Regex("""media="([^"]+)"""").find(attrs)?.groupValues?.get(1) ?: return null
        val init = Regex("""initialization="([^"]+)"""").find(attrs)?.groupValues?.get(1)
        val timescale = Regex("""timescale="(\d+)"""").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 1L
        val duration = Regex("""duration="(\d+)"""").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val startNumber = Regex("""startNumber="(\d+)"""").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 1L

        val timeline = mutableListOf<Triple<Long?, Long, Int>>()
        Regex("""<S\b([^>]*)/?>""", RegexOption.IGNORE_CASE).findAll(inner).forEach { sMatch ->
            val sAttrs = sMatch.groupValues[1]
            val t = Regex("""t="(\d+)"""").find(sAttrs)?.groupValues?.get(1)?.toLongOrNull()
            val d = Regex("""d="(\d+)"""").find(sAttrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val r = Regex("""r="(-?\d+)"""").find(sAttrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (d > 0) timeline.add(Triple(t, d, max(0, r)))
        }

        return SegmentTemplateInfo(media, init, timescale, duration, startNumber, timeline)
    }

    private fun buildDashTrackSegments(
        repBase: String,
        repBody: String,
        fallbackTemplate: SegmentTemplateInfo?,
        repId: String,
        bandwidth: Int,
        totalDurationSec: Long
    ): DashTrackSegments? {
        val tmpl = extractSegmentTemplate(repBody) ?: fallbackTemplate
        if (tmpl != null) {
            fun expand(pattern: String, number: Long, time: Long): String {
                val replaced = pattern
                    .replace("\$RepresentationID\$", repId)
                    .replace("\$Bandwidth\$", bandwidth.toString())
                    .replace("\$Number\$", number.toString())
                    .replace("\$Time\$", time.toString())
                return resolveRelative(repBase, replaced)
            }

            val initUrl = tmpl.init?.let { expand(it, tmpl.startNumber, 0L) }
            val segs = mutableListOf<DashSegmentSpec>()
            if (tmpl.timeline.isNotEmpty()) {
                var num = tmpl.startNumber
                var curTime = 0L
                for ((tOpt, d, r) in tmpl.timeline) {
                    if (tOpt != null) curTime = tOpt
                    repeat(r + 1) {
                        segs.add(DashSegmentSpec(expand(tmpl.media, num++, curTime)))
                        curTime += d
                    }
                }
            } else if (tmpl.duration > 0L) {
                val totalUnits = totalDurationSec * tmpl.timescale
                val count = max(1L, ((totalUnits + tmpl.duration - 1L) / tmpl.duration)).coerceAtMost(5000L)
                for (i in 0L until count) {
                    val num = tmpl.startNumber + i
                    val time = i * tmpl.duration
                    segs.add(DashSegmentSpec(expand(tmpl.media, num, time)))
                }
            }
            if (segs.isNotEmpty()) return DashTrackSegments(initUrl, null, segs)
        }

        // Fallback: single-file SegmentBase / BaseURL
        val initRange = Regex("""<Initialization\b[^>]*range="([^"]+)"""", RegexOption.IGNORE_CASE)
            .find(repBody)?.groupValues?.get(1)
        if (repBase != "") {
            return DashTrackSegments(
                initUrl = null,
                initRange = initRange,
                segments = listOf(DashSegmentSpec(repBase))
            )
        }
        return null
    }

    private fun parseIso8601Duration(xml: String): Long {
        val m = Regex("""mediaPresentationDuration="P(?:\d+D)?T(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?"""")
            .find(xml) ?: return 0L
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val s = m.groupValues[3].toDoubleOrNull()?.toLong() ?: 0L
        return h * 3600 + min * 60 + s
    }

    private fun formatCodec(raw: String?): String {
        val c = raw.orEmpty().lowercase()
        if (c.isBlank()) return ""
        val parts = mutableListOf<String>()
        when {
            c.contains("avc1") || c.contains("h264") -> parts.add("H.264")
            c.contains("hvc1") || c.contains("hev1") || c.contains("hevc") -> parts.add("HEVC")
            c.contains("av01") -> parts.add("AV1")
            c.contains("vp9") || c.contains("vp09") -> parts.add("VP9")
        }
        when {
            c.contains("mp4a") || c.contains("aac") -> parts.add("AAC")
            c.contains("opus") -> parts.add("Opus")
            c.contains("mp3") -> parts.add("MP3")
        }
        return parts.joinToString("+")
    }

    fun resolveRelative(base: String, ref: String): String {
        val clean = ref.trim().replace("&amp;", "&")
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) return clean
        return runCatching { URI(base).resolve(clean).toString() }.getOrDefault(clean)
    }
}
