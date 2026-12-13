package com.snagly.app.data

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.FetchedVideoInfo
import com.snagly.app.domain.HlsDashParser
import com.snagly.app.domain.JsUnpacker
import com.snagly.app.domain.MediaStreamKind
import com.snagly.app.domain.PlayerState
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
import kotlin.math.abs

/**
 * Multi-layer video detector & main-stream selector ported from Snagly Chrome extension:
 * 1. Direct / extensionless endpoint inspection (Magic-byte & Content-Type sniffing, HLS master + sibling lookup, DASH, MP4 moov/tkhd + sibling tiers)
 * 2. HTML + JsUnpacker (Dean Edwards p.a.c.k.e.r + atob Base64 + config URLs) + multi-level embed iframe traversal + Vimeo + KVS
 * 3. Headless BackgroundWebSniffer with VAST/ad network blocking, center-tap activation, and recursive iframe sniffing (e.g., westream.watch)
 * 4. Candidate scoring (Detect.scoreCandidate / PPHLS.scoreBulkCandidate) to discard 15s pre-roll ads & pick the real main video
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

    private companion object {
        // Real video files can be tiny (a 1-2 second clip is only a few KB). Anything with a valid container
        // header is accepted; this only filters out empty / error responses.
        const val MIN_MEDIA_BYTES = 4_096L
    }

    private data class RequestHeaders(
        val referer: String? = null,
        val origin: String? = null,
        val userAgent: String = BackgroundWebSniffer.DEFAULT_USER_AGENT,
        val cookies: String? = null
    )

    private data class CandidateProbe(
        val info: FetchedVideoInfo,
        val cand: BackgroundWebSniffer.SniffedStream,
        val maxBytes: Long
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
                isExtensionless = false,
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
        onStage?.invoke("Scanning webpage & unpacked scripts...")
        var pageTitle: String? = null
        var pageThumb: String? = null
        var finalPageUrl = trimmedUrl
        var htmlBody = ""
        val discovered = mutableListOf<BackgroundWebSniffer.SniffedStream>()
        val discoveredIframes = LinkedHashSet<String>()

        var earlyResult: FetchedVideoInfo? = null
        val playerMap = HashMap<String, PlayerState>()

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
                        htmlBody = resp.body?.string().orEmpty().take(700_000)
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

            // 2a. Vimeo config resolver
            val vimeoInfo = tryResolveVimeo(finalPageUrl, htmlBody, pageTitle ?: fallbackTitle, pageThumb)
            if (vimeoInfo != null) return@withContext vimeoInfo

            // 2b. KVS obfuscated function/0/... video decoder
            discovered.addAll(extractKvsCandidates(htmlBody, finalPageUrl, initialHeaders))

            // 2c. HTML + JsUnpacker (p.a.c.k.e.r + atob + config fields + multi-attr iframes)
            val packedHints = extractFromHtmlAndUnpacker(htmlBody, finalPageUrl, initialHeaders)
            discovered.addAll(packedHints.first)
            discoveredIframes.addAll(packedHints.second)

            // 2d. ALWAYS inspect embed iframes statically (even if top page had partial MP4/pre-roll clips)
            if (!hasConfirmedMainStream(discovered) && discoveredIframes.isNotEmpty()) {
                val iframeVimeo = inspectStaticIframesRecursive(
                    iframes = discoveredIframes.toList(),
                    parentUrl = finalPageUrl,
                    baseHeaders = initialHeaders,
                    titleHint = pageTitle ?: fallbackTitle,
                    thumbHint = pageThumb,
                    discoveredOut = discovered,
                    iframesOut = discoveredIframes,
                    visited = HashSet(listOf(finalPageUrl)),
                    depth = 0
                )
                if (iframeVimeo != null) return@withContext iframeVimeo
            }
        }

        // 3. Headless Background WebView Sniffer (handles JS players, cross-origin embed iframes, extensionless HLS endpoints)
        if (context != null && !hasConfirmedMainStream(discovered)) {
            onStage?.invoke("Running background player detector...")
            val sniffed = BackgroundWebSniffer.sniffPage(
                context = context,
                pageUrl = finalPageUrl,
                maxWaitMs = 15_000L,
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
            discoveredIframes.addAll(sniffed.iframes)
            BackgroundWebSniffer.mergePlayerStates(playerMap, sniffed.players)

            // 3b. Cross-origin iframe recursion in WebView (essential for westream.watch & multi-embed wrappers)
            if (!hasConfirmedMainStream(discovered) && discoveredIframes.isNotEmpty()) {
                val visitedIframes = HashSet<String>(listOf(finalPageUrl))
                val firstLevelIframes = discoveredIframes.filter { it !in visitedIframes }.take(3)
                for (iframeUrl in firstLevelIframes) {
                    if (!visitedIframes.add(iframeUrl)) continue
                    onStage?.invoke("Inspecting embedded player...")
                    val subSniff = BackgroundWebSniffer.sniffPage(
                        context = context,
                        pageUrl = iframeUrl,
                        maxWaitMs = 13_000L,
                        referer = finalPageUrl,
                        onStage = onStage
                    )
                    discovered.addAll(subSniff.streams)
                    BackgroundWebSniffer.mergePlayerStates(playerMap, subSniff.players)

                    if (!hasConfirmedMainStream(discovered) && subSniff.iframes.isNotEmpty()) {
                        for (nestedIframe in subSniff.iframes.take(2)) {
                            if (!visitedIframes.add(nestedIframe)) continue
                            onStage?.invoke("Inspecting nested stream frame...")
                            val deepSniff = BackgroundWebSniffer.sniffPage(
                                context = context,
                                pageUrl = nestedIframe,
                                maxWaitMs = 12_000L,
                                referer = iframeUrl,
                                onStage = onStage
                            )
                            discovered.addAll(deepSniff.streams)
                            BackgroundWebSniffer.mergePlayerStates(playerMap, deepSniff.players)
                            if (hasConfirmedMainStream(discovered)) break
                        }
                    }
                    if (hasConfirmedMainStream(discovered)) break
                }
            }
        }

        // 4. Deduplicate & rank candidates before network resolution
        val uniqueCandidates = prepareCandidatesForProbing(discovered)
        if (uniqueCandidates.isEmpty()) {
            throw IllegalStateException("No downloadable non-DRM video streams detected on this page.")
        }

        onStage?.invoke("Checking video resolutions & filtering ads...")
        val resolvedProbes = probeCandidatesConcurrently(
            candidates = uniqueCandidates,
            defaultReferer = finalPageUrl,
            defaultCookies = initialHeaders.cookies,
            titleHint = pageTitle ?: fallbackTitle
        )

        if (resolvedProbes.isEmpty()) {
            throw IllegalStateException("Detected stream links could not be verified or returned access errors.")
        }

        buildBestMainVideoInfo(
            probes = resolvedProbes,
            players = playerMap.values.toList(),
            pageUrl = finalPageUrl,
            title = (pageTitle ?: fallbackTitle).ifBlank { "Snagly Video" },
            thumbnailUrl = pageThumb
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
        players: List<PlayerState> = emptyList(),
        onStage: ((String) -> Unit)? = null
    ): FetchedVideoInfo = withContext(Dispatchers.IO) {
        val safety = BlockedSites.evaluate(pageUrl)
        if (safety.blocked) {
            throw SafetyBlockedException(safety.reason ?: "URL blocked by Snagly safety rules.")
        }

        val fallbackTitle = titleHint?.takeIf { it.isNotBlank() } ?: titleFromUrl(pageUrl)
        val pageCookies = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()

        val unique = prepareCandidatesForProbing(captured)
        if (unique.isEmpty()) {
            return@withContext fetchMetadata(pageUrl, onStage)
        }

        onStage?.invoke("Checking ${unique.size} detected stream(s)...")
        val resolvedProbes = probeCandidatesConcurrently(
            candidates = unique,
            defaultReferer = pageUrl,
            defaultCookies = pageCookies,
            titleHint = fallbackTitle
        )

        if (resolvedProbes.isEmpty()) {
            return@withContext fetchMetadata(pageUrl, onStage)
        }

        // Only re-scan when everything the browser caught looks like an ad / trailer / hover preview
        // (judged by page context, never by how long the video is).
        val onlyWeak = resolvedProbes.all { BackgroundWebSniffer.isWeakContext(it.cand) } &&
            players.none { !it.inAd && !it.previewLike && it.durationSec > 0L }
        if (onlyWeak) {
            val fallbackScan = runCatching { fetchMetadata(pageUrl, onStage) }.getOrNull()
            if (fallbackScan != null) {
                return@withContext fallbackScan.copy(
                    alternatives = (fallbackScan.alternatives + buildBestMainVideoInfo(
                        probes = resolvedProbes,
                        players = players,
                        pageUrl = pageUrl,
                        title = fallbackTitle,
                        thumbnailUrl = thumbHint
                    ).let { listOf(it.copy(alternatives = emptyList())) + it.alternatives }).distinctBy { alt ->
                        alt.qualities.firstOrNull()?.streamUrl
                    }.take(6)
                )
            }
        }

        buildBestMainVideoInfo(
            probes = resolvedProbes,
            players = players,
            pageUrl = pageUrl,
            title = fallbackTitle,
            thumbnailUrl = thumbHint
        )
    }

    private fun prepareCandidatesForProbing(
        discovered: List<BackgroundWebSniffer.SniffedStream>
    ): List<BackgroundWebSniffer.SniffedStream> {
        return discovered
            .filter {
                BlockedSites.matchUrl(it.url) == null &&
                    !BlockedSites.isAdNetworkHost(it.url) &&
                    !BlockedSites.isAdOrPreviewUrl(it.url) &&
                    !BlockedSites.isDrmUrl(it.url) &&
                    !BackgroundWebSniffer.skipExtRegex.containsMatchIn(it.url)
            }
            .sortedWith(
                compareByDescending<BackgroundWebSniffer.SniffedStream> { !BackgroundWebSniffer.isWeakContext(it) }
                    .thenByDescending { it.isPlaying }
                    .thenByDescending {
                        !it.isExtensionlessEndpoint && (it.kind == MediaStreamKind.HLS || it.kind == MediaStreamKind.DASH)
                    }
                    .thenByDescending { it.isMainPlayer }
                    .thenByDescending { it.areaPct }
                    .thenByDescending { it.fromPlayer }
                    .thenByDescending { it.hintHeight }
            )
            .distinctBy { it.url }
            .take(16)
    }

    private suspend fun probeCandidatesConcurrently(
        candidates: List<BackgroundWebSniffer.SniffedStream>,
        defaultReferer: String,
        defaultCookies: String?,
        titleHint: String
    ): List<CandidateProbe> = coroutineScope {
        val mp4Count = candidates.count { it.kind == MediaStreamKind.MP4 && !it.isExtensionlessEndpoint }
        candidates.map { cand ->
            async {
                val hdrs = RequestHeaders(
                    referer = cand.referer ?: defaultReferer,
                    origin = cand.origin ?: originOf(cand.referer ?: defaultReferer),
                    userAgent = cand.userAgent ?: BackgroundWebSniffer.DEFAULT_USER_AGENT,
                    cookies = cand.cookies ?: defaultCookies
                )
                val info = probeSingleCandidate(
                    url = cand.url,
                    forcedKind = if (cand.isExtensionlessEndpoint) null else cand.kind,
                    isExtensionless = cand.isExtensionlessEndpoint,
                    hintHeight = cand.hintHeight,
                    headers = hdrs,
                    titleHint = titleHint,
                    probeSiblingTiers = cand.kind == MediaStreamKind.MP4 && mp4Count <= 1
                ) ?: return@async null

                val enriched = enrichHlsDuration(info, hdrs)
                val adjustedDur = if (enriched.durationSec > 0L) enriched.durationSec else cand.durationSec
                val finalInfo = if (adjustedDur != enriched.durationSec) enriched.copy(durationSec = adjustedDur) else enriched
                val maxBytes = finalInfo.qualities.filter { !it.isAudioOnly }.maxOfOrNull { it.estimatedBytes } ?: 0L
                CandidateProbe(finalInfo, cand, maxBytes)
            }
        }.awaitAll().filterNotNull()
    }

    /**
     * HLS master playlists carry no duration. Read the lightest variant playlist once so we know the
     * real length of the stream (needed to match it with the <video> element that is actually playing).
     */
    private fun enrichHlsDuration(info: FetchedVideoInfo, headers: RequestHeaders): FetchedVideoInfo {
        if (info.durationSec > 0L) return info
        val variant = info.qualities
            .filter { !it.isAudioOnly && it.kind == MediaStreamKind.HLS }
            .minByOrNull { if (it.bitrateBps > 0L) it.bitrateBps else Long.MAX_VALUE }
            ?: return info
        val text = runCatching { fetchTextWithHeaders(variant.streamUrl, headers) }.getOrNull() ?: return info
        if (!text.trimStart().startsWith("#EXTM3U", ignoreCase = true)) return info
        var total = 0.0
        Regex("""#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""").findAll(text).forEach {
            total += it.groupValues[1].toDoubleOrNull() ?: 0.0
        }
        if (total <= 0.0) return info
        val live = !text.contains("#EXT-X-ENDLIST", ignoreCase = true)
        val secs = if (total < 1.0) 1L else Math.round(total)
        return info.copy(durationSec = secs, isLive = info.isLive || live)
    }

    private data class ScoredProbe(val probe: CandidateProbe, val score: Double, val matchedPlayer: Boolean)

    /** The <video> element that is really being watched (not an ad box, not a hover preview). */
    private fun pickMainPlayer(players: List<PlayerState>): PlayerState? {
        return players
            .filter { p ->
                !p.inAd && !p.previewLike &&
                    !BlockedSites.isAdNetworkHost(p.frameUrl) && !BlockedSites.isAdNetworkHost(p.url) &&
                    (p.durationSec > 0L || p.heightPx > 0)
            }
            .maxWithOrNull(
                compareBy<PlayerState> { it.playing }
                    .thenBy { it.playedSec > 0.5 }
                    .thenBy { it.areaPct }
                    .thenBy { it.playedSec }
            )
    }

    private fun scoreProbe(p: CandidateProbe, mainPlayer: PlayerState?): ScoredProbe {
        val c = p.cand
        val dur = p.info.durationSec
        val videoOpts = p.info.qualities.filter { !it.isAudioOnly }
        val topOpt = videoOpts.maxByOrNull { it.height }
        val adaptive = videoOpts.any { it.kind == MediaStreamKind.HLS || it.kind == MediaStreamKind.DASH }

        var score = 0.0
        var matched = false

        if (mainPlayer != null) {
            val pu = mainPlayer.url
            if (!pu.isNullOrBlank()) {
                val sameUrl = pu == c.url || (stemKey(pu).isNotEmpty() && stemKey(pu) == stemKey(c.url))
                if (sameUrl) {
                    score += 1200.0
                    matched = true
                }
            }
            if (dur > 0L && mainPlayer.durationSec > 0L) {
                val tol = maxOf(2L, (mainPlayer.durationSec * 0.03).toLong())
                if (abs(dur - mainPlayer.durationSec) <= tol) {
                    score += 900.0
                    matched = true
                } else if (!matched) {
                    score -= 150.0
                }
            }
        }

        // Context from the page (ad container / hover preview / visible big player) decides, NOT the length.
        if (c.inAdContext) score -= 2500.0
        if (c.isPreviewLike) score -= 700.0
        if (BlockedSites.isSoftPreviewHint(c.url)) score -= 700.0
        if (c.isPlaying) score += 260.0
        if (c.isMainPlayer) score += 220.0
        if (c.fromPlayer) score += 80.0
        score += minOf(c.areaPct, 100) * 3.0
        if (adaptive) score += 180.0
        if (videoOpts.size >= 2) score += 140.0
        if ((topOpt?.height ?: 0) >= 720) score += 40.0
        if (p.info.isLive) score -= 40.0

        // Tiny tie-breakers only (log scale, so 1 hour vs 10 seconds is worth ~30 points, not thousands)
        if (dur > 0L) score += Math.log(1.0 + dur) * 6.0
        score += minOf(p.maxBytes / 1_000_000.0, 100.0) * 0.2
        return ScoredProbe(p, score, matched)
    }

    private fun sameVideo(a: ScoredProbe, b: ScoredProbe): Boolean {
        if (a === b) return true
        val sa = stemKey(a.probe.cand.url)
        val sb = stemKey(b.probe.cand.url)
        if (sa.isNotEmpty() && sa == sb) return true
        val da = a.probe.info.durationSec
        val db = b.probe.info.durationSec
        val hostA = BlockedSites.rootHost(Uri.parse(a.probe.cand.url).host)
        val hostB = BlockedSites.rootHost(Uri.parse(b.probe.cand.url).host)
        return da > 0L && db > 0L && abs(da - db) <= 1L &&
            a.probe.cand.kind == b.probe.cand.kind && hostA == hostB &&
            !a.probe.cand.inAdContext && !b.probe.cand.inAdContext
    }

    private fun mergeGroup(group: List<ScoredProbe>, pageUrl: String, title: String, thumb: String?, playerHeight: Int): FetchedVideoInfo {
        val leader = group.first()
        val allOpts = group.flatMap { it.probe.info.qualities }
        val rawVideo = allOpts.filter { !it.isAudioOnly }
        // Single-quality streams whose height is only a guess get the REAL decoded height from the player
        val fixedVideo = if (playerHeight > 0 && rawVideo.size == 1 && (rawVideo[0].id == "hls_auto" || rawVideo[0].label == "MP4")) {
            val h = Mp4BoxProbe.snapTier(playerHeight)
            listOf(rawVideo[0].copy(height = h, label = Mp4BoxProbe.labelForHeight(h)))
        } else rawVideo

        val videoOpts = fixedVideo
            .sortedWith(
                compareByDescending<VideoQualityOption> { if (it.kind == MediaStreamKind.HLS || it.kind == MediaStreamKind.DASH) 1 else 0 }
                    .thenByDescending { it.height }
                    .thenByDescending { it.bitrateBps }
                    .thenByDescending { it.estimatedBytes }
            )
            .distinctBy { "${it.label}_${it.kind}" }

        val bestAudio = allOpts.firstOrNull { it.isAudioOnly }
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
        val qualities = if (bestAudio != null) videoOpts + bestAudio else videoOpts
        val dur = group.maxOfOrNull { it.probe.info.durationSec } ?: leader.probe.info.durationSec
        val isLive = leader.probe.info.isLive && qualities.none { !it.isAudioOnly && it.kind == MediaStreamKind.MP4 }
        val tag = when {
            leader.probe.cand.inAdContext -> "Looks like an ad"
            leader.probe.cand.isPreviewLike || BlockedSites.isSoftPreviewHint(leader.probe.cand.url) -> "Preview / trailer"
            else -> null
        }
        return FetchedVideoInfo(
            pageUrl = pageUrl,
            title = title,
            thumbnailUrl = thumb,
            durationSec = dur,
            qualities = qualities,
            isLive = isLive,
            matchedPlayer = leader.matchedPlayer,
            tag = tag
        )
    }

    /**
     * Picks the real video and keeps everything else as selectable alternatives.
     * Rules: (1) video LENGTH never rejects a candidate, (2) the <video> element that is actually playing
     * (matched by URL or by real duration) wins, (3) ads / hover previews / trailers are ranked lower,
     * never deleted, so a wrong guess is always one tap away from being fixed.
     */
    private fun buildBestMainVideoInfo(
        probes: List<CandidateProbe>,
        players: List<PlayerState>,
        pageUrl: String,
        title: String,
        thumbnailUrl: String?
    ): FetchedVideoInfo {
        val mainPlayer = pickMainPlayer(players)
        val scored = probes.map { scoreProbe(it, mainPlayer) }.sortedByDescending { it.score }

        val groups = ArrayList<MutableList<ScoredProbe>>()
        for (sp in scored) {
            val home = groups.firstOrNull { g -> sameVideo(g.first(), sp) }
            if (home != null) home.add(sp) else groups.add(mutableListOf(sp))
        }

        val playerHeight = mainPlayer?.heightPx ?: 0
        val infos = groups.mapIndexed { idx, g ->
            mergeGroup(g, pageUrl, title, thumbnailUrl, if (idx == 0) playerHeight else 0)
        }
        val main = infos.first()
        return main.copy(alternatives = infos.drop(1).take(6))
    }

    private fun stemKey(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val seg = path.substringAfterLast('/')
        return seg.substringBeforeLast('.')
            .replace(Regex("""(?:_|\-|\.)?(?:2160|1440|1080|720|480|360|240)p?""", RegexOption.IGNORE_CASE), "")
            .lowercase()
    }

    private fun hasConfirmedMainStream(list: List<BackgroundWebSniffer.SniffedStream>): Boolean {
        return list.any { s ->
            !BackgroundWebSniffer.isWeakContext(s) &&
                !BlockedSites.isAdOrPreviewUrl(s.url) &&
                !BlockedSites.isAdNetworkHost(s.url) &&
                (s.isMainPlayer || s.isPlaying ||
                    (!s.isExtensionlessEndpoint && (s.kind == MediaStreamKind.HLS || s.kind == MediaStreamKind.DASH)))
        }
    }

    private fun inspectStaticIframesRecursive(
        iframes: List<String>,
        parentUrl: String,
        baseHeaders: RequestHeaders,
        titleHint: String,
        thumbHint: String?,
        discoveredOut: MutableList<BackgroundWebSniffer.SniffedStream>,
        iframesOut: MutableSet<String>,
        visited: MutableSet<String>,
        depth: Int
    ): FetchedVideoInfo? {
        if (depth >= 2) return null
        for (iframeUrl in iframes.take(3)) {
            if (!visited.add(iframeUrl)) continue
            var iframeVimeo: FetchedVideoInfo? = null
            var nestedIframes: List<String> = emptyList()
            runCatching {
                val iframeHeaders = baseHeaders.copy(referer = parentUrl, origin = originOf(parentUrl))
                executeWithHeaderFallback(iframeUrl, iframeHeaders) { iResp ->
                    if (!iResp.isSuccessful) return@executeWithHeaderFallback
                    val iFinal = iResp.request.url.toString()
                    val ct = iResp.header("Content-Type").orEmpty().lowercase()
                    if (ct.contains("mpegurl") || ct.contains("dash+xml") || ct.startsWith("video/")) {
                        discoveredOut.add(
                            BackgroundWebSniffer.SniffedStream(
                                url = iFinal,
                                kind = when {
                                    ct.contains("mpegurl") -> MediaStreamKind.HLS
                                    ct.contains("dash+xml") -> MediaStreamKind.DASH
                                    else -> MediaStreamKind.MP4
                                },
                                referer = parentUrl,
                                origin = originOf(parentUrl),
                                userAgent = iframeHeaders.userAgent,
                                cookies = iframeHeaders.cookies,
                                fromPlayer = true,
                                isMainPlayer = true
                            )
                        )
                        return@executeWithHeaderFallback
                    }
                    val iHtml = iResp.body?.string().orEmpty().take(500_000)
                    if (iHtml.isNotBlank()) {
                        val vimeoEmbed = tryResolveVimeo(iFinal, iHtml, titleHint, thumbHint)
                        if (vimeoEmbed != null) {
                            iframeVimeo = vimeoEmbed
                            return@executeWithHeaderFallback
                        }
                        discoveredOut.addAll(extractKvsCandidates(iHtml, iFinal, iframeHeaders))
                        val hints = extractFromHtmlAndUnpacker(iHtml, iFinal, iframeHeaders)
                        discoveredOut.addAll(hints.first)
                        nestedIframes = hints.second
                        iframesOut.addAll(nestedIframes)
                    }
                }
            }
            if (iframeVimeo != null) return iframeVimeo
            if (!hasConfirmedMainStream(discoveredOut) && nestedIframes.isNotEmpty()) {
                val deepVimeo = inspectStaticIframesRecursive(
                    iframes = nestedIframes,
                    parentUrl = iframeUrl,
                    baseHeaders = baseHeaders,
                    titleHint = titleHint,
                    thumbHint = thumbHint,
                    discoveredOut = discoveredOut,
                    iframesOut = iframesOut,
                    visited = visited,
                    depth = depth + 1
                )
                if (deepVimeo != null) return deepVimeo
            }
        }
        return null
    }

    private suspend fun probeSingleCandidate(
        url: String,
        forcedKind: MediaStreamKind?,
        isExtensionless: Boolean,
        hintHeight: Int,
        headers: RequestHeaders,
        titleHint: String,
        probeSiblingTiers: Boolean
    ): FetchedVideoInfo? = runCatching {
        if (isExtensionless || forcedKind == null) {
            return@runCatching probeExtensionlessEndpoint(url, hintHeight, headers, titleHint, probeSiblingTiers)
        }
        when (forcedKind) {
            MediaStreamKind.HLS -> {
                val text = fetchTextWithHeaders(url, headers) ?: return null
                if (!text.trimStart().startsWith("#EXTM3U", ignoreCase = true)) return null
                parseHlsWithMasterLookup(url, text, titleHint, headers, hintHeight)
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

    /**
     * Inspects extensionless streaming URLs (e.g. `/hls/token`, `/master.txt`, `/playlist?id=...`)
     * by checking `Content-Type` and the first 64 KB of body/magic bytes.
     */
    private suspend fun probeExtensionlessEndpoint(
        url: String,
        hintHeight: Int,
        headers: RequestHeaders,
        titleHint: String,
        probeSiblingTiers: Boolean
    ): FetchedVideoInfo? {
        var resolvedKind: MediaStreamKind? = null
        var textBody: String? = null
        var actualUrl = url
        var totalSize = 0L

        val req = buildRequest(url, headers).header("Range", "bytes=0-65535").build()
        executeRawWithFallback(req, headers) { resp ->
            actualUrl = resp.request.url.toString()
            if (BlockedSites.matchUrl(actualUrl) != null || BlockedSites.isAdNetworkHost(actualUrl)) {
                throw SafetyBlockedException("Blocked domain.")
            }
            if (!resp.isSuccessful && resp.code != 206) return@executeRawWithFallback

            val ct = resp.header("Content-Type").orEmpty().lowercase()
            if (ct.contains("text/html") || ct.contains("application/javascript") ||
                ct.contains("text/css") || ct.startsWith("image/")
            ) {
                return@executeRawWithFallback
            }

            val cr = resp.header("Content-Range").orEmpty()
            totalSize = Regex("""/(\d+)\s*$""").find(cr)?.groupValues?.get(1)?.toLongOrNull()
                ?: resp.header("Content-Length")?.toLongOrNull() ?: 0L

            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) return@executeRawWithFallback

            val headAscii = String(bytes, 0, minOf(bytes.size, 2048), Charsets.UTF_8).trimStart()
            when {
                ct.contains("mpegurl") || headAscii.startsWith("#EXTM3U", ignoreCase = true) -> {
                    resolvedKind = MediaStreamKind.HLS
                    // If ranged response truncated the playlist, fetch full text
                    val full = if (resp.code == 206) fetchTextWithHeaders(actualUrl, headers) else String(bytes, Charsets.UTF_8)
                    textBody = full
                }
                ct.contains("dash+xml") || headAscii.contains("<MPD", ignoreCase = true) -> {
                    resolvedKind = MediaStreamKind.DASH
                    textBody = if (resp.code == 206) fetchTextWithHeaders(actualUrl, headers) else String(bytes, Charsets.UTF_8)
                }
                ct.startsWith("video/") || looksLikeMp4OrWebmMagic(bytes) -> {
                    if (totalSize == 0L || totalSize >= MIN_MEDIA_BYTES) {
                        resolvedKind = MediaStreamKind.MP4
                    }
                }
            }
        }

        return when (resolvedKind) {
            MediaStreamKind.HLS -> {
                val txt = textBody ?: return null
                if (!txt.trimStart().startsWith("#EXTM3U", true)) return null
                parseHlsWithMasterLookup(actualUrl, txt, titleHint, headers, hintHeight)
            }
            MediaStreamKind.DASH -> {
                val xml = textBody ?: return null
                if (!xml.contains("<MPD", true)) return null
                HlsDashParser.parseDashMpd(
                    mpdUrl = actualUrl,
                    xml = xml,
                    titleHint = titleHint,
                    referer = headers.referer,
                    origin = headers.origin,
                    userAgent = headers.userAgent,
                    cookies = headers.cookies
                )
            }
            MediaStreamKind.MP4 -> {
                probeDirectMp4(actualUrl, titleHint, headers, totalSize, hintHeight, probeSiblingTiers)
            }
            else -> null
        }
    }

    private fun looksLikeMp4OrWebmMagic(bytes: ByteArray): Boolean {
        if (bytes.size >= 8 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
        ) return true
        // EBML / WebM header 0x1A 0x45 0xDF 0xA3
        if (bytes.size >= 4 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
        ) return true
        return false
    }

    private fun parseHlsWithMasterLookup(
        playlistUrl: String,
        body: String,
        titleHint: String,
        headers: RequestHeaders,
        hintHeight: Int = 0
    ): FetchedVideoInfo {
        if (HlsDashParser.isHlsMaster(body)) {
            return HlsDashParser.parseHlsMasterOrMedia(
                manifestUrl = playlistUrl,
                body = body,
                titleHint = titleHint,
                referer = headers.referer,
                origin = headers.origin,
                userAgent = headers.userAgent,
                cookies = headers.cookies,
                hintHeight = hintHeight
            )
        }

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
                    cookies = headers.cookies,
                    hintHeight = hintHeight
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
            cookies = headers.cookies,
            hintHeight = hintHeight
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
            if (BlockedSites.matchUrl(actualUrl) != null || BlockedSites.isAdNetworkHost(actualUrl)) {
                throw SafetyBlockedException("Blocked domain.")
            }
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
            if (totalSize in 1 until MIN_MEDIA_BYTES) {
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

        val finalHeight = Mp4BoxProbe.snapTier(if (detectedH > 0) detectedH else 720)
        val primaryOpt = VideoQualityOption(
            id = "mp4_${finalHeight}",
            label = if (detectedH > 0) Mp4BoxProbe.labelForHeight(finalHeight) else "MP4",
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

        if (probeSiblings) {
            val siblingUrls = buildSiblingMp4Urls(actualUrl, finalHeight)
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
                                        val head = r.body?.bytes() ?: ByteArray(0)
                                        // A real sibling tier must start with an MP4/WebM header (CDNs often answer 200 for any URL)
                                        if ((sibSize == 0L || sibSize >= MIN_MEDIA_BYTES) && looksLikeMp4OrWebmMagic(head)) ok = true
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

    private fun buildSiblingMp4Urls(url: String, existingTier: Int): List<Pair<Int, String>> {
        val tiers = listOf(2160, 1440, 1080, 720, 480, 360)
        val match = Regex("""(?<![0-9])(2160|1440|1080|720|480|360|240)(p?)(?![0-9])""", RegexOption.IGNORE_CASE)
            .findAll(url).lastOrNull() ?: return emptyList()
        val pSuffix = match.groupValues[2]
        return tiers.filter { it != existingTier }.map { t ->
            t to url.replaceRange(match.range, "$t$pSuffix")
        }
    }

    private fun extractFromHtmlAndUnpacker(
        rawHtml: String,
        baseUrl: String,
        headers: RequestHeaders
    ): Pair<List<BackgroundWebSniffer.SniffedStream>, List<String>> {
        val clean = JsUnpacker.unescapeScriptText(rawHtml)
        val packedHints = JsUnpacker.extractPackedAndConfigUrls(rawHtml, baseUrl)
        val results = mutableListOf<BackgroundWebSniffer.SniffedStream>()
        val seen = HashSet<String>()

        fun addUrl(raw: String, hint: String = "", fromPlayer: Boolean = false) {
            val abs = HlsDashParser.resolveRelative(baseUrl, raw)
            if (!abs.startsWith("http", true) || !seen.add(abs)) return
            if (BlockedSites.isAdNetworkHost(abs) || BlockedSites.isAdOrPreviewUrl(abs) ||
                BlockedSites.matchUrl(abs) != null || BlockedSites.isDrmUrl(abs)
            ) return
            val directKind = BackgroundWebSniffer.classifyUrlKind(abs)
            val isExtless = directKind == null && BackgroundWebSniffer.isPotentialStreamEndpoint(abs)
            if (directKind == null && !isExtless) return
            results.add(
                BackgroundWebSniffer.SniffedStream(
                    url = abs,
                    kind = directKind ?: MediaStreamKind.HLS,
                    hintHeight = Mp4BoxProbe.inferResFromText(abs, hint),
                    referer = baseUrl,
                    origin = originOf(baseUrl),
                    userAgent = headers.userAgent,
                    cookies = headers.cookies,
                    fromPlayer = fromPlayer,
                    isMainPlayer = directKind == MediaStreamKind.HLS || directKind == MediaStreamKind.DASH,
                    isExtensionlessEndpoint = isExtless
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

        // URLs extracted from JsUnpacker (packed JS + atob Base64 + config keys + scripts)
        for ((url, ctx) in packedHints.mediaUrls) {
            val hint = Regex("""(?:label|quality|res|height|size)["']?\s*[:=]\s*["']?([^"',}\]]{1,20})""", RegexOption.IGNORE_CASE)
                .find(ctx)?.groupValues?.get(1).orEmpty()
            addUrl(url, hint, fromPlayer = true)
        }

        // Relative /path/video.m3u8 or .mp4 inside quotes
        Regex("""["']((?:/|\./)[^"'\s<>\\()]+?\.(?:m3u8|mpd|mp4|webm|m4v|mov)(?:\?[^"'\s<>\\()]*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(clean).forEach { m ->
                addUrl(m.groupValues[1], "", fromPlayer = true)
            }

        return results to packedHints.iframeUrls
    }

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
                        fromPlayer = true,
                        isMainPlayer = true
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
            abs((digits.substring(0, half).toLongOrNull() ?: 0L) - (digits.substring(half).toLongOrNull() ?: 0L)).toString()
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
            .find(JsUnpacker.unescapeScriptText(html))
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
}
