package io.github.brandart1.grabbit

import org.json.JSONObject
import java.text.Normalizer

/**
 * TikTok via our Cloudflare Worker `grabbit-api` (server/): the Worker resolves the
 * link, the phone downloads the MP4 directly from TikTok's CDN (a video-only gear
 * plus its sound are muxed by [Muxer]). Pure logic here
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

    /** Something the phone downloads from TikTok's CDN. */
    interface Media {
        val url: String
        val fallbackUrls: List<String>
        val headers: Map<String, String>
        /** Bytes, 0 = unknown. */
        val size: Long
    }

    data class Format(
        override val url: String,
        override val fallbackUrls: List<String>,
        override val headers: Map<String, String>,
        val width: Int,
        val height: Int,
        val codec: String,
        val bitrate: Long,
        override val size: Long,
        /** False for the Worker's `videoOnly` gears (fragmented MP4 without sound). */
        val hasAudio: Boolean = true,
        /** For video-only gears: the `id` of the matching [Audio], if known. */
        val audioId: String? = null,
    ) : Media {
        /** "720p" etc. mean the short side, so portrait 720x1280 counts as 720. */
        val shortSide: Int get() = if (width > 0 && height > 0) minOf(width, height) else maxOf(width, height)
        val pixels: Long get() = width.toLong() * height
        val isH264: Boolean get() = codec == "h264"
    }

    /** The Worker's `audio` entries: fragmented MP4 with AAC, the sound of the video-only gears. */
    data class Audio(
        val id: String?,
        override val url: String,
        override val fallbackUrls: List<String>,
        override val headers: Map<String, String>,
        val bitrate: Long,
        override val size: Long,
    ) : Media

    /** A picture of a photo post (slideshow), JPEG from TikTok's CDN. */
    data class Picture(
        override val url: String,
        override val fallbackUrls: List<String>,
        override val headers: Map<String, String>,
        val width: Int,
        val height: Int,
    ) : Media {
        override val size: Long get() = 0
    }

    data class Video(
        val id: String,
        val title: String?,
        val durationSec: Int?,
        val thumbnail: String?,
        val uploader: String?,
        /** Files with video and sound. */
        val formats: List<Format>,
        /** Files with video only (need one of [audio]); empty when [audio] is. */
        val videoOnly: List<Format> = emptyList(),
        val audio: List<Audio> = emptyList(),
        /** A photo post (the Worker's `kind: "images"`): its pictures in order; no video then. */
        val pictures: List<Picture> = emptyList(),
    ) {
        /** Everything with a video track. */
        val allVideo: List<Format> get() = formats + videoOnly

        val isPhotoPost: Boolean get() = pictures.isNotEmpty()

        /** For History and the Grab page: the caption, else "Photos by @user" for a photo post. */
        val displayTitle: String? get() = title ?: if (isPhotoPost) uploader?.let { "Photos by @$it" } else null
    }

    private fun urlsOf(o: JSONObject): Triple<String, List<String>, Map<String, String>>? {
        val url = o.optString("url")
        if (!url.startsWith("https://")) return null
        val fallbacks = o.optJSONArray("fallbackUrls")
        val headers = o.optJSONObject("headers")
        return Triple(
            url,
            (0 until (fallbacks?.length() ?: 0)).map { fallbacks!!.optString(it) }.filter { it.startsWith("https://") },
            headers?.keys()?.asSequence()?.associateWith { headers.optString(it) } ?: emptyMap(),
        )
    }

    private fun stringOrNull(o: JSONObject, key: String) =
        o.optString(key).takeIf { !o.isNull(key) && it.isNotBlank() }

    private fun parseFormats(list: org.json.JSONArray?, hasAudio: Boolean): List<Format> =
        (0 until (list?.length() ?: 0)).mapNotNull { i ->
            val f = list!!.optJSONObject(i) ?: return@mapNotNull null
            val (url, fallbacks, headers) = urlsOf(f) ?: return@mapNotNull null
            Format(
                url = url,
                fallbackUrls = fallbacks,
                headers = headers,
                width = f.optInt("width", 0),
                height = f.optInt("height", 0),
                codec = f.optString("codec").lowercase(),
                bitrate = f.optLong("bitrate", 0),
                size = f.optLong("size", 0),
                hasAudio = hasAudio,
                audioId = if (hasAudio) null else stringOrNull(f, "audioId"),
            )
        }

    private fun parsePictures(list: org.json.JSONArray?): List<Picture> =
        (0 until (list?.length() ?: 0)).mapNotNull { i ->
            val p = list!!.optJSONObject(i) ?: return@mapNotNull null
            val (url, fallbacks, headers) = urlsOf(p) ?: return@mapNotNull null
            Picture(url, fallbacks, headers, p.optInt("width", 0), p.optInt("height", 0))
        }

    /**
     * The Worker's `/v1/resolve` answer (server/README.md). Throws on anything unexpected.
     * A photo post (`kind: "images"`, only sent because [WorkerClient] asks with `images=1`)
     * has [Video.pictures] and no formats.
     */
    fun parse(json: String): Video {
        val o = JSONObject(json)
        require(o.optString("platform") == "tiktok") { "not a TikTok answer" }
        if (o.optString("kind") == "images") {
            val pictures = parsePictures(o.optJSONArray("images"))
            require(pictures.isNotEmpty()) { "no pictures" }
            return Video(
                id = o.getString("id"),
                title = stringOrNull(o, "title"),
                durationSec = null,
                thumbnail = o.optString("thumbnail").takeIf { it.startsWith("https://") },
                uploader = stringOrNull(o, "uploader"),
                formats = emptyList(),
                pictures = pictures,
            )
        }
        val formats = parseFormats(o.getJSONArray("formats"), hasAudio = true)
        val audioList = o.optJSONArray("audio")
        val audio = (0 until (audioList?.length() ?: 0)).mapNotNull { i ->
            val a = audioList!!.optJSONObject(i) ?: return@mapNotNull null
            val (url, fallbacks, headers) = urlsOf(a) ?: return@mapNotNull null
            Audio(stringOrNull(a, "id"), url, fallbacks, headers, a.optLong("bitrate", 0), a.optLong("size", 0))
        }
        // Video-only files are useless without a sound file.
        val videoOnly = if (audio.isEmpty()) emptyList() else parseFormats(o.optJSONArray("videoOnly"), hasAudio = false)
        require(formats.isNotEmpty() || videoOnly.isNotEmpty()) { "no formats" }
        val duration = o.optInt("duration", 0)
        return Video(
            id = o.getString("id"),
            title = stringOrNull(o, "title"),
            durationSec = duration.takeIf { it > 0 },
            thumbnail = o.optString("thumbnail").takeIf { it.startsWith("https://") },
            uploader = stringOrNull(o, "uploader"),
            formats = formats,
            videoOnly = videoOnly,
            audio = audio,
        )
    }

    // At the same resolution a file with sound wins: nothing to mux.
    private val bigFirst = compareByDescending<Format> { it.shortSide }
        .thenByDescending { it.pixels }.thenByDescending { it.hasAudio }.thenByDescending { it.bitrate }
    private val smallFirst = compareBy<Format> { it.shortSide }.thenBy { it.pixels }
        .thenBy { if (it.size > 0) it.size else Long.MAX_VALUE }.thenBy { it.bitrate }

    /**
     * The video for the user's quality (docs/channel-contract.md, "TikTok via the Worker"),
     * from files with sound and video-only files alike:
     * - best: highest-resolution H.264 (plays everywhere), else highest overall. Never trades
     *   H.264 for resolution; that is what max is for.
     * - max: highest resolution, any codec (often an H.265 video-only gear)
     * - 1080 / 720: best at or below that (short side), H.264 preferred; else the smallest
     * - smallest: lowest resolution, then smallest file
     * At equal resolution a file with sound beats a video-only one.
     */
    fun pick(formats: List<Format>, quality: String): Format? {
        if (formats.isEmpty()) return null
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
     * What to download: [video] (null = sound only) and [audio] (null = [video] has its
     * own sound). Video-only + audio is muxed into one MP4 after the download.
     */
    data class Choice(val video: Format?, val audio: Audio?)

    /** The sound for a video-only gear: the one it names, else the best. */
    fun audioFor(v: Video, f: Format): Audio? =
        v.audio.firstOrNull { f.audioId != null && it.id == f.audioId } ?: v.audio.maxByOrNull { it.bitrate }

    /**
     * The files for [format] (mp4/m4a) and [quality]. M4A: the separate sound file when
     * there is one (highest bitrate; lowest for smallest), else the smallest file with sound.
     */
    fun choose(v: Video, format: String, quality: String): Choice? {
        if (Formats.isAudio(format)) {
            if (v.audio.isNotEmpty()) {
                val a = if (quality == "smallest") v.audio.minBy { it.bitrate } else v.audio.maxBy { it.bitrate }
                return Choice(null, a)
            }
            val f = v.formats.sortedWith(smallFirst.thenBy { !it.isH264 }).firstOrNull() ?: return null
            return Choice(f, null)
        }
        val f = pick(v.allVideo, quality) ?: return null
        if (f.hasAudio) return Choice(f, null)
        return Choice(f, audioFor(v, f) ?: return null)
    }

    /**
     * Progress over several parallel downloads: 0..100 (or -1 while any size is unknown)
     * and the ETA in seconds (-1 unknown). [sizes]: expected bytes, 0 = unknown.
     */
    class Progress(sizes: List<Long>, private val startedNs: Long) {
        private val done = LongArray(sizes.size)
        private val total = sizes.toLongArray()

        @Synchronized
        fun update(part: Int, bytes: Long, size: Long, nowNs: Long): Pair<Double, Int> {
            done[part] = bytes
            if (size > 0) total[part] = size
            if (total.any { it <= 0 }) return -1.0 to -1
            val all = total.sum()
            val got = done.sum()
            val secs = (nowNs - startedNs) / 1e9
            val eta = if (got > 0 && secs > 0.5) ((all - got).coerceAtLeast(0) * secs / got).toInt() else -1
            return (got * 100.0 / all).coerceAtMost(100.0) to eta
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

    /**
     * File name of picture [index] (0-based) of [count] of a photo post: like [fileName] plus
     * `_<n>` (from 1, zero-padded to the width of [count] so the files sort in order).
     */
    fun pictureFileName(title: String?, id: String, index: Int, count: Int, ext: String): String {
        val n = (index + 1).toString().padStart(count.toString().length, '0')
        return fileName(title, id, ext).removeSuffix(".$ext") + "_$n.$ext"
    }

    /** The `getInfo` map (docs/channel-contract.md) for the Grab page. */
    fun infoMap(v: Video): Map<String, Any?> {
        if (v.isPhotoPost) {
            return mapOf(
                "title" to v.displayTitle,
                "durationMs" to null,
                "thumbnailUrl" to (v.thumbnail ?: v.pictures.first().url),
                "previewUrl" to null,
                "previewHeaders" to emptyMap<String, String>(),
                "previewIsHls" to false,
                "isLive" to false,
                "sizes" to emptyMap<String, Long>(),
                "imageCount" to v.pictures.size,
                "videoCount" to 0,
            )
        }
        // A small H.264 stream is quickest to open for the preview frame; it needs no sound.
        val preview = v.allVideo.filter { it.isH264 }.ifEmpty { v.allVideo }.sortedWith(smallFirst).first()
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
