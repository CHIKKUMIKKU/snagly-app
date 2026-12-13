package com.snagly.app.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.snagly.app.data.BackgroundWebSniffer
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.FetchedVideoInfo
import com.snagly.app.domain.MediaStreamKind
import com.snagly.app.domain.Mp4BoxProbe
import com.snagly.app.domain.PlayerState
import com.snagly.app.domain.VideoQualityOption
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Play-Store-compliant In-App Browser with automatic background video & resolution detection.
 * Intercepts HLS (.m3u8), DASH (.mpd), and MP4 streams via WebView network + fetch/XHR hooks
 * without requiring manual URL copy-pasting or Accessibility permissions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    initialUrl: String?,
    onResolveCaptured: suspend (
        pageUrl: String,
        titleHint: String?,
        thumbHint: String?,
        captured: List<BackgroundWebSniffer.SniffedStream>,
        players: List<PlayerState>,
        onStage: (String) -> Unit
    ) -> Result<FetchedVideoInfo>,
    onEnqueueQuality: (FetchedVideoInfo, VideoQualityOption) -> Unit,
    onOpenDownloadsTab: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    var addressInput by remember {
        mutableStateOf(initialUrl?.takeIf { it.startsWith("http", true) } ?: "https://duckduckgo.com")
    }
    var currentPageUrl by remember { mutableStateOf(addressInput) }
    var pageTitle by remember { mutableStateOf<String?>(null) }
    var pageThumb by remember { mutableStateOf<String?>(null) }
    var blockedReason by remember { mutableStateOf<String?>(null) }
    var pageProgress by remember { mutableIntStateOf(0) }
    var isLoadingPage by remember { mutableStateOf(false) }

    val capturedStreams = remember { mutableStateListOf<BackgroundWebSniffer.SniffedStream>() }
    val playerStates = remember { ConcurrentHashMap<String, PlayerState>() }
    var selectedVideoIdx by remember { mutableIntStateOf(0) }

    var showSheet by remember { mutableStateOf(false) }
    var isResolvingSheet by remember { mutableStateOf(false) }
    var sheetStage by remember { mutableStateOf("Analyzing detected streams...") }
    var resolvedInfo by remember { mutableStateOf<FetchedVideoInfo?>(null) }
    var sheetError by remember { mutableStateOf<String?>(null) }
    var queuedNotice by remember { mutableStateOf<String?>(null) }

    fun recordStream(stream: BackgroundWebSniffer.SniffedStream, telemetry: Boolean = false) {
        if (BlockedSites.matchUrl(stream.url) != null ||
            BlockedSites.isAdNetworkHost(stream.url) ||
            BlockedSites.isAdOrPreviewUrl(stream.url) ||
            BlockedSites.isDrmUrl(stream.url)
        ) return
        // NOTE: video length is never used to drop a stream (a 1s or 10s main video is still a video).
        scope.launch {
            val idx = capturedStreams.indexOfFirst { it.url == stream.url }
            if (idx == -1) {
                capturedStreams.add(stream)
            } else {
                val prev = capturedStreams[idx]
                capturedStreams[idx] = prev.copy(
                    hintHeight = maxOf(prev.hintHeight, stream.hintHeight),
                    durationSec = maxOf(prev.durationSec, stream.durationSec),
                    isMainPlayer = if (telemetry) stream.isMainPlayer else (prev.isMainPlayer || stream.isMainPlayer),
                    inAdContext = if (telemetry) stream.inAdContext else prev.inAdContext,
                    isPlaying = if (telemetry) stream.isPlaying else prev.isPlaying,
                    areaPct = maxOf(prev.areaPct, stream.areaPct),
                    isPreviewLike = if (telemetry) stream.isPreviewLike else prev.isPreviewLike
                )
            }
        }
    }

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            val cookieMgr = CookieManager.getInstance()
            cookieMgr.setAcceptCookie(true)
            cookieMgr.setAcceptThirdPartyCookies(this, true)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                builtInZoomControls = true
                displayZoomControls = false
                setSupportMultipleWindows(true)
                userAgentString = BackgroundWebSniffer.DEFAULT_USER_AGENT
            }

            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun onMedia(jsonArrayStr: String) {
                        val ref = currentPageUrl
                        val cookies = runCatching { CookieManager.getInstance().getCookie(ref) }.getOrNull()
                        for (r in BackgroundWebSniffer.parseMediaReports(jsonArrayStr)) {
                            if (!r.url.startsWith("http", true)) continue
                            val directKind = r.forcedKind ?: BackgroundWebSniffer.classifyUrlKind(r.url)
                            // <video>.currentSrc is media even when the URL has no extension (token / stream endpoints)
                            val isExtless = directKind == null &&
                                (r.telemetry || BackgroundWebSniffer.isPotentialStreamEndpoint(r.url))
                            if (directKind == null && !isExtless) continue

                            recordStream(
                                BackgroundWebSniffer.SniffedStream(
                                    url = r.url,
                                    kind = directKind ?: MediaStreamKind.HLS,
                                    hintHeight = r.hintHeight.takeIf { it > 0 }
                                        ?: Mp4BoxProbe.inferResFromText(r.url),
                                    durationSec = r.durationSec,
                                    referer = ref,
                                    origin = originOf(ref),
                                    userAgent = BackgroundWebSniffer.DEFAULT_USER_AGENT,
                                    cookies = cookies,
                                    fromPlayer = r.fromPlayer,
                                    isMainPlayer = r.isMain,
                                    isExtensionlessEndpoint = isExtless,
                                    inAdContext = r.inAd,
                                    isPlaying = r.playing,
                                    areaPct = r.areaPct,
                                    isPreviewLike = r.preview
                                ),
                                telemetry = r.telemetry
                            )
                        }
                    }

                    @JavascriptInterface
                    fun onPlayers(jsonArrayStr: String) {
                        BackgroundWebSniffer.mergePlayerStates(
                            playerStates,
                            BackgroundWebSniffer.parsePlayerStates(jsonArrayStr)
                        )
                    }

                    @JavascriptInterface
                    fun onMeta(title: String?, thumb: String?) {
                        scope.launch {
                            if (!title.isNullOrBlank()) pageTitle = title.trim()
                            if (!thumb.isNullOrBlank() && thumb.startsWith("http", true)) pageThumb = thumb.trim()
                        }
                    }

                    @JavascriptInterface
                    fun onIframes(jsonArrayStr: String) {
                        // Handled automatically by VideoExtractor / BackgroundWebSniffer when resolving embeds
                    }
                },
                "SnaglyAndroid"
            )
            BackgroundWebSniffer.installDocumentStartHooks(this)

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    pageProgress = newProgress
                    isLoadingPage = newProgress in 1..99
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (!title.isNullOrBlank()) pageTitle = title
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) {
                        return true
                    }
                    // Block popunder / ad network redirects silently so user stays on streaming page
                    if (BlockedSites.isAdNetworkHost(target) || BlockedSites.isAdOrPreviewUrl(target)) {
                        return true
                    }
                    val safety = BlockedSites.evaluate(target)
                    if (safety.blocked) {
                        blockedReason = safety.reason
                        return true
                    }
                    blockedReason = null
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (!url.isNullOrBlank()) {
                        if (url != currentPageUrl) {
                            capturedStreams.clear()
                            playerStates.clear()
                            selectedVideoIdx = 0
                            resolvedInfo = null
                            queuedNotice = null
                            pageThumb = null
                        }
                        currentPageUrl = url
                        addressInput = url
                    }
                    isLoadingPage = true
                    view?.evaluateJavascript(BackgroundWebSniffer.INJECT_HOOK_JS, null)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    isLoadingPage = false
                    if (!url.isNullOrBlank()) {
                        currentPageUrl = url
                        addressInput = url
                    }
                    view?.evaluateJavascript(BackgroundWebSniffer.INJECT_HOOK_JS, null)
                    view?.evaluateJavascript(BackgroundWebSniffer.PROBE_DOM_JS, null)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val req = request ?: return null
                    val url = req.url?.toString().orEmpty()
                    if (url.isBlank()) return null

                    if (BlockedSites.isAdNetworkHost(url) || BlockedSites.isAdOrPreviewUrl(url)) {
                        return BackgroundWebSniffer.emptyBlockedResponse()
                    }
                    if (BlockedSites.matchUrl(url) != null || BlockedSites.isDrmUrl(url)) {
                        return null
                    }
                    if (!BackgroundWebSniffer.skipExtRegex.containsMatchIn(url)) {
                        val accept = req.requestHeaders["Accept"]?.lowercase().orEmpty()
                        val directKind = BackgroundWebSniffer.classifyUrlKind(url) ?: when {
                            accept.contains("mpegurl") -> MediaStreamKind.HLS
                            accept.contains("dash+xml") -> MediaStreamKind.DASH
                            else -> null
                        }
                        val isExtless = directKind == null && BackgroundWebSniffer.isPotentialStreamEndpoint(url)
                        if (directKind != null || isExtless) {
                            val ref = req.requestHeaders["Referer"] ?: req.requestHeaders["referer"] ?: currentPageUrl
                            val orig = req.requestHeaders["Origin"] ?: req.requestHeaders["origin"] ?: originOf(ref)
                            val ua = req.requestHeaders["User-Agent"] ?: req.requestHeaders["user-agent"]
                            val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                                ?: runCatching { CookieManager.getInstance().getCookie(ref) }.getOrNull()
                            recordStream(
                                BackgroundWebSniffer.SniffedStream(
                                    url = url,
                                    kind = directKind ?: MediaStreamKind.HLS,
                                    hintHeight = Mp4BoxProbe.inferResFromText(url),
                                    referer = ref,
                                    origin = orig,
                                    userAgent = ua,
                                    cookies = cookies,
                                    fromPlayer = true,
                                    isMainPlayer = directKind == MediaStreamKind.HLS || directKind == MediaStreamKind.DASH,
                                    isExtensionlessEndpoint = isExtless
                                )
                            )
                        }
                    }
                    return null
                }
            }

            loadUrl(addressInput)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("SnaglyAndroid")
                webView.destroy()
            }
        }
    }

    fun navigateTo(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val target = when {
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
            else -> "https://duckduckgo.com/?q=${Uri.encode(trimmed)}"
        }
        val safety = BlockedSites.evaluate(target)
        if (safety.blocked) {
            blockedReason = safety.reason
            return
        }
        blockedReason = null
        capturedStreams.clear()
        playerStates.clear()
        selectedVideoIdx = 0
        resolvedInfo = null
        queuedNotice = null
        addressInput = target
        webView.loadUrl(target)
    }

    fun openDownloadSheet() {
        webView.evaluateJavascript(BackgroundWebSniffer.PROBE_DOM_JS, null)
        showSheet = true
        isResolvingSheet = true
        sheetError = null
        queuedNotice = null
        selectedVideoIdx = 0
        sheetStage = "Checking ${capturedStreams.size} detected stream(s)..."
        scope.launch {
            val result = onResolveCaptured(
                currentPageUrl,
                pageTitle,
                pageThumb,
                capturedStreams.toList(),
                playerStates.values.toList()
            ) { stage ->
                sheetStage = stage
            }
            isResolvingSheet = false
            result.onSuccess { info ->
                resolvedInfo = info
            }.onFailure { err ->
                sheetError = err.message ?: "Play the video briefly in the browser, then tap Download again."
            }
        }
    }

    if (showSheet) {
        ModalBottomSheet(onDismissRequest = { showSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Detected Video Options",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (isResolvingSheet) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = sheetStage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                sheetError?.let { err ->
                    Text(text = err, color = Color(0xFFEF4444), style = MaterialTheme.typography.bodySmall)
                }
                queuedNotice?.let { ok ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = ok,
                            color = Color(0xFF22C55E),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                showSheet = false
                                onOpenDownloadsTab()
                            }
                        ) {
                            Text("View Queue")
                        }
                    }
                }
                resolvedInfo?.let { info ->
                    val allVideos = listOf(info.copy(alternatives = emptyList())) + info.alternatives
                    val activeInfo = allVideos[selectedVideoIdx.coerceIn(0, allVideos.lastIndex)]
                    Text(
                        text = info.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (allVideos.size > 1) {
                        Text(
                            text = "${allVideos.size} videos found on this page - pick the one you want:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            allVideos.forEachIndexed { i, v ->
                                FilterChip(
                                    selected = i == selectedVideoIdx,
                                    onClick = { selectedVideoIdx = i },
                                    label = { Text(describeVideo(i, v)) }
                                )
                            }
                        }
                    } else {
                        Text(
                            text = describeVideo(0, activeInfo),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = "Tap any resolution chip to start background download:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        activeInfo.qualities.forEach { option ->
                            AssistChip(
                                onClick = {
                                    onEnqueueQuality(activeInfo, option)
                                    queuedNotice = "Started ${option.label} download!"
                                },
                                label = { Text(option.label) }
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Address & Navigation Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(
                onClick = { if (webView.canGoBack()) webView.goBack() },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            IconButton(
                onClick = { if (webView.canGoForward()) webView.goForward() },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Forward")
            }
            OutlinedTextField(
                value = addressInput,
                onValueChange = { addressInput = it },
                singleLine = true,
                placeholder = { Text("Search or enter URL") },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        keyboard?.hide()
                        navigateTo(addressInput)
                    }
                ),
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = { webView.reload() },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Reload")
            }
        }

        if (isLoadingPage) {
            LinearProgressIndicator(
                progress = { pageProgress / 100f },
                modifier = Modifier.fillMaxWidth()
            )
        }

        blockedReason?.let { reason ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                shape = RoundedCornerShape(10.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF450A0A)),
                border = BorderStroke(1.dp, Color(0xFFEF4444))
            ) {
                Text(
                    text = reason,
                    color = Color(0xFFFCA5A5),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        Box(modifier = Modifier.weight(1f)) {
            AndroidView(
                factory = { webView },
                modifier = Modifier.fillMaxSize()
            )

            // Auto-detection Download Action Bar at bottom of browser viewport
            Button(
                onClick = { openDownloadSheet() },
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(14.dp)
            ) {
                Icon(Icons.Default.Download, contentDescription = "Download")
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (capturedStreams.isNotEmpty()) {
                        "Download (${capturedStreams.size} detected)"
                    } else {
                        "Detect Video"
                    },
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

private fun originOf(url: String?): String? = runCatching {
    val u = Uri.parse(url.orEmpty())
    val port = if (u.port != -1 && u.port != 80 && u.port != 443) ":${u.port}" else ""
    "${u.scheme}://${u.host}$port"
}.getOrNull()

/** Short human description of one detected video: "Best match | 0:10 | 1080p | HLS". */
internal fun describeVideo(index: Int, v: FetchedVideoInfo): String {
    val top = v.qualities.filter { !it.isAudioOnly }.maxByOrNull { it.height }
    val parts = ArrayList<String>()
    parts.add(if (index == 0) "Best match" else "Video ${index + 1}")
    if (v.durationSec > 0L) {
        val h = v.durationSec / 3600
        val m = (v.durationSec % 3600) / 60
        val sec = v.durationSec % 60
        parts.add(if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec))
    }
    top?.let {
        if (it.height > 0) parts.add("${it.height}p")
        parts.add(when (it.kind) {
            MediaStreamKind.HLS -> "HLS"
            MediaStreamKind.DASH -> "DASH"
            else -> "MP4"
        })
    }
    v.tag?.let { parts.add(it) }
    return parts.joinToString(" | ")
}
