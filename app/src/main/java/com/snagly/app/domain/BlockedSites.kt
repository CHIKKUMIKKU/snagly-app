package com.snagly.app.domain

import android.net.Uri

/**
 * Exact Kotlin port of Snagly extension's BlockedSites + Detect.isJunk / PPHLS.isAdUrl / isPreviewUrl.
 * Blocks YouTube, DRM streaming services, ad networks and VAST/VMAP pre-rolls.
 * Video LENGTH is never used to decide whether something is an ad (a 1 second main video is still a video).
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
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "google-analytics.com",
        "googletagmanager.com", "imasdk.googleapis.com", "2mdn.net", "moatads.com", "adnxs.com",
        "adsrvr.org", "advertising.com", "taboola.com", "outbrain.com", "criteo.com", "criteo.net",
        "pubmatic.com", "rubiconproject.com", "openx.net", "smartadserver.com", "spotxchange.com",
        "spotx.tv", "springserve.com", "teads.tv", "tremorhub.com", "adform.net",
        "amazon-adsystem.com", "serving-sys.com", "innovid.com", "jwpltx.com", "scorecardresearch.com",
        "imrworldwide.com", "yieldmo.com", "primis.tech", "adcolony.com", "unityads.unity3d.com",
        "applovin.com", "vungle.com", "inmobi.com", "chartboost.com", "ads.yahoo.com",
        "ads.twitter.com", "adtech.com", "freewheel.tv", "fwmrm.net", "btrll.com", "bidswitch.net",
        "lijit.com", "sharethrough.com", "gumgum.com", "vidazoo.com", "adskeeper.com", "mgid.com",
        "exoclick.com", "exosrv.com", "juicyads.com", "trafficjunky.net", "trafficfactory.biz",
        "popads.net", "propellerads.com", "adsterra.com", "adxpansion.com", "adnium.com",
        "aniview.com", "brid.tv", "clickadu.com", "connatix.com", "ero-advertising.com",
        "flashtalking.com", "lkqd.net", "magsrv.com", "realsrv.com", "tsyndicate.com",
        "vidoomy.com", "omtrdc.net", "demdex.net"
    )

    // Only ad-specific tokens. Generic words (campaign, creative, commercial, sponsor, track, pixel, beacon...)
    // used to be here and silently dropped real videos / HLS segments whose paths happened to contain them.
    private val adPathRegex = Regex(
        "(^|[/_.-])(ads?|adserver|adserve|adservice|adsystem|advert|adverts|advertising|advertisement|adnxs|adsterra|adxpansion|adnium|aniview|bidswitch|bumper|clickadu|connatix|criteo|doubleclick|ero-?advertising|exoclick|exosrv|flashtalking|googlesyndication|googleadservices|imasdk|innovid|juicyads|lkqd|magsrv|mid-?roll|openx|outstream|popads|post-?roll|pre-?roll|pubmatic|realsrv|rubiconproject|skip-?ad|spotx|springserve|teads|trafficfactory|trafficjunky|tsyndicate|vast|vidoomy|vmap|vpaid|yieldmo|adtag|adunit|ad_?media|ad_?src|ad_?source)([/_.-]|$)",
        RegexOption.IGNORE_CASE
    )

    private val adQueryRegex = Regex(
        "[?&](ad_?(id|unit|type|tag|slot|break|position|format|url|src|media)|adunit|adtag|adsystem|vast|vmap|preroll|midroll|postroll|is_ad|campaign_?id|creative_?id|tracking_?id)=",
        RegexOption.IGNORE_CASE
    )

    // HARD: these are never the video a person wants (image strips, hover sprites, storyboards).
    private val previewPathRegex = Regex(
        "(^|[/_.-])(thumbs?|thumbnails?|storyboards?|sprites?|mosaic|vthumb|flipbook|hover|poster|preview_vid|p_vid|lowres|160p|180p)([/_.-]|$)",
        RegexOption.IGNORE_CASE
    )

    // SOFT: trailers / teasers / intros can be real content too. They are ranked LOWER but still shown
    // in the "other videos" list instead of being thrown away.
    private val softPreviewRegex = Regex(
        "(^|[/_.-])(previews?|teasers?|trailers?|promo|promos|intro|outro|sample|snippet|loop|gifv?|animated|mediabook)([/_.-]|$)",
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

    fun rootHost(host: String?): String {
        val parts = normHost(host).removePrefix("www.").split('.').filter { it.isNotEmpty() }
        return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else parts.firstOrNull().orEmpty()
    }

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

    fun isAdNetworkHost(rawUrl: String?): Boolean {
        val uri = parseHttpUri(rawUrl) ?: return false
        val host = normHost(uri.host)
        return adHostList.any { hostMatches(host, it) }
    }

    fun isAdOrPreviewUrl(rawUrl: String?): Boolean {
        val uri = parseHttpUri(rawUrl) ?: return false
        val host = normHost(uri.host)
        if (adHostList.any { hostMatches(host, it) }) return true
        val path = uri.encodedPath.orEmpty()
        if (adPathRegex.containsMatchIn(host + path) || previewPathRegex.containsMatchIn(path)) return true
        if (adQueryRegex.containsMatchIn(rawUrl.orEmpty())) return true
        return false
    }

    /** Soft hint only: used to demote (never to delete) a candidate in ranking. */
    fun isSoftPreviewHint(rawUrl: String?): Boolean {
        val uri = parseHttpUri(rawUrl) ?: return false
        return softPreviewRegex.containsMatchIn(uri.encodedPath.orEmpty())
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
