package com.espsmartapp

enum class StreamerProvider(
    val displayName: String,
    val domains: List<String>,
    val requiresWebViewSniffer: Boolean
) {
    EMBEDFLIX("EmbedFlix", listOf("embedflix.net"), true),
    UAUFLIX("UauFlix", listOf("uauflix"), true),
    PLAYERTV("PlayerTV", listOf("playertv.net"), true),
    MIXDROP("MixDrop", listOf("mixdrop"), true),
    STREAMTAPE("Streamtape", listOf("streamtape"), true),
    SBLANH("Sblanh / StreamWish", listOf("sblanh.com"), true),
    GOOGLE_VIDEO("GoogleVideo CDN", listOf("googlevideo.com/videoplayback"), false),
    AKAMAI("Akamai CDN", listOf("akamai"), false),
    DIRETO("Link Direto (M3U8 / MP4)", emptyList(), false);

    companion object {
        fun fromUrl(url: String): StreamerProvider {
            val lower = url.lowercase()
            return entries.firstOrNull { provider ->
                provider.domains.any { domain -> lower.contains(domain) }
            } ?: DIRETO
        }
    }
}

object StreamAllowRules {
    val allowedPathsAndParams = listOf(
        "/api/", "/asset/", "/assets/", "/v/", "/e/",
        "redirector", "token=", "contentId"
    )

    val mediaExtensions = listOf(".m3u8", ".mp4", ".ts", ".srt")

    val ignoredAssets = listOf(
        ".png", ".jpg", ".jpeg", ".gif", ".css", ".woff",
        "jquery", "recaptcha", "hls.js", "video.min.js",
        "videojs-chromecast", "videojs-mobile-ui",
        "p.jwpcdn.com", "ssl.p.jwpcdn.com"
    )

    fun isPlayableMediaUrl(url: String): Boolean {
        val cleanUrl = url.substringBefore("?").lowercase()
        if (ignoredAssets.any { url.lowercase().contains(it) }) return false
        return cleanUrl.endsWith(".m3u8") ||
            cleanUrl.endsWith(".mp4") ||
            url.lowercase().contains("googlevideo.com/videoplayback")
    }

    fun isAllowedStreamTraffic(url: String): Boolean {
        val lower = url.lowercase()
        if (ignoredAssets.any { lower.contains(it) }) return false
        val matchesDomain = StreamerProvider.entries.any { p ->
            p.domains.any { d -> lower.contains(d) }
        }
        val matchesPath = allowedPathsAndParams.any { lower.contains(it) }
        val matchesMedia = mediaExtensions.any { lower.contains(it) }
        return matchesDomain || matchesPath || matchesMedia
    }
}
