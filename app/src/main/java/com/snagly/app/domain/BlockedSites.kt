package com.snagly.app.domain

import android.net.Uri

/**
 * Exact Kotlin port of Snagly extension's BlockedSites domain & DRM safety checker.
 * Strictly blocks YouTube, Netflix, Prime Video, Hotstar, streaming CDNs, and embedded redirect URLs.
 */
object BlockedSites {

    data class Rule(
        val domain: String,
        val pathRegex: Regex? = null,
        val group: String
    )

    data class SafetyResult(
        val blocked: Boolean,
        val reason: String? = null,
        val host: String = "",
        val group: String? = null
    )

    private val amazonVideoPathRegex =
        Regex("(^|/)((gp/video|prime-video|primevideo))(/|$)", RegexOption.IGNORE_CASE)

    private val drmUriOrManifestRegex =
        Regex("(edef8ba9|9a04f079|drm_license|license\\.wv|clearkey|com\\.widevine\\.alpha|com\\.microsoft\\.playready|com\\.apple\\.fps)", RegexOption.IGNORE_CASE)

    private val adHostList = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "imasdk.googleapis.com",
        "2mdn.net", "moatads.com", "adnxs.com", "adsrvr.org", "taboola.com", "outbrain.com",
        "criteo.com", "pubmatic.com", "rubiconproject.com", "openx.net", "spotxchange.com",
        "teads.tv", "exoclick.com", "juicyads.com", "trafficjunky.net", "popads.net",
        "propellerads.com", "scorecardresearch.com", "omtrdc.net"
    )

    private val adPathRegex = Regex(
        "(^|[/_.-])(ads?|adv|advert|advertising|adserver|adserve|adtag|adunit|preroll|midroll|postroll|vast|vmap|sponsor|sponsored|commercial|beacon|telemetry|pixel)([/_.-]|$)",
        RegexOption.IGNORE_CASE
    )

    private val previewPathRegex = Regex(
        "(^|[/_.-])(previews?|thumbs?|thumbnails?|hover|teaser|trailers?|promo|intro|outro|sample|mediabook|storyboards?|sprites?|mosaic|poster|animated|loop|gifv?|vthumb|flipbook)([/_.-]|$)",
        RegexOption.IGNORE_CASE
    )

    private val rules: List<Rule> = buildList {
        fun addGroup(group: String, domains: List<String>, pathRegex: Regex? = null) {
            domains.forEach { d ->
                add(Rule(normHost(d), pathRegex, group))
            }
        }

        addGroup(
            "global",
            listOf(
                "netflix.com", "nflxvideo.net", "nflxso.net", "primevideo.com",
                "disneyplus.com", "disney.com", "dssott.com", "bamgrid.com",
                "max.com", "hbomax.com", "hbomaxcdn.com",
                "hulu.com", "huluim.com", "paramountplus.com", "peacocktv.com",
                "appletv.com", "tv.apple.com", "tv.youtube.com",
                "youtube.com", "youtu.be", "youtube-nocookie.com",
                "youtubekids.com", "youtube.googleapis.com", "googlevideo.com", "ytimg.com",
                "espn.com", "espnplus.com", "starz.com", "starzplay.com",
                "amcplus.com", "amc.com", "showtime.com", "mubi.com",
                "crunchyroll.com", "funimation.com", "britbox.com", "acorn.tv",
                "curiositystream.com", "discoveryplus.com", "fubo.tv", "sling.com",
                "directv.com", "philo.tv", "criterionchannel.com", "shudder.com",
                "tubitv.com", "pluto.tv"
            )
        )
        addGroup(
            "global",
            listOf("amazon.com", "amazon.co.uk", "amazon.in"),
            amazonVideoPathRegex
        )
        addGroup(
            "india",
            listOf(
                "jiohotstar.com", "hotstar.com", "jiocinema.com", "sonyliv.com",
                "zee5.com", "sunnxt.com", "aha.video", "hoichoi.tv",
                "erosnow.com", "lionsgateplay.com", "discoveryplus.in"
            )
        )
        addGroup(
            "uk-eu",
            listOf(
                "itv.com", "itvx.com", "channel4.com", "channel5.com",
                "nowtv.com", "sky.com", "skyshowtime.com", "rakuten.tv",
                "viaplay.com", "molotov.tv", "salto.fr", "joyn.de",
                "wowtv.de", "rtlplus.com", "ardmediathek.de", "zdf.de"
            )
        )
        addGroup(
            "anz",
            listOf(
                "stan.com.au", "binge.com.au", "foxtel.com.au", "kayosports.com.au",
                "optus.com.au", "threenow.co.nz", "tvnz.co.nz", "skygo.co.nz", "neon.co.nz"
            )
        )
        addGroup(
            "asia",
            listOf(
                "wetv.vip", "iq.com", "iqiyi.com", "youku.com", "v.qq.com",
                "tencentvideo.com", "viu.com", "rakuten-viki.com", "viki.com",
                "kocowa.com", "abema.tv", "unext.jp", "wowow.co.jp",
                "fod.fujitv.co.jp", "hulu.jp", "dmm.com"
            )
        )
        addGroup(
            "latam",
            listOf(
                "globoplay.globo.com", "globoplay.com", "telecine.com.br",
                "vix.com", "clarovideo.com", "crave.ca", "cbcgem.ca"
            )
        )
        addGroup(
            "creator-paid",
            listOf("fansly.com", "manyvids.com", "patreon.com")
        )
    }

    fun normHost(host: String?): String =
        (host ?: "").trim().lowercase().trimEnd('.')

    private fun hostMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    private fun parseHttpUri(raw: String?): Uri? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    fun matchUrl(rawUrl: String?, depth: Int = 0): Rule? {
        val uri = parseHttpUri(rawUrl) ?: return null
        val host = normHost(uri.host)
        val path = (uri.encodedPath ?: "").trimStart('/')

        for (rule in rules) {
            if (hostMatches(host, rule.domain)) {
                if (rule.pathRegex == null || rule.pathRegex.containsMatchIn(path)) {
                    return rule
                }
            }
        }

        if (depth < 2) {
            runCatching {
                for (paramName in uri.queryParameterNames) {
                    val value = uri.getQueryParameter(paramName)?.trim().orEmpty()
                    if (value.startsWith("http://", ignoreCase = true) ||
                        value.startsWith("https://", ignoreCase = true)
                    ) {
                        val nested = matchUrl(value, depth + 1)
                        if (nested != null) return nested
                    }
                }
            }
        }
        return null
    }

    fun isDrmUrl(rawUrl: String?): Boolean =
        drmUriOrManifestRegex.containsMatchIn(rawUrl.orEmpty())

    fun isAdOrPreviewUrl(rawUrl: String?): Boolean {
        val uri = parseHttpUri(rawUrl) ?: return false
        val host = normHost(uri.host)
        if (adHostList.any { hostMatches(host, it) }) return true
        val path = uri.encodedPath.orEmpty()
        if (adPathRegex.containsMatchIn(host + path) || previewPathRegex.containsMatchIn(path)) return true
        val query = uri.encodedQuery.orEmpty()
        if (Regex("(ad_?(id|unit|type|tag|slot|break)|vast|vmap)=", RegexOption.IGNORE_CASE).containsMatchIn(query)) {
            return true
        }
        return false
    }

    fun evaluate(vararg urls: String?): SafetyResult {
        val primary = parseHttpUri(urls.firstOrNull())
            ?: return SafetyResult(blocked = true, reason = "Enter a valid http:// or https:// video URL.")

        for (candidate in urls) {
            if (candidate.isNullOrBlank()) continue
            val matched = matchUrl(candidate)
            if (matched != null) {
                return SafetyResult(
                    blocked = true,
                    reason = "Downloads are blocked on ${matched.domain} (${matched.group} protected service).",
                    host = normHost(primary.host),
                    group = matched.group
                )
            }
            if (isDrmUrl(candidate)) {
                return SafetyResult(
                    blocked = true,
                    reason = "DRM-protected or encrypted streams (Widevine/PlayReady/FairPlay) are not supported.",
                    host = normHost(primary.host),
                    group = "drm"
                )
            }
        }

        return SafetyResult(
            blocked = false,
            host = normHost(primary.host)
        )
    }
}
