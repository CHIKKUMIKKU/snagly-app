package com.snagly.app.data

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Headless background WebView network + JS sniffer (port of Snagly Chrome extension's
 * webRequest + MAIN-world fetch/XHR hook + pageProbe).
 * Captures dynamic HLS (.m3u8), DASH (.mpd), and MP4/WebM streams along with exact
 * Referer, Origin, User-Agent, and Cookie headers required by CDNs.
 */
object BackgroundWebSniffer {

    val DEFAULT_USER_AGENT =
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
        val fromPlayer: Boolean = false
    )

    data class SniffResult(
        val finalPageUrl: String,
        val title: String?,
        val thumbnailUrl: String?,
        val streams: List<SniffedStream>
    )

    private val skipExtRegex = Regex(
        """\.(?:js|css|png|jpe?g|gif|gifv|webp|apng|avif|svg|ico|woff2?|ttf|eot|ts|m4s|cmfv|cmfa|vtt|srt|ass|ssa|ttml|wasm)(?:[?#]|$)""",
        RegexOption.IGNORE_CASE
    )
    private val mediaUrlRegex = Regex(
        """\.(?:m3u8|mpd|mp4|m4v|webm|mov|mkv)(?:[?#]|$)""",
        RegexOption.IGNORE_CASE
    )

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffPage(
        context: Context,
        pageUrl: String,
        maxWaitMs: Long = 13_000L,
        onStage: ((String) -> Unit)? = null
    ): SniffResult = withContext(Dispatchers.Main) {
        val candidates = ConcurrentHashMap<String, SniffedStream>()
        val titleRef = AtomicReference<String?>(null)
        val thumbRef = AtomicReference<String?>(null)
        val finalUrlRef = AtomicReference(pageUrl)
        val pageFinished = AtomicBoolean(false)
        val firstMediaAt = AtomicReference(0L)

        fun recordCandidate(
            rawUrl: String,
            forcedKind: MediaStreamKind? = null,
            hintHeight: Int = 0,
            durationSec: Long = 0L,
            referer: String? = null,
            origin: String? = null,
            userAgent: String? = null,
            fromPlayer: Boolean = false
        ) {
            val clean = rawUrl.trim().replace("&amp;", "&")
            if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return
            if (skipExtRegex.containsMatchIn(clean)) return
            if (BlockedSites.matchUrl(clean) != null || BlockedSites.isAdOrPreviewUrl(clean) || BlockedSites.isDrmUrl(clean)) return

            val kind = forcedKind ?: classifyUrlKind(clean) ?: return
            val cookieStr = runCatching { CookieManager.getInstance().getCookie(clean) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: runCatching { CookieManager.getInstance().getCookie(finalUrlRef.get()) }.getOrNull()
            val pageRef = referer?.takeIf { it.isNotBlank() } ?: finalUrlRef.get()
            val pageOrig = origin?.takeIf { it.isNotBlank() } ?: originOf(pageRef)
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
                        fromPlayer = fromPlayer
                    )
                } else {
                    prev.copy(
                        hintHeight = maxOf(prev.hintHeight, inferredH),
                        durationSec = maxOf(prev.durationSec, durationSec),
                        referer = prev.referer ?: pageRef,
                        origin = prev.origin ?: pageOrig,
                        cookies = prev.cookies ?: cookieStr,
                        fromPlayer = prev.fromPlayer || fromPlayer
                    )
                }
            }
            firstMediaAt.compareAndSet(0L, System.currentTimeMillis())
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
                loadsImagesAutomatically = false
                blockNetworkImage = true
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
                            recordCandidate(
                                rawUrl = u,
                                forcedKind = forced,
                                hintHeight = h,
                                durationSec = dur,
                                fromPlayer = fromPlayer
                            )
                        }
                    }
                }

                @JavascriptInterface
                fun onMeta(title: String?, thumb: String?) {
                    if (!title.isNullOrBlank()) titleRef.set(title.trim())
                    if (!thumb.isNullOrBlank() && thumb.startsWith("http", true)) thumbRef.set(thumb.trim())
                }
            }

            webView.addJavascriptInterface(bridge, "SnaglyAndroid")
            webView.webChromeClient = WebChromeClient()
            webView.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (!url.isNullOrBlank()) finalUrlRef.set(url)
                    view?.evaluateJavascript(INJECT_HOOK_JS, null)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!url.isNullOrBlank()) finalUrlRef.set(url)
                    pageFinished.set(true)
                    view?.evaluateJavascript(INJECT_HOOK_JS, null)
                    view?.evaluateJavascript(PROBE_DOM_JS, null)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val req = request ?: return null
                    val url = req.url?.toString().orEmpty()
                    if (url.isBlank()) return null

                    if (BlockedSites.matchUrl(url) != null) {
                        return null
                    }

                    if (!skipExtRegex.containsMatchIn(url) && !BlockedSites.isAdOrPreviewUrl(url)) {
                        val kind = classifyRequest(url, req.requestHeaders)
                        if (kind != null) {
                            val ref = req.requestHeaders["Referer"] ?: req.requestHeaders["referer"]
                            val orig = req.requestHeaders["Origin"] ?: req.requestHeaders["origin"]
                            val ua = req.requestHeaders["User-Agent"] ?: req.requestHeaders["user-agent"]
                            recordCandidate(
                                rawUrl = url,
                                forcedKind = kind,
                                referer = ref,
                                origin = orig,
                                userAgent = ua,
                                fromPlayer = true
                            )
                        }
                    }
                    return null
                }
            }

            onStage?.invoke("Scanning webpage in background...")
            webView.loadUrl(pageUrl)

            val startedAt = System.currentTimeMillis()
            var ticks = 0
            while (System.currentTimeMillis() - startedAt < maxWaitMs) {
                delay(400L)
                ticks++
                if (ticks % 3 == 0) {
                    webView.evaluateJavascript(INJECT_HOOK_JS, null)
                    webView.evaluateJavascript(PROBE_DOM_JS, null)
                }

                val firstHit = firstMediaAt.get()
                val hasStrongStream = candidates.values.any {
                    it.kind == MediaStreamKind.HLS || it.kind == MediaStreamKind.DASH || it.fromPlayer
                }
                if (firstHit > 0L && hasStrongStream && System.currentTimeMillis() - firstHit >= 2_200L) {
                    break
                }
                if (pageFinished.get() && firstHit > 0L && System.currentTimeMillis() - firstHit >= 1_800L) {
                    break
                }
            }

            // Final DOM sweep before teardown
            webView.evaluateJavascript(PROBE_DOM_JS, null)
            delay(250L)

            SniffResult(
                finalPageUrl = finalUrlRef.get(),
                title = titleRef.get(),
                thumbnailUrl = thumbRef.get(),
                streams = candidates.values.toList()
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

    /**
     * Classifies a network request as media. Besides the file extension it also looks at the Accept
     * header and the initial "Range: bytes=0-" request every <video>/<audio> element sends, so
     * streams served from extension-less URLs (e.g. /stream/123, /videoplayback?...) are caught too.
     * Real content-type verification happens later in VideoExtractor.
     */
    fun classifyRequest(url: String, headers: Map<String, String>?): MediaStreamKind? {
        classifyUrlKind(url)?.let { return it }
        val h = headers.orEmpty()
        val accept = h.entries.firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty().lowercase()
        if (accept.contains("mpegurl")) return MediaStreamKind.HLS
        if (accept.contains("dash+xml")) return MediaStreamKind.DASH
        if (skipExtRegex.containsMatchIn(url)) return null
        val lower = url.lowercase()
        if (lower.contains("mime=video") || lower.contains("/videoplayback") || lower.contains("video%2fmp4")) {
            return MediaStreamKind.MP4
        }
        val range = h.entries.firstOrNull { it.key.equals("Range", true) }?.value.orEmpty().replace(" ", "").lowercase()
        if (range.startsWith("bytes=0-") && !accept.contains("image/") && !accept.contains("text/")) {
            return MediaStreamKind.MP4
        }
        return null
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
     * Port of Snagly extension's MAIN-world fetch + XHR hook + auto-play / ad-skipper.
     */
    val INJECT_HOOK_JS: String = """
        (function() {
          try {
            if (window.__snaglyHooked) return;
            window.__snaglyHooked = true;
            var seen = {};
            function report(arr) {
              if (!arr || !arr.length || !window.SnaglyAndroid) return;
              var fresh = [];
              for (var i = 0; i < arr.length; i++) {
                var item = arr[i];
                if (!item || !item.url || seen[item.url]) continue;
                seen[item.url] = true;
                fresh.push(item);
              }
              if (fresh.length) {
                try { window.SnaglyAndroid.onMedia(JSON.stringify(fresh)); } catch(e) {}
              }
            }
            function scanText(txt, reqUrl) {
              if (!txt || typeof txt !== 'string') return;
              if (/^\s*#EXTM3U/i.test(txt.slice(0, 64)) && /#EXT-X-(?:STREAM-INF|TARGETDURATION|MEDIA-SEQUENCE)/i.test(txt.slice(0, 8000))) {
                if (reqUrl && /^https?:/i.test(reqUrl)) {
                  report([{ url: reqUrl, kind: 'hls', h: 0, dur: 0, fromPlayer: true }]);
                }
              }
              if (txt.length > 600000 || !/\.(?:m3u8|mpd|mp4|webm|m4v|mov)/i.test(txt)) return;
              var clean = txt.replace(/\\u0026/gi, '&').replace(/\\u002F/gi, '/').replace(/\\x2F/gi, '/').replace(/\\\//g, '/').replace(/&amp;/g, '&');
              var re = /(?:https?:)?\/\/[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^\s"'<>\\()]*)?/gi;
              var m, list = [];
              while ((m = re.exec(clean)) !== null) {
                var u = m[0].indexOf('//') === 0 ? location.protocol + m[0] : m[0];
                if (!/(vast|vmap|preroll|midroll|postroll|doubleclick|googlesyndication)/i.test(u)) {
                  list.push({ url: u, kind: '', h: 0, dur: 0, fromPlayer: true });
                }
                if (list.length >= 20) break;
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
                    var ct = ((res.headers && res.headers.get('content-type')) || '').toLowerCase();
                    if (/mpegurl/.test(ct)) {
                      report([{ url: res.url || reqUrl, kind: 'hls', h: 0, dur: 0, fromPlayer: true }]);
                    } else if (/dash\+xml/.test(ct)) {
                      report([{ url: res.url || reqUrl, kind: 'dash', h: 0, dur: 0, fromPlayer: true }]);
                    } else if (/(json|xml|text|javascript|octet-stream|binary)/.test(ct)) {
                      res.clone().text().then(function(t) { scanText(t, res.url || reqUrl); }).catch(function(){});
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
                    if (/mpegurl/.test(ct)) {
                      report([{ url: finalUrl, kind: 'hls', h: 0, dur: 0, fromPlayer: true }]);
                    } else if (/dash\+xml/.test(ct)) {
                      report([{ url: finalUrl, kind: 'dash', h: 0, dur: 0, fromPlayer: true }]);
                    } else if (!xhr.responseType || xhr.responseType === 'text') {
                      scanText(xhr.responseText || '', finalUrl);
                    }
                  } catch(e) {}
                }, { once: true });
                return oSend.apply(this, arguments);
              };
            }
          } catch(e) {}
        })();
    """.trimIndent()

    /**
     * Port of Snagly extension's pageProbe + auto-play / playerConfig / resource entries extractor.
     */
    val PROBE_DOM_JS: String = """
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
            function add(u, h, dur, fp) {
              if (!u || typeof u !== 'string' || /^(data|blob|javascript):/i.test(u)) return;
              try { u = new URL(u, location.href).href; } catch(e) { return; }
              if (!/^https?:/i.test(u) || seen[u]) return;
              seen[u] = true;
              out.push({ url: u, kind: '', h: h || 0, dur: Math.round(dur || 0), fromPlayer: !!fp });
            }

            // Trigger muted playback & big play buttons on hidden WebView
            var vids = document.querySelectorAll('video');
            for (var i = 0; i < vids.length; i++) {
              var v = vids[i];
              try {
                v.muted = true;
                if (v.paused) v.play().catch(function(){});
              } catch(e) {}
              var dur = isFinite(v.duration) ? v.duration : 0;
              if (v.currentSrc) add(v.currentSrc, v.videoHeight || 0, dur, true);
              if (v.src) add(v.src, v.videoHeight || 0, dur, true);
              var srcs = v.querySelectorAll('source');
              for (var j = 0; j < srcs.length; j++) {
                var s = srcs[j];
                var lbl = s.getAttribute('label') || s.getAttribute('res') || s.getAttribute('data-res') || s.getAttribute('size') || '';
                var mh = /(\d{3,4})/.exec(lbl);
                add(s.src || s.getAttribute('src'), mh ? parseInt(mh[1], 10) : 0, dur, true);
              }
            }

            var playSels = ['.vjs-big-play-button', '.jw-icon-display', '.plyr__control--overlaid', '[class*="play-btn"]', '[class*="playBtn"]', '[aria-label*="Play" i]'];
            for (var k = 0; k < playSels.length; k++) {
              try {
                var b = document.querySelector(playSels[k]);
                if (b) b.click();
              } catch(e) {}
            }

            if (window.performance && performance.getEntriesByType) {
              var res = performance.getEntriesByType('resource') || [];
              for (var r = 0; r < res.length; r++) {
                if (/\.(m3u8|mpd|mp4|webm|m4v|mov)(\?|#|$)/i.test(res[r].name)) {
                  add(res[r].name, 0, 0, false);
                }
              }
            }

            // Scan inline scripts & data-* attributes
            var dataEls = document.querySelectorAll('[data-src],[data-hls],[data-mp4],[data-video],[data-config],[data-sources],[data-setup]');
            for (var d = 0; d < dataEls.length; d++) {
              var attrs = dataEls[d].attributes || [];
              for (var a = 0; a < attrs.length; a++) {
                var val = String(attrs[a].value || '').replace(/\\u002F/gi, '/').replace(/\\\//g, '/').replace(/&amp;/g, '&');
                var ms = val.match(/(?:https?:)?\/\/[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^\s"'<>\\()]*)?/gi);
                if (ms) for (var z = 0; z < ms.length; z++) add(ms[z], 0, 0, true);
              }
            }

            var scripts = document.querySelectorAll('script:not([src])');
            for (var sc = 0; sc < scripts.length; sc++) {
              var txt = (scripts[sc].textContent || '').replace(/\\u0026/gi, '&').replace(/\\u002F/gi, '/').replace(/\\x2F/gi, '/').replace(/\\\//g, '/').replace(/&amp;/g, '&');
              if (txt && txt.length < 400000 && /\.(m3u8|mpd|mp4|webm|m4v|mov)/i.test(txt)) {
                var sm = txt.match(/(?:https?:)?\/\/[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^\s"'<>\\()]*)?/gi);
                if (sm) for (var u = 0; u < sm.length && u < 20; u++) add(sm[u], 0, 0, false);
              }
            }

            if (out.length && window.SnaglyAndroid) {
              window.SnaglyAndroid.onMedia(JSON.stringify(out));
            }
          } catch(e) {}
        })();
    """.trimIndent()
}
