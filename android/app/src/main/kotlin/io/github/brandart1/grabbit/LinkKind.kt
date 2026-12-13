package io.github.brandart1.grabbit

/**
 * Which kind of link this is, for the per-kind defaults in Settings and for the
 * Instagram post path. Same rules as Dart's `linkKindOf` (lib/models.dart); both are
 * tested with the same cases (docs/channel-contract.md, "Link kinds").
 *
 * [videoKey] names the video default (format + quality) the kind uses: Instagram
 * posts and reels share one (a post turns out to be images or a video only after the
 * extractor has looked at it).
 */
enum class LinkKind(val wire: String, val videoKey: String) {
    YOUTUBE("youtube", "youtube"),
    TIKTOK("tiktok", "tiktok"),
    INSTAGRAM_REEL("instagram_reel", "instagram"),
    INSTAGRAM_POST("instagram_post", "instagram"),
    OTHER("other", "other");

    companion object {
        // Scheme, then the authority (host with optional user info and port), then the path.
        private val urlParts = Regex("^https?://([^/?#]*)([^?#]*)", RegexOption.IGNORE_CASE)

        // Like yt-dlp's InstagramIE: an optional user segment (not "share"), then p/tv/reel/reels.
        private val instagramMedia =
            Regex("^(?:/(?!share/)[^/]+)?/(p|tv|reels?)/([^/]+)", RegexOption.IGNORE_CASE)

        /** Lower-case host without user info, port, trailing dot or "www."; null if not http(s). */
        fun hostOf(url: String): String? {
            val m = urlParts.find(url.trim()) ?: return null
            var host = m.groupValues[1].substringAfterLast('@').lowercase()
            host = if (host.startsWith("[")) host.substringBefore(']') + "]" else host.substringBefore(':')
            host = host.trimEnd('.')
            if (host.startsWith("www.")) host = host.substring(4)
            return host.ifEmpty { null }
        }

        private fun pathOf(url: String): String = urlParts.find(url.trim())?.groupValues?.get(2) ?: ""

        private fun isHost(host: String, domain: String) = host == domain || host.endsWith(".$domain")

        fun isInstagramHost(host: String) = isHost(host, "instagram.com")

        /**
         * For an Instagram media link: the path type ("p", "tv", "reel" or "reels",
         * lower case) and the shortcode; null otherwise.
         */
        fun instagramMedia(url: String): Pair<String, String>? {
            val host = hostOf(url) ?: return null
            if (!isInstagramHost(host)) return null
            val m = instagramMedia.find(pathOf(url)) ?: return null
            return m.groupValues[1].lowercase() to m.groupValues[2]
        }

        fun of(url: String): LinkKind {
            val host = hostOf(url) ?: return OTHER
            return when {
                host == "youtu.be" || isHost(host, "youtube.com") || isHost(host, "youtube-nocookie.com") -> YOUTUBE
                isHost(host, "tiktok.com") -> TIKTOK
                isInstagramHost(host) ->
                    if (instagramMedia(url)?.first == "p") INSTAGRAM_POST else INSTAGRAM_REEL
                else -> OTHER
            }
        }
    }
}
