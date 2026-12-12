package com.snagly.app.data

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.FetchedVideoInfo
import com.snagly.app.domain.HlsDashParser
import com.snagly.app.domain.MediaStreamKind
import com.snagly.app.domain.Mp4BoxProbe
import com.snagly.app.domain.VideoQualityOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Multi-layer video detector & resolution extractor ported from Snagly Chrome extension:
 * 1. Direct media inspection (HLS master + sibling master probing, DASH, MP4 binary moov/tkhd + sibling tier probing)
 * 2. HTML + unescaped script/data-attr + iframe + Vimeo config + KVS extraction
 * 3. Headless BackgroundWebSniffer (WebView shouldInterceptRequest + fetch/XHR JS hooks + Cookie/Referer capture)
 */
class VideoExtractor(
    private val context: Context? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
) {

    class SafetyBlockedException(message: String) : Exception(message)

    private data class RequestHeaders(
        val referer: String? = null,
        val origin: String? = null,
        val userAgent: String = BackgroundWebSniffer.DEFAULT_USER_AGENT,
        val cookies: String? = null
    )

    suspend fun fetchMetadata(
        rawUrl: String,
        onStage: ((String) -> Unit)? = null
    ): FetchedVideoInfo = withContext(Dispatchers.IO) {
        val trimmedUrl = normalizeUrl(rawUrl)
        val preCheck = BlockedSites.evaluate(trimmedUrl)
        if (preCheck.blocked) {
            throw SafetyBlockedException(preCheck.reason ?: "URL blocked by Snagly safety rules.")
        }

        val initialHeaders = RequestHeaders(
            referer = trimmedUrl,
            origin = originOf(trimmedUrl),
            cookies = runCatching { CookieManager.getInstance().getCookie(trimmedUrl) }.getOrNull()
        )

        val fallbackTitle = titleFromUrl(trimmedUrl)
        val directKind = BackgroundWebSniffer.classifyUrlKind(trimmedUrl)

        // 1. Direct media URL (.m3u8, .mpd, .mp4, etc.)
        if (directKind != null) {
            onStage?.invoke("Analyzing stream & resolutions...")
            val resolved = probeSingleCandidate(
                url = trimmedUrl,
                forcedKind = directKind,
                hintHeight = 0,
                headers = initialHeaders,
                titleHint = fallbackTitle,
                probeSiblingTiers = true
            )
            if (resolved != null && resolved.qualities.isNotEmpty()) {
                return@withContext resolved
            }
        }

        // 2. HTTP inspection of webpage / redirect target
        onStage?.invoke("Scanning webpage sources...")
        var pageTitle: String? = null
        var pageThumb: String? = null
        var finalPageUrl = trimmedUrl
        var htmlBody = ""
        val discovered = mutableListOf<BackgroundWebSniffer.SniffedStream>()

        var earlyResult: FetchedVideoInfo? = null

        runCatching {
            executeWithHeaderFallback(trimmedUrl, initialHeaders) { resp ->
                finalPageUrl = resp.request.url.toString()
                val redirectCheck = BlockedSites.evaluate(trimmedUrl, finalPageUrl)
                if (redirectCheck.blocked) {
                    throw SafetyBlockedException(redirectCheck.reason ?: "Redirected domain is blocked.")
                }

                if (!resp.isSuccessful) return@executeWithHeaderFallback

                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                when {
                    contentType.contains("mpegurl") -> {
                        val body = resp.body?.string().orEmpty()
                        val info = parseHlsWithMasterLookup(
                            finalPageUrl,
                            body,
                            fallbackTitle,
                            initialHeaders
                        )
                        if (info.qualities.isNotEmpty()) {
                            earlyResult = info
                        }
                    }
                    contentType.contains("dash+xml") -> {
                        val xml = resp.body?.string().orEmpty()
                        earlyResult = HlsDashParser.parseDashMpd(
                            finalPageUrl,
                            xml,
                            fallbackTitle,
                            referer = initialHeaders.referer,
                            origin = initialHeaders.origin,
                            userAgent = initialHeaders.userAgent,
                            cookies = initialHeaders.cookies
                        )
                    }
                    contentType.startsWith("video/") || contentType.startsWith("audio/") -> {
                        val len = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                        val direct = probeDirectMp4(
                            finalPageUrl,
                            fallbackTitle,
                            initialHeaders,
                            knownSize = len,
                            hintHeight = 0,
                            probeSiblings = true
                        )
                        if (direct != null) earlyResult = direct
                    }
                    else -> {
                        htmlBody = resp.body?.string().orEmpty().take(500_000)
                    }
                }
            }
        }.onFailure { err ->
            if (err is SafetyBlockedException || err is HlsDashParser.DrmProtectedException) throw err
        }

        if (earlyResult != null) return@withContext earlyResult!!

        if (htmlBody.isNotBlank()) {
            pageTitle = extractHtmlTitle(htmlBody) ?: fallbackTitle
            pageThumb = extractHtmlThumb(htmlBody, finalPageUrl)

            // 2a. Vimeo config resolver (like VimeoFix in extension)
            val vimeoInfo = tryResolveVimeo(finalPageUrl, htmlBody, pageTitle ?: fallbackTitle, pageThumb)
            if (vimeoInfo != null) return@withContext vimeoInfo

            // 2b. KVS obfuscated function/0/... video decoder (like kvsParse in extension)
            discovered.addAll(extractKvsCandidates(htmlBody, finalPageUrl, initialHeaders))

            // 2c. HTML + unescaped script/data-* + iframe extraction
            discovered.addAll(extractFromHtml(htmlBody, finalPageUrl, initialHeaders))

            if (discovered.isEmpty()) {
                for (iframeUrl in extractIframes(htmlBody, finalPageUrl).take(2)) {
                    var iframeVimeo: FetchedVideoInfo? = null
                    runCatching {
                        val iframeHeaders = initialHeaders.copy(referer = finalPageUrl, origin = originOf(finalPageUrl))
                        executeWithHeaderFallback(iframeUrl, iframeHeaders) { iResp ->
                            if (!iResp.isSuccessful) return@executeWithHeaderFallback
                            val iFinal = iResp.request.url.toString()
                            val iHtml = iResp.body?.string().orEmpty().take(350_000)
                            if (iHtml.isNotBlank()) {
                                val vimeoEmbed = tryResolveVimeo(iFinal, iHtml, pageTitle ?: fallbackTitle, pageThumb)
                                if (vimeoEmbed != null) {
                                    iframeVimeo = vimeoEmbed
                                    return@executeWithHeaderFallback
                                }
                                discovered.addAll(extractKvsCandidates(iHtml, iFinal, iframeHeaders))
                                discovered.addAll(extractFromHtml(iHtml, iFinal, iframeHeaders))
                            }
                        }
                    }
                    if (iframeVimeo != null) return@withContext iframeVimeo!!
                }
            }
        }

        // 3. Background WebView Sniffer (handles JS players, XHR/fetch HLS playlists, Cloudflare/cookies, Referer headers)
        val hasStrongStatic = discovered.any {
            it.kind == MediaStreamKind.HLS || it.kind == MediaStreamKind.DASH
        }
        if (context != null && (!hasStrongStatic || discovered.isEmpty())) {
            onStage?.invoke("Running background player detector...")
            val sniffed = BackgroundWebSniffer.sniffPage(
                context = context,
                pageUrl = finalPageUrl,
                onStage = onStage
            )
            finalPageUrl = sniffed.finalPageUrl
            if (pageTitle.isNullOrBlank() || pageTitle == fallbackTitle) {
                pageTitle = sniffed.title ?: pageTitle
            }
            if (pageThumb.isNullOrBlank()) {
                pageThumb = sniffed.thumbnailUrl
            }
            discovered.addAll(sniffed.streams)
        }

        // 4. Probe all unique candidates concurrently with captured headers to build real resolution options
        val uniqueCandidates = discovered
            .filter {
                BlockedSites.matchUrl(it.url) == null &&
                    !BlockedSites.isAdOrPreviewUrl(it.url) &&
                    !BlockedSites.isDrmUrl(it.url)
            }
            .distinctBy { it.url }
            .take(12)

        if (uniqueCandidates.isEmpty()) {
            throw IllegalStateException("No downloadable non-DRM video streams detected on this page.")
        }

        onStage?.invoke("Checking available video resolutions...")
        val resolvedInfos = coroutineScope {
            uniqueCandidates.map { cand ->
                async {
                    val hdrs = RequestHeaders(
                        referer = cand.referer ?: finalPageUrl,
                        origin = cand.origin ?: originOf(cand.referer ?: finalPageUrl),
                        userAgent = cand.userAgent ?: BackgroundWebSniffer.DEFAULT_USER_AGENT,
                        cookies = cand.cookies ?: initialHeaders.cookies
                    )
                    probeSingleCandidate(
                        url = cand.url,
                        forcedKind = cand.kind,
                        hintHeight = cand.hintHeight,
                        headers = hdrs,
                        titleHint = pageTitle ?: fallbackTitle,
                        probeSiblingTiers = cand.kind == MediaStreamKind.MP4
                    )
                }
            }.awaitAll().filterNotNull()
        }

        if (resolvedInfos.isEmpty()) {
            throw IllegalStateException("Detected stream links could not be verified or returned access errors.")
        }

        // Prefer HLS/DASH multi-resolution or highest-quality MP4 group
        val mergedQualities = mergeQualities(resolvedInfos)
        val bestDur = resolvedInfos.maxOfOrNull { it.durationSec } ?: 0L
        val isLive = resolvedInfos.any { it.isLive } && mergedQualities.none { !it.isAudioOnly && it.kind == MediaStreamKind.MP4 }

        FetchedVideoInfo(
            pageUrl = finalPageUrl,
            title = (pageTitle ?: fallbackTitle).ifBlank { "Snagly Video" },
            thumbnailUrl = pageThumb,
            durationSec = bestDur,
            qualities = mergedQualities,
            isLive = isLive
        )
    }

    /**
     * Resolves qualities directly from streams already intercepted by the In-App Browser WebView,
     * preserving the exact page Referer, Origin, User-Agent, and Cookies without reloading the page.
     */
    suspend fun resolveCapturedStreams(
        pageUrl: String,
        titleHint: String?,
        thumbHint: String?,
        captured: List<BackgroundWebSniffer.SniffedStream>,
        onStage: ((String) -> Unit)? = null
    ): FetchedVideoInfo = withContext(Dispatchers.IO) {
        val safety = BlockedSites.evaluate(pageUrl)
        if (safety.blocked) {
            throw SafetyBlockedException(safety.reason ?: "URL blocked by Snagly safety rules.")
        }

        val fallbackTitle = titleHint?.takeIf { it.isNotBlank() } ?: titleFromUrl(pageUrl)
        val pageCookies = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()

        val unique = captured
            .filter {
                BlockedSites.matchUrl(it.url) == null &&
                    !BlockedSites.isAdOrPreviewUrl(it.url) &&
                    !BlockedSites.isDrmUrl(it.url)
            }
            .distinctBy { it.url }
            .take(12)

        if (unique.isEmpty()) {
            return@withContext fetchMetadata(pageUrl, onStage)
        }

        onStage?.invoke("Checking ${unique.size} detected stream(s)...")
        val resolvedInfos = coroutineScope {
            unique.map { cand ->
                async {
                    val hdrs = RequestHeaders(
                        referer = cand.referer ?: pageUrl,
                        origin = cand.origin ?: originOf(cand.referer ?: pageUrl),
                        userAgent = cand.userAgent ?: BackgroundWebSniffer.DEFAULT_USER_AGENT,
                        cookies = cand.cookies ?: pageCookies
                    )
                    probeSingleCandidate(
                        url = cand.url,
                        forcedKind = cand.kind,
                        hintHeight = cand.hintHeight,
                        headers = hdrs,
                        titleHint = fallbackTitle,
                        probeSiblingTiers = cand.kind == MediaStreamKind.MP4
                    )
                }
            }.awaitAll().filterNotNull()
        }

        if (resolvedInfos.isEmpty()) {
            return@withContext fetchMetadata(pageUrl, onStage)
        }

        val merged = mergeQualities(resolvedInfos)
        val bestDur = resolvedInfos.maxOfOrNull { it.durationSec } ?: 0L
        val isLive = resolvedInfos.any { it.isLive } && merged.none { !it.isAudioOnly && it.kind == MediaStreamKind.MP4 }

        FetchedVideoInfo(
            pageUrl = pageUrl,
            title = fallbackTitle,
            thumbnailUrl = thumbHint,
            durationSec = bestDur,
            qualities = merged,
            isLive = isLive
        )
    }

    private suspend fun probeSingleCandidate(
        url: String,
        forcedKind: MediaStreamKind?,
        hintHeight: Int,
        headers: RequestHeaders,
        titleHint: String,
        probeSiblingTiers: Boolean
    ): FetchedVideoInfo? = runCatching {
        val kind = forcedKind ?: BackgroundWebSniffer.classifyUrlKind(url) ?: MediaStreamKind.MP4
        when (kind) {
            MediaStreamKind.HLS -> {
                val text = fetchTextWithHeaders(url, headers) ?: return null
                if (!text.trimStart().startsWith("#EXTM3U", ignoreCase = true)) return null
                parseHlsWithMasterLookup(url, text, titleHint, headers)
            }
            MediaStreamKind.DASH -> {
                val xml = fetchTextWithHeaders(url, headers) ?: return null
                if (!xml.contains("<MPD", ignoreCase = true)) return null
                HlsDashParser.parseDashMpd(
                    mpdUrl = url,
                    xml = xml,
                    titleHint = titleHint,
                    referer = headers.referer,
                    origin = headers.origin,
                    userAgent = headers.userAgent,
                    cookies = headers.cookies
                )
            }
            MediaStreamKind.MP4, MediaStreamKind.AUDIO -> {
                probeDirectMp4(url, titleHint, headers, knownSize = 0L, hintHeight = hintHeight, probeSiblings = probeSiblingTiers)
            }
        }
    }.getOrNull()

    private fun parseHlsWithMasterLookup(
        playlistUrl: String,
        body: String,
        titleHint: String,
        headers: RequestHeaders
    ): FetchedVideoInfo {
        if (HlsDashParser.isHlsMaster(body)) {
            return HlsDashParser.parseHlsMasterOrMedia(
                manifestUrl = playlistUrl,
                body = body,
                titleHint = titleHint,
                referer = headers.referer,
                origin = headers.origin,
                userAgent = headers.userAgent,
                cookies = headers.cookies
            )
        }

        // Port of Snagly Detect.findMasterFor: probe sibling master.m3u8 / playlist.m3u8 / index.m3u8
        val parentDir = playlistUrl.substringBefore('?').substringBeforeLast('/') + "/"
        val query = if (playlistUrl.contains('?')) "?" + playlistUrl.substringAfter('?') else ""
        val masterNames = listOf("master.m3u8", "playlist.m3u8", "index.m3u8", "manifest.m3u8")
        for (name in masterNames) {
            val candidate = parentDir + name + query
            if (candidate == playlistUrl) continue
            val candidateText = fetchTextWithHeaders(candidate, headers) ?: continue
            if (HlsDashParser.isHlsMaster(candidateText)) {
                return HlsDashParser.parseHlsMasterOrMedia(
                    manifestUrl = candidate,
                    body = candidateText,
                    titleHint = titleHint,
                    referer = headers.referer,
                    origin = headers.origin,
                    userAgent = headers.userAgent,
                    cookies = headers.cookies
                )
            }
        }

        return HlsDashParser.parseHlsMasterOrMedia(
            manifestUrl = playlistUrl,
            body = body,
            titleHint = titleHint,
            referer = headers.referer,
            origin = headers.origin,
            userAgent = headers.userAgent,
            cookies = headers.cookies
        )
    }

    private suspend fun probeDirectMp4(
        url: String,
        titleHint: String,
        headers: RequestHeaders,
        knownSize: Long,
        hintHeight: Int,
        probeSiblings: Boolean
    ): FetchedVideoInfo? {
        var totalSize = knownSize
        var detectedH = if (hintHeight > 0) hintHeight else Mp4BoxProbe.inferResFromText(url)
        var detectedDur = 0L
        var validMedia = false
        var actualUrl = url

        var hlsOverride: FetchedVideoInfo? = null
        val prefixReq = buildRequest(url, headers).header("Range", "bytes=0-262143").build()
        executeRawWithFallback(prefixReq, headers) { resp ->
            actualUrl = resp.request.url.toString()
            if (BlockedSites.matchUrl(actualUrl) != null) throw SafetyBlockedException("Blocked domain.")
            if (!resp.isSuccessful && resp.code != 206) return@executeRawWithFallback

            val ct = resp.header("Content-Type").orEmpty().lowercase()
            if (ct.contains("text/html") || ct.contains("application/json") || ct.startsWith("image/")) {
                return@executeRawWithFallback
            }

            if (ct.contains("mpegurl")) {
                val txt = resp.body?.string().orEmpty()
                if (txt.trimStart().startsWith("#EXTM3U", true)) {
                    hlsOverride = parseHlsWithMasterLookup(actualUrl, txt, titleHint, headers)
                    return@executeRawWithFallback
                }
            }

            val cr = resp.header("Content-Range").orEmpty()
            val crTotal = Regex("""/(\d+)\s*$""").find(cr)?.groupValues?.get(1)?.toLongOrNull()
            totalSize = crTotal ?: resp.header("Content-Length")?.toLongOrNull() ?: totalSize
            if (totalSize in 1 until 200_000L) {
                // Skip tiny non-video trackers/preview thumbnails
                return@executeRawWithFallback
            }

            val bytes = resp.body?.bytes() ?: ByteArray(0)
            val ext = actualUrl.substringBefore('?').substringAfterLast('.', "mp4")
            Mp4BoxProbe.probeDims(bytes, ext)?.let { dims ->
                if (dims.height > 0) detectedH = dims.height
            }
            val dur = Mp4BoxProbe.probeDurationSec(bytes, ext)
            if (dur > 0L) detectedDur = dur
            validMedia = true
        }

        if (hlsOverride != null) return hlsOverride
        if (!validMedia) return null

        // If moov atom was at EOF and height/duration still unknown, probe tail 256 KB
        if ((detectedH <= 0 || detectedDur <= 0L) && totalSize > 262_144L) {
            val start = (totalSize - 262_144L).coerceAtLeast(0L)
            val tailReq = buildRequest(actualUrl, headers).header("Range", "bytes=$start-${totalSize - 1}").build()
            runCatching {
                executeRawWithFallback(tailReq, headers) { resp ->
                    if (resp.isSuccessful || resp.code == 206) {
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        val ext = actualUrl.substringBefore('?').substringAfterLast('.', "mp4")
                        if (detectedH <= 0) {
                            Mp4BoxProbe.probeDims(bytes, ext)?.let { if (it.height > 0) detectedH = it.height }
                        }
                        if (detectedDur <= 0L) {
                            val dur = Mp4BoxProbe.probeDurationSec(bytes, ext)
                            if (dur > 0L) detectedDur = dur
                        }
                    }
                }
            }
        }

        // Header boxes not readable from head/tail: ask Android's own media reader
        if (detectedH <= 0) detectedH = retrieverHeight(actualUrl, headers)
        // Never invent a resolution when it is unknown
        val finalHeight = if (detectedH > 0) Mp4BoxProbe.snapTier(detectedH) else 0
        val primaryOpt = VideoQualityOption(
            id = "mp4_${finalHeight}",
            label = if (detectedH > 0) Mp4BoxProbe.labelForHeight(finalHeight) else "MP4 (unknown quality)",
            height = finalHeight,
            streamUrl = actualUrl,
            kind = MediaStreamKind.MP4,
            estimatedBytes = totalSize,
            referer = headers.referer,
            origin = headers.origin,
            userAgent = headers.userAgent,
            cookies = headers.cookies
        )

        val allOptions = mutableListOf(primaryOpt)

        // Probe sibling resolution URLs (e.g., _720p.mp4 -> _1080p.mp4 / _480p.mp4 / _360p.mp4)
        if (probeSiblings) {
            val siblingUrls = buildSiblingMp4Urls(actualUrl, finalHeight).filter { it.second != actualUrl }
            if (siblingUrls.isNotEmpty()) {
                val probedSiblings = coroutineScope {
                    siblingUrls.map { (tier, sibUrl) ->
                        async {
                            val headReq = buildRequest(sibUrl, headers).header("Range", "bytes=0-1023").build()
                            var ok = false
                            var sibSize = 0L
                            runCatching {
                                executeRawWithFallback(headReq, headers) { r ->
                                    val ct = r.header("Content-Type").orEmpty().lowercase()
                                    if ((r.isSuccessful || r.code == 206) && !ct.contains("text/html") && !ct.startsWith("image/")) {
                                        val cr = r.header("Content-Range").orEmpty()
                                        sibSize = Regex("""/(\d+)\s*$""").find(cr)?.groupValues?.get(1)?.toLongOrNull()
                                            ?: r.header("Content-Length")?.toLongOrNull() ?: 0L
                                        if (sibSize == 0L || sibSize >= 200_000L) ok = true
                                    }
                                }
                            }
                            if (ok) {
                                VideoQualityOption(
                                    id = "mp4_$tier",
                                    label = Mp4BoxProbe.labelForHeight(tier),
                                    height = tier,
                                    streamUrl = sibUrl,
                                    kind = MediaStreamKind.MP4,
                                    estimatedBytes = sibSize,
                                    referer = headers.referer,
                                    origin = headers.origin,
                                    userAgent = headers.userAgent,
                                    cookies = headers.cookies
                                )
                            } else null
                        }
                    }.awaitAll().filterNotNull()
                }
                allOptions.addAll(probedSiblings)
            }
        }

        val sorted = allOptions
            .sortedByDescending { it.height }
            .distinctBy { it.height }
            .toMutableList()

        sorted.add(
            VideoQualityOption(
                id = "mp4_audio",
                label = "Audio",
                height = 0,
                streamUrl = sorted.first().streamUrl,
                kind = MediaStreamKind.AUDIO,
                estimatedBytes = (sorted.first().estimatedBytes * 0.14f).toLong(),
                isAudioOnly = true,
                referer = headers.referer,
                origin = headers.origin,
                userAgent = headers.userAgent,
                cookies = headers.cookies
            )
        )

        return FetchedVideoInfo(
            pageUrl = actualUrl,
            title = titleHint,
            thumbnailUrl = null,
            durationSec = detectedDur,
            qualities = sorted
        )
    }

    private fun retrieverHeight(url: String, headers: RequestHeaders): Int {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            val map = HashMap<String, String>()
            map["User-Agent"] = headers.userAgent
            headers.referer?.let { map["Referer"] = it }
            headers.cookies?.let { map["Cookie"] = it }
            retriever.setDataSource(url, map)
            val w = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            minOf(w, h)
        } catch (e: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun buildSiblingMp4Urls(url: String, existingTier: Int): List<Pair<Int, String>> {
        val tiers = listOf(2160, 1440, 1080, 720, 480, 360)
        val match = Regex("""(?<![0-9])(2160|1440|1080|720|480|360|240)(p?)(?![0-9])""", RegexOption.IGNORE_CASE)
            .findAll(url).lastOrNull() ?: return emptyList()
        val pSuffix = match.groupValues[2]
        return tiers.filter { it != existingTier }.map { t ->
            t to url.replaceRange(match.range, "$t$pSuffix")
        }
    }

    private fun mergeQualities(infos: List<FetchedVideoInfo>): List<VideoQualityOption> {
        val videoOpts = infos.flatMap { it.qualities }
            .filter { !it.isAudioOnly }
            .sortedWith(
                compareByDescending<VideoQualityOption> {
                    if (it.kind == MediaStreamKind.HLS || it.kind == MediaStreamKind.DASH) 1 else 0
                }.thenByDescending { it.height }
                    .thenByDescending { it.bitrateBps }
                    .thenByDescending { it.estimatedBytes }
            )
            .distinctBy { if (it.height <= 0) it.streamUrl else "${it.label}_${it.kind}" }

        val bestAudio = infos.flatMap { it.qualities }.firstOrNull { it.isAudioOnly }
            ?: videoOpts.firstOrNull()?.let { top ->
                VideoQualityOption(
                    id = "merged_audio",
                    label = "Audio",
                    height = 0,
                    streamUrl = top.audioUrl ?: top.streamUrl,
                    kind = MediaStreamKind.AUDIO,
                    isAudioOnly = true,
                    referer = top.referer,
                    origin = top.origin,
                    userAgent = top.userAgent,
                    cookies = top.cookies
                )
            }

        return if (bestAudio != null) videoOpts + bestAudio else videoOpts
    }

    private fun extractFromHtml(
        rawHtml: String,
        baseUrl: String,
        headers: RequestHeaders
    ): List<BackgroundWebSniffer.SniffedStream> {
        val clean = unescapeHtml(rawHtml)
        val results = mutableListOf<BackgroundWebSniffer.SniffedStream>()
        val seen = HashSet<String>()

        fun addUrl(raw: String, hint: String = "", fromPlayer: Boolean = false) {
            val abs = HlsDashParser.resolveRelative(baseUrl, raw)
            if (!abs.startsWith("http", true) || !seen.add(abs)) return
            if (BlockedSites.isAdOrPreviewUrl(abs) || BlockedSites.matchUrl(abs) != null) return
            val kind = BackgroundWebSniffer.classifyUrlKind(abs) ?: return
            results.add(
                BackgroundWebSniffer.SniffedStream(
                    url = abs,
                    kind = kind,
                    hintHeight = Mp4BoxProbe.inferResFromText(abs, hint),
                    referer = baseUrl,
                    origin = originOf(baseUrl),
                    userAgent = headers.userAgent,
                    cookies = headers.cookies,
                    fromPlayer = fromPlayer
                )
            )
        }

        // <video> / <source> tags
        Regex("""<(?:source|video)\b([^>]*)>""", RegexOption.IGNORE_CASE).findAll(clean).forEach { m ->
            val attrs = m.groupValues[1]
            val src = Regex("""(?:src|data-src)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1)
            val hint = Regex("""(?:label|title|size|res|data-res|data-quality)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1).orEmpty()
            if (!src.isNullOrBlank()) addUrl(src, hint, fromPlayer = true)
        }

        // Absolute URLs in scripts / JSON / data-*
        Regex("""(?:https?:)?//[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|webm|m4v|mov)(?![a-z0-9])(?:\?[^\s"'<>\\()]*)?""", RegexOption.IGNORE_CASE)
            .findAll(clean).forEach { m ->
                val start = (m.range.first - 140).coerceAtLeast(0)
                val end = (m.range.last + 140).coerceAtMost(clean.length)
                val ctx = clean.substring(start, end)
                if (!Regex("""(?:preroll|midroll|postroll|vast|vmap|ad_?url|ad_?tag)""", RegexOption.IGNORE_CASE).containsMatchIn(ctx)) {
                    val hint = Regex("""(?:label|quality|res|height|size)["']?\s*[:=]\s*["']?([^"',}\]]{1,20})""", RegexOption.IGNORE_CASE)
                        .find(ctx)?.groupValues?.get(1).orEmpty()
                    val url = if (m.value.startsWith("//")) "https:${m.value}" else m.value
                    addUrl(url, hint, fromPlayer = true)
                }
            }

        // Relative /path/video.m3u8 or .mp4 inside quotes
        Regex("""["']((?:/|\./)[^"'\s<>\\()]+?\.(?:m3u8|mpd|mp4|webm|m4v|mov)(?:\?[^"'\s<>\\()]*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(clean).forEach { m ->
                addUrl(m.groupValues[1], "", fromPlayer = true)
            }

        return results
    }

    private fun extractIframes(html: String, baseUrl: String): List<String> =
        Regex("""<iframe\b[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { HlsDashParser.resolveRelative(baseUrl, it.groupValues[1]) }
            .filter {
                it.startsWith("http", true) &&
                    !BlockedSites.isAdOrPreviewUrl(it) &&
                    BlockedSites.matchUrl(it) == null
            }
            .distinct()
            .toList()

    /**
     * Port of Snagly's KVS player flashvars/video_url deobfuscator (`function/0/https://...`).
     */
    private fun extractKvsCandidates(
        html: String,
        baseUrl: String,
        headers: RequestHeaders
    ): List<BackgroundWebSniffer.SniffedStream> {
        val lic = Regex("""license_code\s*[:=]\s*['"]([a-f0-9$]+)['"]""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1) ?: return emptyList()
        val results = mutableListOf<BackgroundWebSniffer.SniffedStream>()
        Regex("""['"](function/0/https?://[^'"]+)['"]""").findAll(html).forEach { m ->
            val decoded = decodeKvsUrl(m.groupValues[1], lic)
            if (decoded.startsWith("http", true)) {
                results.add(
                    BackgroundWebSniffer.SniffedStream(
                        url = decoded,
                        kind = BackgroundWebSniffer.classifyUrlKind(decoded) ?: MediaStreamKind.MP4,
                        hintHeight = Mp4BoxProbe.inferResFromText(decoded),
                        referer = baseUrl,
                        origin = originOf(baseUrl),
                        userAgent = headers.userAgent,
                        cookies = headers.cookies,
                        fromPlayer = true
                    )
                )
            }
        }
        return results
    }

    private fun decodeKvsUrl(url: String, licenseCode: String): String {
        if (!url.startsWith("function/0/")) return url
        val raw = url.removePrefix("function/0/")
        val parts = raw.split("/")
        if (parts.size < 6) return raw
        val hash = parts[5]
        if (hash.length < 32) return raw
        val digits = licenseCode.filter { it.isDigit() }
        val half = digits.length / 2
        val k = if (half > 0) {
            kotlin.math.abs((digits.substring(0, half).toLongOrNull() ?: 0L) - (digits.substring(half).toLongOrNull() ?: 0L)).toString()
        } else "0"
        val keyStr = k.replace("0", "")
        val seed = keyStr.fold(0) { acc, c -> acc + (c - '0') }
        val chars = hash.substring(0, 32).toCharArray()
        for (i in chars.indices) {
            val offset = (i + seed) % 32
            val tmp = chars[i]
            chars[i] = chars[offset]
            chars[offset] = tmp
        }
        val swapped = parts.toMutableList()
        swapped[5] = String(chars) + hash.substring(32)
        return swapped.joinToString("/")
    }

    /**
     * Port of Snagly's VimeoFix: resolves player.vimeo.com/video/{id}/config using the embed referer.
     */
    private fun tryResolveVimeo(
        pageUrl: String,
        html: String,
        titleHint: String,
        thumbHint: String?
    ): FetchedVideoInfo? {
        val isVimeoPage = pageUrl.contains("vimeo.com", ignoreCase = true) ||
            html.contains("player.vimeo.com/video/", ignoreCase = true)
        if (!isVimeoPage) return null

        val idMatch = Regex("""player\.vimeo\.com/video/(\d{5,14})(?:\?h=([a-zA-Z0-9_-]+))?""")
            .find(unescapeHtml(html))
            ?: Regex("""vimeo\.com/(?:video/)?(\d{5,14})(?:/([a-zA-Z0-9_-]{6,32}))?""")
                .find(pageUrl)
            ?: return null

        val id = idMatch.groupValues[1]
        val hash = idMatch.groupValues.getOrNull(2).orEmpty()
        val cfgUrl = "https://player.vimeo.com/video/$id/config" + if (hash.isNotBlank()) "?h=$hash" else ""
        val hdrs = RequestHeaders(referer = pageUrl, origin = "https://player.vimeo.com")
        val jsonStr = fetchTextWithHeaders(cfgUrl, hdrs) ?: return null
        val json = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return null

        val videoObj = json.optJSONObject("video")
        val title = videoObj?.optString("title")?.takeIf { it.isNotBlank() } ?: titleHint
        val dur = videoObj?.optLong("duration", 0L) ?: 0L
        val reqFiles = json.optJSONObject("request")?.optJSONObject("files") ?: return null

        val qualities = mutableListOf<VideoQualityOption>()
        val progArr = reqFiles.optJSONArray("progressive")
        if (progArr != null) {
            for (i in 0 until progArr.length()) {
                val item = progArr.optJSONObject(i) ?: continue
                val u = item.optString("url")
                if (!u.startsWith("http", true)) continue
                val h = item.optInt("height", 0)
                val snapped = Mp4BoxProbe.snapTier(if (h > 0) h else 720)
                qualities.add(
                    VideoQualityOption(
                        id = "vimeo_mp4_${snapped}_$i",
                        label = Mp4BoxProbe.labelForHeight(snapped),
                        height = snapped,
                        streamUrl = u,
                        kind = MediaStreamKind.MP4,
                        estimatedBytes = item.optLong("size", 0L),
                        referer = "https://player.vimeo.com/",
                        origin = "https://player.vimeo.com"
                    )
                )
            }
        }

        if (qualities.isEmpty()) {
            val hlsCdns = reqFiles.optJSONObject("hls")?.optJSONObject("cdns")
            val defCdn = reqFiles.optJSONObject("hls")?.optString("default_cdn").orEmpty()
            val cdnObj = hlsCdns?.optJSONObject(defCdn)
            val hlsUrl = cdnObj?.optString("avc_url")?.takeIf { it.startsWith("http", true) }
                ?: cdnObj?.optString("url")?.takeIf { it.startsWith("http", true) }
            if (!hlsUrl.isNullOrBlank()) {
                val hlsText = fetchTextWithHeaders(hlsUrl, hdrs)
                if (!hlsText.isNullOrBlank()) {
                    return HlsDashParser.parseHlsMasterOrMedia(
                        manifestUrl = hlsUrl,
                        body = hlsText,
                        titleHint = title,
                        referer = hdrs.referer,
                        origin = hdrs.origin,
                        userAgent = hdrs.userAgent
                    ).copy(pageUrl = pageUrl, thumbnailUrl = thumbHint, durationSec = dur)
                }
            }
            return null
        }

        val sorted = qualities.sortedByDescending { it.height }.distinctBy { it.height }.toMutableList()
        sorted.add(
            VideoQualityOption(
                id = "vimeo_audio",
                label = "Audio",
                height = 0,
                streamUrl = sorted.first().streamUrl,
                kind = MediaStreamKind.AUDIO,
                isAudioOnly = true,
                referer = "https://player.vimeo.com/",
                origin = "https://player.vimeo.com"
            )
        )
        return FetchedVideoInfo(
            pageUrl = pageUrl,
            title = title,
            thumbnailUrl = thumbHint,
            durationSec = dur,
            qualities = sorted
        )
    }

    private fun fetchTextWithHeaders(url: String, headers: RequestHeaders): String? {
        var result: String? = null
        val req = buildRequest(url, headers).build()
        runCatching {
            executeRawWithFallback(req, headers) { resp ->
                if (resp.isSuccessful) {
                    result = resp.body?.string()
                }
            }
        }
        return result
    }

    private fun buildRequest(url: String, headers: RequestHeaders): Request.Builder {
        val b = Request.Builder().url(url)
            .header("User-Agent", headers.userAgent)
        if (!headers.referer.isNullOrBlank()) b.header("Referer", headers.referer)
        if (!headers.origin.isNullOrBlank()) b.header("Origin", headers.origin)
        if (!headers.cookies.isNullOrBlank()) b.header("Cookie", headers.cookies)
        return b
    }

    private inline fun executeWithHeaderFallback(
        url: String,
        headers: RequestHeaders,
        block: (Response) -> Unit
    ) {
        val req = buildRequest(url, headers).build()
        executeRawWithFallback(req, headers, block)
    }

    private inline fun executeRawWithFallback(
        reqWithCookies: Request,
        headers: RequestHeaders,
        block: (Response) -> Unit
    ) {
        client.newCall(reqWithCookies).execute().use { resp ->
            if ((resp.code == 401 || resp.code == 403) && !headers.cookies.isNullOrBlank()) {
                resp.close()
                // Retry without Cookie/Referer (mirrors Snagly extension's credentials 'include' -> 'omit' fallback)
                val cleanReq = reqWithCookies.newBuilder()
                    .removeHeader("Cookie")
                    .build()
                client.newCall(cleanReq).execute().use(block)
            } else {
                block(resp)
            }
        }
    }

    private fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        return if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "https://$t"
    }

    private fun originOf(url: String?): String? = runCatching {
        val u = Uri.parse(url.orEmpty())
        val port = if (u.port != -1 && u.port != 80 && u.port != 443) ":${u.port}" else ""
        "${u.scheme}://${u.host}$port"
    }.getOrNull()

    private fun titleFromUrl(url: String): String =
        Uri.parse(url).lastPathSegment
            ?.substringBeforeLast('.')
            ?.replace(Regex("[_-]+"), " ")
            ?.takeIf { it.isNotBlank() }
            ?: "Snagly Video"

    private fun extractHtmlTitle(html: String): String? =
        extractMeta(html, "og:title")
            ?: extractMeta(html, "twitter:title")
            ?: Regex("""<title>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(html)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotBlank() }

    private fun extractHtmlThumb(html: String, baseUrl: String): String? =
        (extractMeta(html, "og:image:secure_url")
            ?: extractMeta(html, "og:image")
            ?: extractMeta(html, "twitter:image"))
            ?.let { HlsDashParser.resolveRelative(baseUrl, it) }

    private fun extractMeta(html: String, property: String): String? {
        val p1 = Regex(
            """<meta[^>]+(?:property|name)=["']$property["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        val p2 = Regex(
            """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']$property["']""",
            RegexOption.IGNORE_CASE
        )
        return (p1.find(html) ?: p2.find(html))?.groupValues?.get(1)?.trim()
    }

    private fun unescapeHtml(raw: String): String = raw
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("\\u002F", "/", ignoreCase = true)
        .replace("\\x2F", "/", ignoreCase = true)
        .replace("\\/", "/")
        .replace("&amp;", "&")
}
