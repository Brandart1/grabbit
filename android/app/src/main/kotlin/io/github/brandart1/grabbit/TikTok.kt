package io.github.brandart1.grabbit

import org.json.JSONObject
import java.text.Normalizer

/**
 * TikTok via our Cloudflare Worker `grabbit-api` (server/): the Worker resolves the
 * link, the phone downloads the MP4 directly from TikTok's CDN. Pure logic here
 * (JVM-tested); the network part is [WorkerClient].
 */
object TikTok {
    /** TikTok links go to the Worker first; everything else stays on yt-dlp. */
    fun isTikTok(url: String): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "tiktok.com" || host.endsWith(".tiktok.com")
    }

    private val mediaDomains = listOf(
        "tiktok.com", "tiktokcdn.com", "tiktokcdn-us.com", "tiktokcdn-eu.com", "tiktokv.com",
        "tiktokv.us", "tiktokv.eu", "byteoversea.com", "ibytedtos.com", "muscdn.com",
    )

    /** Hosts a play URL from the Worker may point at (they get TikTok's cookies). */
    fun isMediaHost(host: String): Boolean {
        val h = host.lowercase()
        return mediaDomains.any { h == it || h.endsWith(".$it") }
    }

    /** Output formats the Worker path can make: MP4 as is, M4A from its audio track. */
    fun handles(format: String) = format == "mp4" || format == "m4a"

    data class Format(
        val url: String,
        val fallbackUrls: List<String>,
        val headers: Map<String, String>,
        val width: Int,
        val height: Int,
        val codec: String,
        val bitrate: Long,
        val size: Long,
    ) {
        /** "720p" etc. mean the short side, so portrait 720x1280 counts as 720. */
        val shortSide: Int get() = if (width > 0 && height > 0) minOf(width, height) else maxOf(width, height)
        val pixels: Long get() = width.toLong() * height
        val isH264: Boolean get() = codec == "h264"
    }

    data class Video(
        val id: String,
        val title: String?,
        val durationSec: Int?,
        val thumbnail: String?,
        val uploader: String?,
        val formats: List<Format>,
    )

    /** The Worker's `/v1/resolve` answer (server/README.md). Throws on anything unexpected. */
    fun parse(json: String): Video {
        val o = JSONObject(json)
        require(o.optString("platform") == "tiktok") { "not a TikTok answer" }
        val list = o.getJSONArray("formats")
        val formats = (0 until list.length()).mapNotNull { i ->
            val f = list.optJSONObject(i) ?: return@mapNotNull null
            val url = f.optString("url")
            if (!url.startsWith("https://")) return@mapNotNull null
            val fallbacks = f.optJSONArray("fallbackUrls")
            val headers = f.optJSONObject("headers")
            Format(
                url = url,
                fallbackUrls = (0 until (fallbacks?.length() ?: 0))
                    .map { fallbacks!!.optString(it) }.filter { it.startsWith("https://") },
                headers = headers?.keys()?.asSequence()
                    ?.associateWith { headers.optString(it) } ?: emptyMap(),
                width = f.optInt("width", 0),
                height = f.optInt("height", 0),
                codec = f.optString("codec").lowercase(),
                bitrate = f.optLong("bitrate", 0),
                size = f.optLong("size", 0),
            )
        }
        require(formats.isNotEmpty()) { "no formats" }
        val duration = o.optInt("duration", 0)
        return Video(
            id = o.getString("id"),
            title = o.optString("title").takeIf { !o.isNull("title") && it.isNotBlank() },
            durationSec = duration.takeIf { it > 0 },
            thumbnail = o.optString("thumbnail").takeIf { it.startsWith("https://") },
            uploader = o.optString("uploader").takeIf { !o.isNull("uploader") && it.isNotBlank() },
            formats = formats,
        )
    }

    private val bigFirst = compareByDescending<Format> { it.shortSide }
        .thenByDescending { it.pixels }.thenByDescending { it.bitrate }
    private val smallFirst = compareBy<Format> { it.shortSide }.thenBy { it.pixels }
        .thenBy { if (it.size > 0) it.size else Long.MAX_VALUE }.thenBy { it.bitrate }

    /**
     * The format for the user's quality (docs/channel-contract.md, "Formats"):
     * - best: highest resolution H.264 (plays everywhere), else highest overall
     * - max: highest resolution, any codec
     * - 1080 / 720: best at or below that (short side), H.264 preferred; else the smallest
     * - smallest: lowest resolution, then smallest file
     * M4A only needs the audio track, which every format has: the smallest download.
     */
    fun pick(formats: List<Format>, format: String, quality: String): Format? {
        if (formats.isEmpty()) return null
        if (Formats.isAudio(format)) return formats.sortedWith(smallFirst.thenBy { !it.isH264 }).first()
        return when (quality) {
            "max" -> formats.sortedWith(bigFirst).first()
            "smallest" -> formats.sortedWith(smallFirst).first()
            "1080", "720" -> {
                val cap = quality.toInt()
                val fit = formats.filter { it.shortSide in 1..cap }
                if (fit.isEmpty()) formats.sortedWith(smallFirst).first()
                else (fit.filter { it.isH264 }.ifEmpty { fit }).sortedWith(bigFirst).first()
            }
            else -> (formats.filter { it.isH264 }.ifEmpty { formats }).sortedWith(bigFirst).first()
        }
    }

    /**
     * Like yt-dlp's `%(title).60B_%(id).24B.%(ext)s` with --restrict-filenames:
     * ASCII only (accents dropped), no spaces, title cut to 60 bytes.
     */
    fun fileName(title: String?, id: String, ext: String): String {
        val ascii = Normalizer.normalize(title ?: "", Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^A-Za-z0-9.\\-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_', '.', '-')
            .take(60)
            .trimEnd('_', '.', '-')
        val safeId = id.replace(Regex("[^A-Za-z0-9\\-]+"), "").take(24).ifEmpty { "video" }
        return (if (ascii.isEmpty()) safeId else "${ascii}_$safeId") + ".$ext"
    }

    /** The `getInfo` map (docs/channel-contract.md) for the Grab page. */
    fun infoMap(v: Video): Map<String, Any?> {
        // A small H.264 stream is quickest to open for the preview frame.
        val preview = v.formats.filter { it.isH264 }.ifEmpty { v.formats }.sortedWith(smallFirst).first()
        return mapOf(
            "title" to v.title,
            "durationMs" to v.durationSec?.let { it * 1000L },
            "thumbnailUrl" to v.thumbnail,
            "previewUrl" to preview.url,
            "previewHeaders" to preview.headers,
            "previewIsHls" to false,
            "isLive" to false,
        )
    }
}
