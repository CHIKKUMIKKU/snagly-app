package com.snagly.app.domain

import android.util.Base64

/**
 * Decodes Dean Edwards `eval(function(p,a,c,k,e,d){...})` packed scripts,
 * Base64 (`atob(...)`) payloads, and player config / embed iframe URLs commonly
 * used by streaming embed sites (e.g., Filemoon, StreamWish, VidHide, WeStream embeds).
 */
object JsUnpacker {

    data class ExtractedPageHints(
        val mediaUrls: List<Pair<String, String>>,
        val iframeUrls: List<String>,
        val unpackedTexts: List<String>
    )

    private val unpackerTriggerRegex = Regex(
        """eval\(\s*function\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[dr]\s*\)""",
        RegexOption.IGNORE_CASE
    )

    private val base64AtobRegex = Regex(
        """atob\(\s*["']([A-Za-z0-9+/=_-]{16,12000})["']\s*\)""",
        RegexOption.IGNORE_CASE
    )

    private val standaloneBase64Regex = Regex(
        """["']((?:aHR0c|I0VYVE0z|eyJ)[A-Za-z0-9+/=_-]{20,8000})["']"""
    )

    private val mediaExtRegex = Regex(
        """(?:https?:)?//[^\s"'<>\\()]+?\.(?:m3u8|mpd|mp4|webm|m4v|mov)(?![a-z0-9])(?:\?[^\s"'<>\\()]*)?""",
        RegexOption.IGNORE_CASE
    )

    private val configStreamFieldRegex = Regex(
        """["']?(?:file|src|source|hlsUrl|hls_url|hls|streamUrl|stream_url|video_url|videoUrl|manifest|playlist)["']?\s*[:=]\s*["']((?:https?:|//|/)[^"'\s<>\\()]{6,512})["']""",
        RegexOption.IGNORE_CASE
    )

    private val iframeTagRegex = Regex(
        """<iframe\b([^>]*)>""",
        RegexOption.IGNORE_CASE
    )

    private val iframeAttrRegex = Regex(
        """(?:src|data-src|data-lazy-src|data-litespeed-src|data-orig-src|data-url|data-iframe)\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )

    private val scriptIframeAssignRegex = Regex(
        """(?:embed_?url|player_?url|iframe_?url|iframeSrc|\.src)\s*[:=]\s*["']((?:https?:|//|/)[^"'\s<>\\()]{8,512})["']""",
        RegexOption.IGNORE_CASE
    )

    private val ignoredIframeHostOrPathRegex = Regex(
        """(recaptcha|hcaptcha|challenges\.cloudflare|turnstile|facebook\.com/plugins|platform\.twitter|disqus\.com|googletagmanager|doubleclick|googlesyndication|about:blank)""",
        RegexOption.IGNORE_CASE
    )

    fun extractPackedAndConfigUrls(rawHtml: String, baseUrl: String): ExtractedPageHints {
        val primaryClean = unescapeScriptText(rawHtml)
        val unpackedTexts = mutableListOf<String>()

        var frontier = listOf(primaryClean)
        repeat(2) {
            val nextLayer = mutableListOf<String>()
            for (chunk in frontier) {
                for (u in unpackDeanEdwards(chunk)) {
                    val cleaned = unescapeScriptText(u)
                    if (cleaned.isNotBlank()) {
                        unpackedTexts.add(cleaned)
                        nextLayer.add(cleaned)
                    }
                }
                for (decoded in decodeBase64Snippets(chunk)) {
                    val cleaned = unescapeScriptText(decoded)
                    if (cleaned.isNotBlank()) {
                        unpackedTexts.add(cleaned)
                        nextLayer.add(cleaned)
                    }
                }
            }
            frontier = nextLayer
            if (frontier.isEmpty()) return@repeat
        }

        val allCorpus = buildList {
            add(primaryClean)
            addAll(unpackedTexts)
        }

        val mediaSeen = LinkedHashSet<String>()
        val mediaOut = mutableListOf<Pair<String, String>>()
        val iframeSeen = LinkedHashSet<String>()
        val iframeOut = mutableListOf<String>()

        fun recordMedia(rawUrl: String, ctx: String) {
            val abs = HlsDashParser.resolveRelative(baseUrl, rawUrl)
            if (!abs.startsWith("http://", true) && !abs.startsWith("https://", true)) return
            if (BlockedSites.isAdOrPreviewUrl(abs) || BlockedSites.isAdNetworkHost(abs) ||
                BlockedSites.matchUrl(abs) != null || BlockedSites.isDrmUrl(abs)
            ) return
            if (Regex("""(?:preroll|midroll|postroll|vast|vmap|ad_?url|ad_?tag)""", RegexOption.IGNORE_CASE).containsMatchIn(ctx)) {
                return
            }
            if (mediaSeen.add(abs)) {
                mediaOut.add(abs to ctx)
            }
        }

        fun recordIframe(rawUrl: String) {
            val abs = HlsDashParser.resolveRelative(baseUrl, rawUrl)
            if (!abs.startsWith("http://", true) && !abs.startsWith("https://", true)) return
            if (ignoredIframeHostOrPathRegex.containsMatchIn(abs)) return
            if (BlockedSites.isAdOrPreviewUrl(abs) || BlockedSites.isAdNetworkHost(abs) ||
                BlockedSites.matchUrl(abs) != null
            ) return
            if (iframeSeen.add(abs)) {
                iframeOut.add(abs)
            }
        }

        for (text in allCorpus) {
            mediaExtRegex.findAll(text).forEach { m ->
                val start = (m.range.first - 140).coerceAtLeast(0)
                val end = (m.range.last + 140).coerceAtMost(text.length)
                val ctx = text.substring(start, end)
                val u = if (m.value.startsWith("//")) "https:${m.value}" else m.value
                recordMedia(u, ctx)
            }

            configStreamFieldRegex.findAll(text).forEach { m ->
                val raw = m.groupValues[1]
                val lower = raw.lowercase()
                val looksLikeMedia = lower.contains(".m3u8") || lower.contains(".mpd") ||
                    lower.contains(".mp4") || lower.contains(".webm") || lower.contains(".mov") ||
                    lower.contains("/hls") || lower.contains("playlist") || lower.contains("master") ||
                    lower.contains("manifest") || lower.contains("/stream")
                val looksLikeJunkAsset = Regex("""\.(?:js|css|png|jpe?g|gif|webp|svg|ico|woff2?|vtt|srt|html?)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(lower)
                if (looksLikeMedia && !looksLikeJunkAsset) {
                    val start = (m.range.first - 100).coerceAtLeast(0)
                    val end = (m.range.last + 100).coerceAtMost(text.length)
                    recordMedia(raw, text.substring(start, end))
                }
            }

            iframeTagRegex.findAll(text).forEach { tagMatch ->
                val attrs = tagMatch.groupValues[1]
                iframeAttrRegex.findAll(attrs).forEach { attrMatch ->
                    recordIframe(attrMatch.groupValues[1])
                }
            }

            scriptIframeAssignRegex.findAll(text).forEach { m ->
                val candidate = m.groupValues[1]
                if (!Regex("""\.(?:js|css|png|jpe?g|gif|webp|svg|woff2?)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(candidate)
                ) {
                    recordIframe(candidate)
                }
            }
        }

        // Prioritize embed / player / stream iframes first
        val rankedIframes = iframeOut.sortedByDescending { u ->
            val lower = u.lowercase()
            var score = 0
            if (Regex("""(embed|player|stream|watch|video|/e/|/v/|play\.|vid)""").containsMatchIn(lower)) score += 10
            if (BlockedSites.rootHost(android.net.Uri.parse(u).host) != BlockedSites.rootHost(android.net.Uri.parse(baseUrl).host)) score += 3
            score
        }

        return ExtractedPageHints(
            mediaUrls = mediaOut,
            iframeUrls = rankedIframes,
            unpackedTexts = unpackedTexts
        )
    }

    fun unpackDeanEdwards(source: String): List<String> {
        val results = mutableListOf<String>()
        for (match in unpackerTriggerRegex.findAll(source)) {
            var pos = source.indexOf("}(", match.range.last)
            if (pos == -1 || pos - match.range.last > 500) continue
            pos += 2 // skip "}("

            val payload = readJsQuotedString(source, pos) ?: continue
            pos = payload.second
            while (pos < source.length && (source[pos] == ',' || source[pos].isWhitespace())) pos++

            val radixRes = readIntToken(source, pos) ?: continue
            val radix = radixRes.first
            pos = radixRes.second
            while (pos < source.length && (source[pos] == ',' || source[pos].isWhitespace())) pos++

            val countRes = readIntToken(source, pos) ?: continue
            val count = countRes.first
            pos = countRes.second
            while (pos < source.length && (source[pos] == ',' || source[pos].isWhitespace())) pos++

            val dictRes = readJsQuotedString(source, pos) ?: continue
            val dict = dictRes.first.split('|')
            if (radix !in 2..62 || count <= 0 || dict.isEmpty()) continue

            val unpacked = substitutePackedTokens(payload.first, radix, count, dict)
            if (unpacked.isNotBlank()) {
                results.add(unpacked)
            }
        }
        return results
    }

    fun decodeBase64Snippets(source: String): List<String> {
        val out = mutableListOf<String>()
        val candidates = LinkedHashSet<String>()
        base64AtobRegex.findAll(source).forEach { candidates.add(it.groupValues[1]) }
        standaloneBase64Regex.findAll(source).forEach { candidates.add(it.groupValues[1]) }

        for (b64 in candidates.take(25)) {
            val decoded = runCatching {
                val normalized = b64.replace('-', '+').replace('_', '/')
                val padded = when (normalized.length % 4) {
                    2 -> "$normalized=="
                    3 -> "$normalized="
                    else -> normalized
                }
                String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue

            if (decoded.contains("http", ignoreCase = true) ||
                decoded.contains(".m3u8", ignoreCase = true) ||
                decoded.contains(".mp4", ignoreCase = true) ||
                decoded.contains("<iframe", ignoreCase = true) ||
                decoded.startsWith("#EXTM3U", ignoreCase = true)
            ) {
                out.add(decoded)
            }
        }
        return out
    }

    private fun substitutePackedTokens(
        payload: String,
        radix: Int,
        count: Int,
        dict: List<String>
    ): String {
        val symtab = HashMap<String, String>(minOf(count, dict.size) * 2)
        var c = count
        while (c-- > 0) {
            val key = baseEncode(c, radix)
            val word = dict.getOrNull(c).orEmpty()
            if (word.isNotEmpty()) {
                symtab[key] = word
            }
        }
        return Regex("""\b\w+\b""").replace(payload) { m ->
            symtab[m.value] ?: m.value
        }
    }

    private fun baseEncode(c: Int, radix: Int): String {
        val prefix = if (c < radix) "" else baseEncode(c / radix, radix)
        val rem = c % radix
        val ch = if (rem > 35) (rem + 29).toChar() else rem.toString(36).first()
        return prefix + ch
    }

    private fun readJsQuotedString(text: String, startOffset: Int): Pair<String, Int>? {
        var i = startOffset
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length) return null
        val quote = text[i]
        if (quote != '\'' && quote != '"') return null
        i++
        val sb = StringBuilder()
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < text.length) {
                val next = text[i + 1]
                when (next) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    '\'' -> { sb.append('\''); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    else -> { sb.append(next); i += 2 }
                }
            } else if (ch == quote) {
                return sb.toString() to (i + 1)
            } else {
                sb.append(ch)
                i++
            }
        }
        return null
    }

    private fun readIntToken(text: String, startOffset: Int): Pair<Int, Int>? {
        var i = startOffset
        while (i < text.length && text[i].isWhitespace()) i++
        val start = i
        while (i < text.length && text[i].isDigit()) i++
        if (i == start) return null
        val num = text.substring(start, i).toIntOrNull() ?: return null
        return num to i
    }

    fun unescapeScriptText(raw: String): String = raw
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("\\u002F", "/", ignoreCase = true)
        .replace("\\x2F", "/", ignoreCase = true)
        .replace("\\x3A", ":", ignoreCase = true)
        .replace("\\u003A", ":", ignoreCase = true)
        .replace("\\/", "/")
        .replace("&amp;", "&")
}
