package com.snagly.app.data

import android.net.Uri
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.FetchedVideoInfo
import com.snagly.app.domain.HlsDashParser
import com.snagly.app.domain.MediaStreamKind
import com.snagly.app.domain.VideoQualityOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class VideoExtractor(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
) {

    class SafetyBlockedException(message: String) : Exception(message)

    suspend fun fetchMetadata(rawUrl: String): FetchedVideoInfo = withContext(Dispatchers.IO) {
        val trimmedUrl = rawUrl.trim()
        val preCheck = BlockedSites.evaluate(trimmedUrl)
        if (preCheck.blocked) {
            throw SafetyBlockedException(preCheck.reason ?: "URL blocked by Snagly safety rules.")
        }

        val request = Request.Builder()
            .url(trimmedUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36"
            )
            .build()

        client.newCall(request).execute().use { response ->
            val finalUrl = response.request.url.toString()
            val redirectCheck = BlockedSites.evaluate(trimmedUrl, finalUrl)
            if (redirectCheck.blocked) {
                throw SafetyBlockedException(redirectCheck.reason ?: "Redirected domain is blocked.")
            }

            if (!response.isSuccessful) {
                throw IllegalStateException("Server returned HTTP ${response.code}")
            }

            val contentType = response.header("Content-Type").orEmpty().lowercase()
            val pathLower = Uri.parse(finalUrl).path.orEmpty().lowercase()
            val fallbackTitle = Uri.parse(finalUrl).lastPathSegment
                ?.substringBeforeLast('.')
                ?.replace(Regex("[_-]+"), " ")
                ?.takeIf { it.isNotBlank() }
                ?: "Snagly Video"

            // 1. HLS Playlist (.m3u8)
            if (pathLower.endsWith(".m3u8") || contentType.contains("mpegurl")) {
                val body = response.body?.string().orEmpty()
                return@withContext HlsDashParser.parseHlsMasterOrMedia(finalUrl, body, fallbackTitle)
            }

            // 2. DASH Manifest (.mpd)
            if (pathLower.endsWith(".mpd") || contentType.contains("dash+xml")) {
                val xml = response.body?.string().orEmpty()
                return@withContext HlsDashParser.parseDashMpd(finalUrl, xml, fallbackTitle)
            }

            // 3. Direct Media File (.mp4 / .webm / .mov / video/*)
            if (contentType.startsWith("video/") ||
                contentType.startsWith("audio/") ||
                Regex("\\.(mp4|m4v|webm|mov|mkv)$", RegexOption.IGNORE_CASE).containsMatchIn(pathLower)
            ) {
                val contentLen = response.header("Content-Length")?.toLongOrNull() ?: 0L
                val isAudio = contentType.startsWith("audio/")
                val options = if (isAudio) {
                    listOf(
                        VideoQualityOption(
                            id = "audio_src",
                            label = "Audio",
                            height = 0,
                            streamUrl = finalUrl,
                            kind = MediaStreamKind.AUDIO,
                            estimatedBytes = contentLen,
                            isAudioOnly = true
                        )
                    )
                } else {
                    listOf(
                        VideoQualityOption(
                            id = "mp4_1080",
                            label = "1080p",
                            height = 1080,
                            streamUrl = finalUrl,
                            kind = MediaStreamKind.MP4,
                            estimatedBytes = contentLen
                        ),
                        VideoQualityOption(
                            id = "mp4_audio",
                            label = "Audio",
                            height = 0,
                            streamUrl = finalUrl,
                            kind = MediaStreamKind.AUDIO,
                            estimatedBytes = (contentLen * 0.14f).toLong(),
                            isAudioOnly = true
                        )
                    )
                }
                return@withContext FetchedVideoInfo(
                    pageUrl = finalUrl,
                    title = fallbackTitle,
                    thumbnailUrl = null,
                    durationSec = 0L,
                    qualities = options
                )
            }

            // 4. HTML Page inspection for OpenGraph title/poster and embedded video sources
            val html = response.body?.string().orEmpty().take(350_000)
            if (BlockedSites.isDrmUrl(html)) {
                throw HlsDashParser.DrmProtectedException(
                    "DRM-protected player detected (Widevine/PlayReady/FairPlay) and blocked."
                )
            }

            val ogTitle = extractMeta(html, "og:title")
                ?: Regex("<title>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    .find(html)?.groupValues?.get(1)?.trim()
                ?: fallbackTitle
            val ogImage = extractMeta(html, "og:image")?.let { HlsDashParser.resolveRelative(finalUrl, it) }

            val foundUrls = Regex(
                """https?://[^\s"'<>\\()]+\.(?:m3u8|mpd|mp4|webm)(?:\?[^\s"'<>\\()]*)?""",
                RegexOption.IGNORE_CASE
            ).findAll(html).map { it.value.replace("&amp;", "&") }.distinct().take(8).toList()

            val hlsCandidate = foundUrls.firstOrNull { it.contains(".m3u8", true) }
            if (hlsCandidate != null) {
                val safeCandidate = BlockedSites.evaluate(trimmedUrl, hlsCandidate)
                if (safeCandidate.blocked) {
                    throw SafetyBlockedException(safeCandidate.reason ?: "Embedded stream blocked.")
                }
                val hlsReq = Request.Builder().url(hlsCandidate).header("Referer", finalUrl).build()
                val hlsBody = client.newCall(hlsReq).execute().use { it.body?.string().orEmpty() }
                return@withContext HlsDashParser.parseHlsMasterOrMedia(hlsCandidate, hlsBody, ogTitle)
                    .copy(pageUrl = finalUrl, thumbnailUrl = ogImage)
            }

            val mp4Candidates = foundUrls.filter { !it.contains(".mpd", true) }
            if (mp4Candidates.isEmpty()) {
                throw IllegalStateException("No downloadable non-DRM video streams found on this URL.")
            }

            val qualities = mp4Candidates.mapIndexed { idx, url ->
                val inferredHeight = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
                    .find(url)?.groupValues?.get(1)?.toIntOrNull()
                    ?: listOf(1080, 720, 480, 360).getOrElse(idx) { 480 }
                VideoQualityOption(
                    id = "html_${inferredHeight}_$idx",
                    label = "${inferredHeight}p",
                    height = inferredHeight,
                    streamUrl = url,
                    kind = MediaStreamKind.MP4
                )
            }.distinctBy { it.height }.sortedByDescending { it.height }.toMutableList().apply {
                add(
                    VideoQualityOption(
                        id = "html_audio",
                        label = "Audio",
                        height = 0,
                        streamUrl = first().streamUrl,
                        kind = MediaStreamKind.AUDIO,
                        isAudioOnly = true
                    )
                )
            }

            FetchedVideoInfo(
                pageUrl = finalUrl,
                title = ogTitle,
                thumbnailUrl = ogImage,
                durationSec = 0L,
                qualities = qualities
            )
        }
    }

    private fun extractMeta(html: String, property: String): String? {
        val pattern = Regex(
            """<meta[^>]+(?:property|name)=["']$property["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        return pattern.find(html)?.groupValues?.get(1)?.trim()
    }
}
