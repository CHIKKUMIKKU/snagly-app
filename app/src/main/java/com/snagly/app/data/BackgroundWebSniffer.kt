package com.snagly.app.data

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.MediaStreamKind
import com.snagly.app.domain.Mp4BoxProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Headless background WebView network + JS sniffer (port of Snagly Chrome extension's
 * webRequest + MAIN-world fetch/XHR/video hooks + pageProbe + VAST/ad network blocker).
 * Captures dynamic HLS, DASH, MP4/WebM, extensionless CDN endpoints, and nested embed iframes
 * along with exact Referer, Origin, User-Agent, and Cookie headers required by CDNs.
 */
object BackgroundWebSniffer {

    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    data class SniffedStream(
        val url: String,
        val kind: MediaStreamKind,
        val hintHeight: Int = 0,
        val durationSec: Long = 0L,
        val referer: String? = null,
        val origin: String? = null,
        val userAgent: String? = null,
        val cookies: String? = null,
        val fromPlayer: Boolean = false,
        val isMainPlayer: Boolean = false,
        val isExtensionlessEndpoint: Boolean = false
    )

    data class SniffResult(
        val finalPageUrl: String,
        val title: String?,
        val thumbnailUrl: String?,
        val streams: List<SniffedStream>,
        val iframes: List<String> = emptyList()
    )

    val skipExtRegex = Regex(
        """\.(?:js|css|png|jpe?g|gif|gifv|webp|apng|avif|svg|ico|woff2?|ttf|eot|ts|m4s|cmfv|cmfa|vtt|srt|ass|ssa|ttml|wasm)(?:[?#]|$)""",
        RegexOption.IGNORE_CASE
    )
    private val mediaUrlRegex = Regex(
        """\.(?:m3u8|mpd|mp4|m4v|webm|mov|mkv)(?:[?#]|$)""",
        RegexOption.IGNORE_CASE
    )
    private val extensionlessEndpointRegex = Regex(
        """(?:/hls(?:/|-|_|\?)|chunklist|master(?:\.txt|/|\?)|playlist(?:\.txt|/|\?)|manifest(?:\.txt|/|\?)|/m3u8|/mpd|/edge/|/play/|/stream(?:/|\?)|mime=video|type=hls)""",
        RegexOption.IGNORE_CASE
    )
    private val ignoredIframeRegex = Regex(
        """(recaptcha|hcaptcha|challenges\.cloudflare|turnstile|facebook\.com/plugins|platform\.twitter|disqus\.com|googletagmanager|doubleclick|googlesyndication|about:blank)""",
        RegexOption.IGNORE_CASE
    )

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffPage(
        context: Context,
        pageUrl: String,
        maxWaitMs: Long = 15_000L,
        referer: String? = null,
        onStage: ((String) -> Unit)? = null
    ): SniffResult = withContext(Dispatchers.Main) {
        val candidates = ConcurrentHashMap<String, SniffedStream>()
        val discoveredIframes = CopyOnWriteArrayList<String>()
        val titleRef = AtomicReference<String?>(null)
        val thumbRef = AtomicReference<String?>(null)
        val finalUrlRef = AtomicReference(pageUrl)
        val pageFinished = AtomicBoolean(false)
        val pageFinishedAt = AtomicReference(0L)
        val firstMainMediaAt = AtomicReference(0L)

        fun recordCandidate(
            rawUrl: String,
            forcedKind: MediaStreamKind? = null,
            hintHeight: Int = 0,
            durationSec: Long = 0L,
            refererOverride: String? = null,
            originOverride: String? = null,
            userAgent: String? = null,
            fromPlayer: Boolean = false,
            isMainPlayer: Boolean = false,
            isExtensionless: Boolean = false
        ) {
            val clean = rawUrl.trim().replace("&amp;", "&")
            if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return
            if (skipExtRegex.containsMatchIn(clean)) return
            if (BlockedSites.matchUrl(clean) != null ||
                BlockedSites.isAdNetworkHost(clean) ||
                BlockedSites.isAdOrPreviewUrl(clean) ||
                BlockedSites.isDrmUrl(clean)
            ) return

            val kind = forcedKind ?: classifyUrlKind(clean) ?: if (isExtensionless) MediaStreamKind.HLS else return
            val cookieStr = runCatching { CookieManager.getInstance().getCookie(clean) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: runCatching { CookieManager.getInstance().getCookie(finalUrlRef.get()) }.getOrNull()
            val pageRef = refererOverride?.takeIf { it.isNotBlank() } ?: finalUrlRef.get()
            val pageOrig = originOverride?.takeIf { it.isNotBlank() } ?: originOf(pageRef)
            val inferredH = if (hintHeight > 0) hintHeight else Mp4BoxProbe.inferResFromText(clean)

            candidates.compute(clean) { _, prev ->
                if (prev == null) {
                    SniffedStream(
                        url = clean,
                        kind = kind,
                        hintHeight = inferredH,
                        durationSec = durationSec,
                        referer = pageRef,
                        origin = pageOrig,
                        userAgent = userAgent ?: DEFAULT_USER_AGENT,
                        cookies = cookieStr,
                        fromPlayer = fromPlayer,
                        isMainPlayer = isMainPlayer,
                        isExtensionlessEndpoint = isExtensionless
                    )
                } else {
                    prev.copy(
                        hintHeight = maxOf(prev.hintHeight, inferredH),
                        durationSec = maxOf(prev.durationSec, durationSec),
                        referer = prev.referer ?: pageRef,
                        origin = prev.origin ?: pageOrig,
                        cookies = prev.cookies ?: cookieStr,
                        fromPlayer = prev.fromPlayer || fromPlayer,
                        isMainPlayer = prev.isMainPlayer || isMainPlayer,
                        isExtensionlessEndpoint = prev.isExtensionlessEndpoint || isExtensionless
                    )
                }
            }

            val looksShortAd = durationSec in 1L..45L && kind == MediaStreamKind.MP4
            val strongMain = !looksShortAd && !isExtensionless &&
                (kind == MediaStreamKind.HLS || kind == MediaStreamKind.DASH || durationSec > 45L || isMainPlayer)
            if (strongMain) {
                firstMainMediaAt.compareAndSet(0L, System.currentTimeMillis())
            }
        }

        val webView = WebView(context.applicationContext)
        try {
            val cookieMgr = CookieManager.getInstance()
            cookieMgr.setAcceptCookie(true)
            cookieMgr.setAcceptThirdPartyCookies(webView, true)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = DEFAULT_USER_AGENT
                loadsImagesAutomatically = true
                blockNetworkImage = false
                setSupportMultipleWindows(true)
            }
            webView.layout(0, 0, 1280, 720)
            webView.onResume()
            webView.resumeTimers()

            val bridge = object {
                @JavascriptInterface
                fun onMedia(jsonArrayStr: String) {
                    runCatching {
                        val arr = JSONArray(jsonArrayStr)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val u = obj.optString("url")
                            val kindStr = obj.optString("kind")
                            val forced = when (kindStr.lowercase()) {
                                "hls" -> MediaStreamKind.HLS
                                "dash" -> MediaStreamKind.DASH
                                "mp4" -> MediaStreamKind.MP4
                                else -> null
                            }
                            val h = obj.optInt("h", 0)
                            val dur = obj.optLong("dur", 0L)
                            val fromPlayer = obj.optBoolean("fromPlayer", false)
                            val isMain = obj.optBoolean("isMain", false)
                            val extless = forced == null && classifyUrlKind(u) == null && isPotentialStreamEndpoint(u)
                            recordCandidate(
                                rawUrl = u,
                                forcedKind = forced,
                                hintHeight = h,
                                durationSec = dur,
                                fromPlayer = fromPlayer,
                                isMainPlayer = isMain,
                                isExtensionless = extless
                            )
                        }
                    }
                }

                @JavascriptInterface
                fun onMeta(title: String?, thumb: String?) {
                    if (!title.isNullOrBlank()) titleRef.set(title.trim())
                    if (!thumb.isNullOrBlank() && thumb.startsWith("http", true)) thumbRef.set(thumb.trim())
                }

                @JavascriptInterface
                fun onIframes(jsonArrayStr: String) {
                    runCatching {
                        val arr = JSONArray(jsonArrayStr)
                        for (i in 0 until arr.length()) {
                            val raw = arr.optString(i).trim()
                            if (!raw.startsWith("http://", true) && !raw.startsWith("https://", true)) continue
                            if (ignoredIframeRegex.containsMatchIn(raw)) continue
                            if (BlockedSites.isAdNetworkHost(raw) || BlockedSites.isAdOrPreviewUrl(raw) ||
                                BlockedSites.matchUrl(raw) != null
                            ) continue
                            if (!discoveredIframes.contains(raw) && raw != finalUrlRef.get()) {
                                discoveredIframes.add(raw)
                            }
                        }
                    }
                }
            }

            webView.addJavascriptInterface(bridge, "SnaglyAndroid")
            webView.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean = false
            }
            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    if (!target.startsWith("http://", true) && !target.startsWith("https://", true)) {
                        return true
                    }
                    if (BlockedSites.matchUrl(target) != null ||
                        BlockedSites.isAdNetworkHost(target) ||
                        BlockedSites.isAdOrPreviewUrl(target)
                    ) {
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (!url.isNullOrBlank()) finalUrlRef.set(url)
                    view?.evaluateJavascript(INJECT_HOOK_JS, null)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!url.isNullOrBlank()) finalUrlRef.set(url)
                    pageFinished.set(true)
                    pageFinishedAt.compareAndSet(0L, System.currentTimeMillis())
                    view?.evaluateJavascript(INJECT_HOOK_JS, null)
                    view?.evaluateJavascript(PROBE_DOM_JS, null)
                    view?.let { dispatchCenterTap(it) }
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val req = request ?: return null
                    val url = req.url?.toString().orEmpty()
                    if (url.isBlank()) return null

                    // Block known VAST/ad trackers & pre-roll hosts at the network layer
                    if (BlockedSites.isAdNetworkHost(url) || BlockedSites.isAdOrPreviewUrl(url)) {
                        return emptyBlockedResponse()
                    }
                    if (BlockedSites.matchUrl(url) != null || BlockedSites.isDrmUrl(url)) {
                        return null
                    }

                    if (!skipExtRegex.containsMatchIn(url)) {
                        val accept = req.requestHeaders["Accept"]?.lowercase().orEmpty()
                        val directKind = classifyUrlKind(url) ?: when {
                            accept.contains("mpegurl") -> MediaStreamKind.HLS
                            accept.contains("dash+xml") -> MediaStreamKind.DASH
                            else -> null
                        }
                        val isExtless = directKind == null && isPotentialStreamEndpoint(url)
                        if (directKind != null || isExtless) {
                            val ref = req.requestHeaders["Referer"] ?: req.requestHeaders["referer"]
                            val orig = req.requestHeaders["Origin"] ?: req.requestHeaders["origin"]
                            val ua = req.requestHeaders["User-Agent"] ?: req.requestHeaders["user-agent"]
                            recordCandidate(
                                rawUrl = url,
                                forcedKind = directKind,
                                refererOverride = ref,
                                originOverride = orig,
                                userAgent = ua,
                                fromPlayer = true,
                                isMainPlayer = directKind == MediaStreamKind.HLS || directKind == MediaStreamKind.DASH,
                                isExtensionless = isExtless
                            )
                        }
                    }
                    return null
                }
            }

            onStage?.invoke("Scanning webpage in background...")
            val extraHeaders = referer?.takeIf { it.startsWith("http", true) }
                ?.let { mapOf("Referer" to it) }
            if (extraHeaders != null) {
                webView.loadUrl(pageUrl, extraHeaders)
            } else {
                webView.loadUrl(pageUrl)
            }

            val startedAt = System.currentTimeMillis()
            var ticks = 0
            var secondTapDone = false
            while (System.currentTimeMillis() - startedAt < maxWaitMs) {
                delay(400L)
                ticks++
                if (ticks % 3 == 0) {
                    webView.evaluateJavascript(INJECT_HOOK_JS, null)
                    webView.evaluateJavascript(PROBE_DOM_JS, null)
                }

                val now = System.currentTimeMillis()
                val mainHit = firstMainMediaAt.get()

                if (!secondTapDone && mainHit == 0L && now - startedAt >= 3_200L) {
                    secondTapDone = true
                    dispatchCenterTap(webView)
                    webView.evaluateJavascript(PROBE_DOM_JS, null)
                }

                // Exit early ONLY once a confirmed main (non-short-ad) stream has settled
                if (mainHit > 0L && now - mainHit >= 2_400L) {
                    break
                }

                // If wrapper page finished loading, only yielded embed iframes and no direct streams,
                // exit promptly (~3.8s post-load) so VideoExtractor can sniff the iframe directly.
                val finishedTime = pageFinishedAt.get()
                if (finishedTime > 0L &&
                    mainHit == 0L &&
                    candidates.isEmpty() &&
                    discoveredIframes.isNotEmpty() &&
                    now - finishedTime >= 3_800L
                ) {
                    break
                }
            }

            // Final DOM sweep before teardown
            webView.evaluateJavascript(PROBE_DOM_JS, null)
            delay(250L)

            val rankedIframes = discoveredIframes.distinct().sortedByDescending { u ->
                val lower = u.lowercase()
                var score = 0
                if (Regex("""(embed|player|stream|watch|video|/e/|/v/|play\.|vid)""").containsMatchIn(lower)) score += 10
                if (BlockedSites.rootHost(Uri.parse(u).host) != BlockedSites.rootHost(Uri.parse(pageUrl).host)) score += 3
                score
            }

            SniffResult(
                finalPageUrl = finalUrlRef.get(),
                title = titleRef.get(),
                thumbnailUrl = thumbRef.get(),
                streams = candidates.values.toList(),
                iframes = rankedIframes
            )
        } finally {
            runCatching {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.removeJavascriptInterface("SnaglyAndroid")
                webView.destroy()
            }
        }
    }

    private fun dispatchCenterTap(webView: WebView) {
        runCatching {
            val downTime = SystemClock.uptimeMillis()
            val x = 640f
            val y = 360f
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, x, y, 0)
            webView.dispatchTouchEvent(down)
            webView.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
    }

    fun emptyBlockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        200,
        "Blocked",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0))
    )

    fun isPotentialStreamEndpoint(url: String): Boolean {
        if (skipExtRegex.containsMatchIn(url)) return false
        if (BlockedSites.isAdNetworkHost(url) || BlockedSites.isAdOrPreviewUrl(url)) return false
        val lower = url.lowercase()
        if (classifyUrlKind(url) != null) return true
        if (extensionlessEndpointRegex.containsMatchIn(lower)) return true
        if (lower.contains(".txt") &&
            (lower.contains("master") || lower.contains("playlist") || lower.contains("hls") || lower.contains("stream"))
        ) {
            return true
        }
        return false
    }

    fun classifyUrlKind(url: String): MediaStreamKind? {
        val path = runCatching { Uri.parse(url).path.orEmpty().lowercase() }
            .getOrDefault(url.substringBefore('?').substringBefore('#').lowercase())
        return when {
            path.endsWith(".m3u8") || url.contains(".m3u8", ignoreCase = true) -> MediaStreamKind.HLS
            path.endsWith(".mpd") || url.contains(".mpd", ignoreCase = true) -> MediaStreamKind.DASH
            mediaUrlRegex.containsMatchIn(path) -> MediaStreamKind.MP4
            else -> null
        }
    }

    private fun originOf(url: String): String? = runCatching {
        val u = Uri.parse(url)
        val port = if (u.port != -1 && u.port != 80 && u.port != 443) ":${u.port}" else ""
        "${u.scheme}://${u.host}$port"
    }.getOrNull()

    /**
     * Port of Snagly extension's MAIN-world fetch + XHR + HTMLMediaElement hooks.
     * Captures extensionless #EXTM3U / <MPD> manifests, packed player JSON configs, and <video> src changes.
     */
    const val INJECT_HOOK_JS: String = """
        (function() {
          try {
            if (window.__snaglyHooked) return;
            window.__snaglyHooked = true;
            var seen = {};
            function isAdText(u) {
              return /(vast|vmap|preroll|midroll|postroll|doubleclick|googlesyndication|adsterra|exoclick|exosrv|magsrv|tsyndicate|realsrv|trafficjunky|trafficfactory|clickadu|juicyads|popads|springserve|fwmrm|freewheel|innovid|aniview|connatix|vidoomy)/i.test(u || '');
            }
            function report(arr) {
              if (!arr || !arr.length || !window.SnaglyAndroid) return;
              var fresh = [];
              for (var i = 0; i < arr.length; i++) {
                var item = arr[i];
                if (!item || !item.url || seen[item.url] || isAdText(item.url)) continue;
                seen[item.url] = true;
                fresh.push(item);
              }
              if (fresh.length) {
                try { window.SnaglyAndroid.onMedia(JSON.stringify(fresh)); } catch(e) {}
              }
            }
            function scanText(txt, reqUrl) {
              if (!txt || typeof txt !== 'string') return;
              var head = txt.slice(0, 128);
              if (/^\s*#EXTM3U/i.test(head) && /#EXT-X-(?:STREAM-INF|TARGETDURATION|MEDIA-SEQUENCE)/i.test(txt.slice(0, 8000))) {
                if (reqUrl && /^https?:/i.test(reqUrl)) {
                  report([{ url: reqUrl, kind: 'hls', h: 0, dur: 0, fromPlayer: true, isMain: true }]);
                }
              } else if (/<MPD\b/i.test(txt.slice(0, 1024)) && /<AdaptationSet\b/i.test(txt.slice(0, 16000))) {
                if (reqUrl && /^https?:/i.test(reqUrl)) {
                  report([{ url: reqUrl, kind: 'dash', h: 0, dur: 0, fromPlayer: true, isMain: true }]);
                }
              }
              if (txt.length > 600000) return;
              var clean = txt.replace(/\\u0026/gi, '&').replace(/\\u002F/gi, '/').replace(/\\x2F/gi, '/').replace(/\\\//g, '/').replace(/&amp;/g, '&');
              if (!/\.(?:m3u8|mpd|mp4|webm|m4v|mov)|(?:hls|master|playlist|streamUrl|hlsUrl)/i.test(clean)) return;
              var re = /(?:https?:)?\/\/[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^\s"'<>\\()]*)?/gi;
              var m, list = [];
              while ((m = re.exec(clean)) !== null) {
                var u = m[0].indexOf('//') === 0 ? location.protocol + m[0] : m[0];
                if (!isAdText(u)) {
                  list.push({ url: u, kind: '', h: 0, dur: 0, fromPlayer: true, isMain: /\.(?:m3u8|mpd)/i.test(u) });
                }
                if (list.length >= 20) break;
              }
              var cf = /["']?(?:file|hlsUrl|hls_url|streamUrl|stream_url|videoUrl|video_url|source)["']?\s*[:=]\s*["']((?:https?:|\/\/)[^"'\s<>\\()]{8,400})["']/gi;
              while ((m = cf.exec(clean)) !== null) {
                var cu = m[1].indexOf('//') === 0 ? location.protocol + m[1] : m[1];
                if (!isAdText(cu) && !/\.(js|css|png|jpe?g|webp|svg|vtt|srt|html?)(?:[?#]|$)/i.test(cu)) {
                  list.push({ url: cu, kind: '', h: 0, dur: 0, fromPlayer: true, isMain: /(m3u8|mpd|hls|master|playlist)/i.test(cu) });
                }
                if (list.length >= 25) break;
              }
              report(list);
            }
            if (typeof window.fetch === 'function') {
              var origFetch = window.fetch;
              window.fetch = function() {
                var reqUrl = typeof arguments[0] === 'string' ? arguments[0] : (arguments[0] && arguments[0].url) || '';
                var p = origFetch.apply(this, arguments);
                try {
                  p.then(function(res) {
                    if (!res || !res.ok || typeof res.clone !== 'function') return;
                    var finalUrl = res.url || reqUrl;
                    if (isAdText(finalUrl)) return;
                    var ct = ((res.headers && res.headers.get('content-type')) || '').toLowerCase();
                    if (/mpegurl/.test(ct)) {
                      report([{ url: finalUrl, kind: 'hls', h: 0, dur: 0, fromPlayer: true, isMain: true }]);
                    } else if (/dash\+xml/.test(ct)) {
                      report([{ url: finalUrl, kind: 'dash', h: 0, dur: 0, fromPlayer: true, isMain: true }]);
                    } else if (/(json|xml|text|javascript|octet-stream|binary)/.test(ct)) {
                      res.clone().text().then(function(t) { scanText(t, finalUrl); }).catch(function(){});
                    }
                  }).catch(function(){});
                } catch(e) {}
                return p;
              };
            }
            if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
              var oOpen = window.XMLHttpRequest.prototype.open;
              var oSend = window.XMLHttpRequest.prototype.send;
              window.XMLHttpRequest.prototype.open = function(m, u) {
                this.__snUrl = String(u || '');
                return oOpen.apply(this, arguments);
              };
              window.XMLHttpRequest.prototype.send = function() {
                var xhr = this;
                xhr.addEventListener('loadend', function() {
                  try {
                    if (xhr.status < 200 || xhr.status >= 300) return;
                    var ct = (xhr.getResponseHeader && (xhr.getResponseHeader('content-type') || '')).toLowerCase();
                    var finalUrl = xhr.responseURL || xhr.__snUrl || '';
                    if (isAdText(finalUrl)) return;
                    if (/mpegurl/.test(ct)) {
                      report([{ url: finalUrl, kind: 'hls', h: 0, dur: 0, fromPlayer: true, isMain: true }]);
                    } else if (/dash\+xml/.test(ct)) {
                      report([{ url: finalUrl, kind: 'dash', h: 0, dur: 0, fromPlayer: true, isMain: true }]);
                    } else if (!xhr.responseType || xhr.responseType === 'text') {
                      scanText(xhr.responseText || '', finalUrl);
                    }
                  } catch(e) {}
                }, { once: true });
                return oSend.apply(this, arguments);
              };
            }
            if (window.HTMLMediaElement && window.HTMLMediaElement.prototype) {
              var oPlay = window.HTMLMediaElement.prototype.play;
              window.HTMLMediaElement.prototype.play = function() {
                try {
                  var v = this;
                  var isAdBox = v.closest && v.closest('[class*="ad-playing"],[class*="ad-showing"],[class*="is-ad"],[class*="vjs-ad"],[class*="jw-flag-ads"],[data-ad-playing="true"],[class*="ima-"],[class*="vast"]');
                  var dur = isFinite(v.duration) ? Math.round(v.duration) : 0;
                  var src = v.currentSrc || v.src || '';
                  if (src && /^https?:/i.test(src) && !isAdBox) {
                    report([{ url: src, kind: '', h: v.videoHeight || 0, dur: dur, fromPlayer: true, isMain: dur === 0 || dur > 45 }]);
                  }
                } catch(e) {}
                return oPlay.apply(this, arguments);
              };
            }
          } catch(e) {}
        })();
    """.trimIndent()

    /**
     * Port of Snagly extension's pageProbe + ad/pre-roll skipper + jwplayer/videojs + iframe harvester.
     */
    const val PROBE_DOM_JS: String = """
        (function() {
          try {
            var ogTitle = '';
            var tEl = document.querySelector('meta[property="og:title"], meta[name="twitter:title"]');
            if (tEl) ogTitle = tEl.getAttribute('content') || '';
            if (!ogTitle) ogTitle = document.title || '';
            var ogThumb = '';
            var iEl = document.querySelector('meta[property="og:image"], meta[property="og:image:secure_url"], meta[name="twitter:image"]');
            if (iEl) ogThumb = iEl.getAttribute('content') || '';
            if (window.SnaglyAndroid) {
              window.SnaglyAndroid.onMeta(ogTitle, ogThumb);
            }

            var out = [], seen = {};
            function add(u, h, dur, fp, isMain) {
              if (!u || typeof u !== 'string' || /^(data|blob|javascript):/i.test(u)) return;
              try { u = new URL(u, location.href).href; } catch(e) { return; }
              if (!/^https?:/i.test(u) || seen[u]) return;
              seen[u] = true;
              out.push({ url: u, kind: '', h: h || 0, dur: Math.round(dur || 0), fromPlayer: !!fp, isMain: !!isMain });
            }

            // Collect all embed iframes (including lazy data-* src)
            var iframeOut = [], iframeSeen = {};
            var iframes = document.querySelectorAll('iframe');
            for (var f = 0; f < iframes.length; f++) {
              var fr = iframes[f];
              var candAttrs = [
                fr.src, fr.getAttribute('src'), fr.getAttribute('data-src'),
                fr.getAttribute('data-lazy-src'), fr.getAttribute('data-litespeed-src'),
                fr.getAttribute('data-orig-src'), fr.getAttribute('data-url')
              ];
              for (var ca = 0; ca < candAttrs.length; ca++) {
                var rawF = candAttrs[ca];
                if (!rawF || /^(about:|javascript:|data:)/i.test(rawF)) continue;
                try {
                  var absF = new URL(rawF, location.href).href;
                  if (/^https?:/i.test(absF) && !iframeSeen[absF]) {
                    iframeSeen[absF] = true;
                    iframeOut.push(absF);
                  }
                } catch(e) {}
              }
            }
            if (iframeOut.length && window.SnaglyAndroid && window.SnaglyAndroid.onIframes) {
              window.SnaglyAndroid.onIframes(JSON.stringify(iframeOut));
            }

            // Click "Skip Ad" buttons if visible to advance pre-roll into main stream
            var skipSels = ['.vjs-skip-button', '.ytp-ad-skip-button', '.jw-skip', '[class*="skip-ad" i]', '[class*="skipAd" i]', '[class*="skip_ad" i]', '[aria-label*="skip" i]'];
            for (var sk = 0; sk < skipSels.length; sk++) {
              try {
                var sb = document.querySelector(skipSels[sk]);
                if (sb && !sb.disabled) sb.click();
              } catch(e) {}
            }

            var vids = document.querySelectorAll('video');
            for (var i = 0; i < vids.length; i++) {
              var v = vids[i];
              var isAdBox = !!(v.closest && v.closest('[class*="ad-playing"],[class*="ad-showing"],[class*="is-ad"],[class*="vjs-ad"],[class*="jw-flag-ads"],[data-ad-playing="true"],[class*="ima-"],[class*="vast"],[id*="vast"],[id*="preroll"]'));
              var dur = isFinite(v.duration) ? v.duration : 0;
              var isMutedLoopPreview = (v.muted && v.loop && dur > 0 && dur <= 35);
              if (isAdBox || isMutedLoopPreview) {
                try {
                  v.muted = true;
                  if (dur > 1 && dur <= 42) v.currentTime = Math.max(0, dur - 0.15);
                } catch(e) {}
                continue;
              }
              try {
                v.muted = true;
                if (v.paused) v.play().catch(function(){});
              } catch(e) {}
              var isMain = dur === 0 || dur > 45;
              if (v.currentSrc) add(v.currentSrc, v.videoHeight || 0, dur, true, isMain);
              if (v.src) add(v.src, v.videoHeight || 0, dur, true, isMain);
              var srcs = v.querySelectorAll('source');
              for (var j = 0; j < srcs.length; j++) {
                var s = srcs[j];
                var lbl = s.getAttribute('label') || s.getAttribute('res') || s.getAttribute('data-res') || s.getAttribute('size') || '';
                var mh = /(\d{3,4})/.exec(lbl);
                add(s.src || s.getAttribute('src'), mh ? parseInt(mh[1], 10) : 0, dur, true, isMain);
              }
            }

            // Trigger player play overlays
            var playSels = ['.vjs-big-play-button', '.jw-icon-display', '.plyr__control--overlaid', '[class*="play-btn"]', '[class*="playBtn"]', '[class*="play-icon"]', '[aria-label*="Play" i]'];
            for (var k = 0; k < playSels.length; k++) {
              try {
                var b = document.querySelector(playSels[k]);
                if (b) b.click();
              } catch(e) {}
            }

            // Extract from JWPlayer / VideoJS runtime state
            try {
              if (typeof window.jwplayer === 'function') {
                var jp = window.jwplayer();
                if (jp && typeof jp.getPlaylist === 'function') {
                  var pl = jp.getPlaylist() || [];
                  for (var p = 0; p < pl.length; p++) {
                    var jdur = pl[p].duration || 0;
                    var jsources = pl[p].sources || (pl[p].allSources) || [];
                    for (var sIdx = 0; sIdx < jsources.length; sIdx++) {
                      var srcObj = jsources[sIdx];
                      if (srcObj && srcObj.file) {
                        var jh = srcObj.height || (/\d{3,4}/.exec(srcObj.label || '') ? parseInt(/\d{3,4}/.exec(srcObj.label)[0], 10) : 0);
                        add(srcObj.file, jh, jdur, true, jdur === 0 || jdur > 45);
                      }
                    }
                  }
                }
              }
            } catch(e) {}
            try {
              if (window.videojs && typeof window.videojs.getAllPlayers === 'function') {
                var vjsPlayers = window.videojs.getAllPlayers() || [];
                for (var vp = 0; vp < vjsPlayers.length; vp++) {
                  var vpl = vjsPlayers[vp];
                  var vdur = (vpl.duration && isFinite(vpl.duration())) ? vpl.duration() : 0;
                  var cs = vpl.currentSources ? vpl.currentSources() : [];
                  for (var vs = 0; vs < cs.length; vs++) {
                    if (cs[vs] && cs[vs].src) add(cs[vs].src, 0, vdur, true, vdur === 0 || vdur > 45);
                  }
                }
              }
            } catch(e) {}

            if (window.performance && performance.getEntriesByType) {
              var res = performance.getEntriesByType('resource') || [];
              for (var r = 0; r < res.length; r++) {
                var rn = res[r].name || '';
                if (/\.(m3u8|mpd|mp4|webm|m4v|mov)(\?|#|$)/i.test(rn) || /\/(?:hls|playlist|master|manifest)\b/i.test(rn)) {
                  add(rn, 0, 0, false, /\.(m3u8|mpd)/i.test(rn));
                }
              }
            }

            var dataEls = document.querySelectorAll('[data-src],[data-hls],[data-mp4],[data-video],[data-config],[data-sources],[data-setup]');
            for (var d = 0; d < dataEls.length; d++) {
              var attrs = dataEls[d].attributes || [];
              for (var a = 0; a < attrs.length; a++) {
                var val = String(attrs[a].value || '').replace(/\\u002F/gi, '/').replace(/\\\//g, '/').replace(/&amp;/g, '&');
                var ms = val.match(/(?:https?:)?\/\/[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^\s"'<>\\()]*)?/gi);
                if (ms) for (var z = 0; z < ms.length; z++) add(ms[z], 0, 0, true, false);
              }
            }

            var scripts = document.querySelectorAll('script:not([src])');
            for (var sc = 0; sc < scripts.length; sc++) {
              var txt = (scripts[sc].textContent || '').replace(/\\u0026/gi, '&').replace(/\\u002F/gi, '/').replace(/\\x2F/gi, '/').replace(/\\\//g, '/').replace(/&amp;/g, '&');
              if (txt && txt.length < 400000 && /\.(m3u8|mpd|mp4|webm|m4v|mov)/i.test(txt)) {
                var sm = txt.match(/(?:https?:)?\/\/[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^\s"'<>\\()]*)?/gi);
                if (sm) for (var u = 0; u < sm.length && u < 20; u++) add(sm[u], 0, 0, false, /\.(m3u8|mpd)/i.test(sm[u]));
              }
            }

            if (out.length && window.SnaglyAndroid) {
              window.SnaglyAndroid.onMedia(JSON.stringify(out));
            }
          } catch(e) {}
        })();
    """.trimIndent()
}
