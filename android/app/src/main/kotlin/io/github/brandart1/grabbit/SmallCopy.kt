package io.github.brandart1.grabbit

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Share a smaller copy": a finished video re-encoded to H.264/AAC MP4 that fits a
 * target size, for messaging apps. Pure planning in [plan] (JVM-tested); the media3
 * Transformer run in [SmallCopyMaker].
 *
 * Why these numbers (docs/channel-contract.md, "Smaller copies"):
 * - WhatsApp sends a video message as at most 720p ("HD"; 480p "SD") and re-encodes
 *   what it gets, so a source above that only costs upload time; a file sent as a
 *   document is kept as is (up to 2 GB). A copy of ~100 MB at ≤ 1080p uploads in
 *   reasonable time on mobile data and leaves WhatsApp's own HD step good input.
 * - Resolution follows the bitrate the size allows, after Android's guidance for
 *   shared video (developer.android.com/media/optimize/sharing): ≥ 5 Mbps → 1080p,
 *   1.5–5 Mbps → 720p, below that SD (480p; 360p under 0.7 Mbps). Per tier the bitrate
 *   is capped where more bits stop helping (1080p 8 Mbps, 720p 5 Mbps — Android
 *   recommends 4–5 Mbps at 720p for sharing —, 480p 2.5 Mbps, 360p 1.2 Mbps), and never
 *   above the source's own video bitrate. Never upscaled.
 * - Audio AAC 128 kbps (96 kbps when the whole copy has less than 1 Mbps).
 */
object SmallCopy {
    /** Default target: ~100 MB (decimal, like file managers and messengers count). */
    const val DEFAULT_TARGET_BYTES = 100_000_000L

    /** Container overhead and encoder overshoot the plan leaves room for. */
    const val OVERHEAD = 0.95

    const val MIN_VIDEO_BPS = 250_000

    data class Tier(val shortSide: Int, val minBps: Int, val maxBps: Int)

    /** Highest first: a tier is used when the bitrate budget reaches its [Tier.minBps]. */
    val tiers = listOf(
        Tier(1080, 5_000_000, 8_000_000),
        Tier(720, 1_500_000, 5_000_000),
        Tier(480, 700_000, 2_500_000),
        Tier(360, 0, 1_200_000),
    )

    /** What is known about the original file. 0 = unknown. */
    data class Source(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        /** Bits per second of the video track (0 = unknown). */
        val videoBps: Long,
        val fileBytes: Long,
        /** H.264 video + AAC (or no) audio in MP4: plays everywhere as is. */
        val isH264Mp4: Boolean,
    ) {
        val shortSide: Int get() = if (width > 0 && height > 0) minOf(width, height) else maxOf(width, height)
    }

    data class Plan(
        /** False: the original already fits and plays everywhere; share it as is. */
        val reencode: Boolean,
        /** Short side of the output in pixels (even). */
        val shortSide: Int,
        val videoBps: Int,
        val audioBps: Int,
        /** Expected size of the copy (or the original's size when not re-encoded). */
        val estimatedBytes: Long,
        /** False when even the lowest settings exceed the target (very long videos). */
        val fits: Boolean,
    )

    private fun even(n: Int) = n - (n and 1)

    fun plan(src: Source, targetBytes: Long = DEFAULT_TARGET_BYTES): Plan {
        val srcShort = src.shortSide
        if (src.isH264Mp4 && src.fileBytes in 1..targetBytes && srcShort in 1..1080) {
            return Plan(false, srcShort, 0, 0, src.fileBytes, true)
        }
        val seconds = src.durationMs / 1000.0
        if (seconds <= 0) {
            // Length unknown: a safe middle (720p at 4 Mbps).
            val side = if (srcShort > 0) even(minOf(720, srcShort)) else 720
            return Plan(true, side, 4_000_000, 128_000, 0, true)
        }
        val totalBps = targetBytes * 8.0 * OVERHEAD / seconds
        val audio = if (totalBps < 1_000_000) 96_000 else 128_000
        val budget = (totalBps - audio).coerceAtLeast(0.0)
        val tier = tiers.first { budget >= it.minBps }
        var video = minOf(budget, tier.maxBps.toDouble())
        if (src.videoBps > 0) video = minOf(video, src.videoBps.toDouble())
        val videoBps = video.toInt().coerceAtLeast(MIN_VIDEO_BPS)
        val side = even(if (srcShort > 0) minOf(tier.shortSide, srcShort) else tier.shortSide)
        val estimated = ((videoBps + audio) * seconds / 8 / OVERHEAD).toLong()
        return Plan(true, side, videoBps, audio, estimated, estimated <= targetBytes)
    }

    // ---- re-download instead of re-encode ------------------------------------------------

    /**
     * Sites whose videos are fetched again in a size that fits instead of being
     * re-encoded (much faster for long videos: a 1 h 4K VP9 original took ages through
     * the Transformer). Picture posts are never offered a smaller copy.
     */
    fun canRedownload(url: String?): Boolean {
        if (url.isNullOrBlank() || !url.startsWith("http")) return false
        return LinkKind.of(url) in setOf(LinkKind.YOUTUBE, LinkKind.TIKTOK, LinkKind.INSTAGRAM_REEL, LinkKind.INSTAGRAM_POST)
    }

    /** One format of yt-dlp's info JSON, as far as the choice needs it. */
    data class Fmt(
        val id: String,
        val vcodec: String,
        val acodec: String,
        val width: Int,
        val height: Int,
        /** kbit/s, 0 = unknown. */
        val tbr: Double,
        /** Exact or approximate bytes of the whole video, 0 = unknown. */
        val filesize: Long,
        val protocol: String,
    ) {
        val isHls get() = protocol.startsWith("m3u8")
        val shortSide get() = if (width > 0 && height > 0) minOf(width, height) else maxOf(width, height)
        val isH264 get() = vcodec.startsWith("avc1") || vcodec.startsWith("h264")
        val hasVideo get() = vcodec.isNotEmpty() && vcodec != "none"
        val isAac get() = acodec.startsWith("mp4a") || acodec == "aac"
        val hasAudio get() = acodec.isNotEmpty() && acodec != "none"

        /** Bytes for [seconds] of the video ([wholeSeconds] = its length; the file size only counts for the whole). */
        fun bytesFor(seconds: Double, wholeSeconds: Double): Long? = when {
            filesize > 0 && wholeSeconds > 0 -> (filesize * (seconds / wholeSeconds)).toLong()
            tbr > 0 && seconds > 0 -> (tbr * 1000 / 8 * seconds).toLong()
            else -> null
        }
    }

    /** The formats and length (seconds, 0 unknown) of a yt-dlp info JSON. */
    fun formatsOf(json: String): Pair<List<Fmt>, Double> {
        val info = org.json.JSONObject(json)
        val list = info.optJSONArray("formats") ?: org.json.JSONArray()
        fun num(o: org.json.JSONObject, k: String): Double = o.optDouble(k, 0.0).takeIf { !it.isNaN() } ?: 0.0
        val formats = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.map { f ->
            Fmt(
                id = f.optString("format_id"),
                vcodec = f.optString("vcodec", "none").let { if (it == "null") "none" else it },
                acodec = f.optString("acodec", "none").let { if (it == "null") "none" else it },
                width = f.optInt("width"),
                height = f.optInt("height"),
                tbr = num(f, "tbr"),
                filesize = num(f, "filesize").toLong().takeIf { it > 0 } ?: num(f, "filesize_approx").toLong(),
                protocol = f.optString("protocol"),
            )
        }.filter { it.id.isNotEmpty() }
        return formats to num(info, "duration")
    }

    /** What to download for the copy. */
    data class Pick(
        /** yt-dlp format ids, e.g. "136+140". */
        val formatIds: String,
        val shortSide: Int,
        val estimatedBytes: Long,
        /** False: nothing fits the target; this is the smallest sensible quality (≈ 360p). */
        val fits: Boolean,
    )

    /** Below this the copy gets too blurry to bother; a long video is rather sent larger. */
    const val MIN_SHORT_SIDE = 360

    /**
     * The best H.264 + AAC version of a video that fits [targetBytes] for [seconds] of it
     * (the whole video or a section; [wholeSeconds] = its length): highest resolution
     * (≤ 1080p short side, like [plan]) whose estimate (file size, else bitrate × time)
     * stays within [OVERHEAD] of the target; at equal resolution the larger estimate
     * (better bitrate). Video and sound may be one format or two. [hlsOnly]: only HLS
     * video-only + HLS audio ([HlsSection] for sections). Nothing fits → the smallest
     * estimate at the lowest resolution ≥ [MIN_SHORT_SIDE], `fits = false`; below that
     * only when the video has nothing higher. Null when
     * there is no H.264 + AAC at all (or no size can be estimated).
     */
    fun pickFormats(
        formats: List<Fmt>, seconds: Double, wholeSeconds: Double, targetBytes: Long, hlsOnly: Boolean,
        /** Never above the original (its short side; 0 = unknown), and never above 1080p. */
        maxShortSide: Int = 1080,
    ): Pick? {
        val cap = if (maxShortSide in 1..1080) maxOf(maxShortSide, MIN_SHORT_SIDE) else 1080
        if (seconds <= 0) return null
        val audios = formats.filter { !it.hasVideo && it.isAac && (!hlsOnly || it.isHls) }
        val videos = formats.filter { it.hasVideo && it.isH264 && it.shortSide in 1..cap && (!hlsOnly || it.isHls) }
        val combos = mutableListOf<Pick>()
        for (v in videos) {
            val vBytes = v.bytesFor(seconds, wholeSeconds) ?: continue
            if (v.hasAudio) {
                if (!v.isAac || hlsOnly) continue
                combos += Pick(v.id, v.shortSide, vBytes, true)
            } else {
                for (a in audios) {
                    val aBytes = a.bytesFor(seconds, wholeSeconds) ?: continue
                    combos += Pick("${v.id}+${a.id}", v.shortSide, vBytes + aBytes, true)
                }
            }
        }
        if (combos.isEmpty()) return null
        val budget = (targetBytes * OVERHEAD).toLong()
        // Never below 360p while there is 360p or more (144p "fits" an hour, but is useless).
        val usable = combos.filter { it.shortSide >= MIN_SHORT_SIDE }.ifEmpty { combos }
        val fitting = usable.filter { it.estimatedBytes <= budget }
        if (fitting.isNotEmpty()) {
            return fitting.maxWith(compareBy<Pick> { it.shortSide }.thenBy { it.estimatedBytes })
        }
        val side = usable.minOf { it.shortSide }
        val fallback = usable.filter { it.shortSide == side }.minBy { it.estimatedBytes }
        return fallback.copy(fits = false)
    }

    /**
     * TikTok: the Worker's MP4 with sound (H.264 first) that fits for [seconds] of the
     * video ([wholeSeconds] long; the whole file is downloaded, a section cut after, so
     * the estimate is proportional), highest resolution ≤ 1080p; nothing fits → the
     * smallest. Null when there are none.
     */
    fun pickTikTok(
        formats: List<TikTok.Format>, seconds: Double, wholeSeconds: Double, targetBytes: Long, maxShortSide: Int = 1080,
    ): Pair<TikTok.Format, Boolean>? {
        val cap = if (maxShortSide in 1..1080) maxOf(maxShortSide, MIN_SHORT_SIDE) else 1080
        val withSound = formats.filter { it.hasAudio && it.shortSide <= cap }.ifEmpty { formats.filter { it.hasAudio } }
        val candidates = withSound.filter { it.isH264 }.ifEmpty { withSound }
        if (candidates.isEmpty()) return null
        fun estimate(f: TikTok.Format): Long = when {
            f.size > 0 && wholeSeconds > 0 && seconds > 0 -> (f.size * (seconds / wholeSeconds).coerceAtMost(1.0)).toLong()
            f.size > 0 -> f.size
            f.bitrate > 0 && seconds > 0 -> (f.bitrate / 8.0 * seconds).toLong()
            else -> Long.MAX_VALUE
        }
        val budget = (targetBytes * OVERHEAD).toLong()
        val fitting = candidates.filter { estimate(it) <= budget }
        if (fitting.isNotEmpty()) {
            return fitting.maxWith(compareBy<TikTok.Format> { it.shortSide }.thenBy { estimate(it) }) to true
        }
        return candidates.minBy { estimate(it) } to false
    }

    /** Where the copy of [original] is kept: next to it, `<name>_small.mp4`. */
    fun outputFor(original: File): File = File(original.parentFile, "${original.nameWithoutExtension}_small.mp4")

    /** A copy made earlier (newer than the original, not empty) is shared again. */
    fun isCached(original: File, copy: File): Boolean =
        copy.isFile && copy.length() > 0 && copy.lastModified() >= original.lastModified()

    /** Reads [Source] from a file with Android's MediaExtractor. */
    fun probe(file: File): Source {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var duration = 0L
            var width = 0
            var height = 0
            var videoBps = 0L
            var videoMime: String? = null
            var audioOk = true
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (f.containsKey(MediaFormat.KEY_DURATION)) duration = maxOf(duration, f.getLong(MediaFormat.KEY_DURATION) / 1000)
                if (mime.startsWith("video/") && videoMime == null) {
                    videoMime = mime
                    width = f.getInteger(MediaFormat.KEY_WIDTH)
                    height = f.getInteger(MediaFormat.KEY_HEIGHT)
                    if (f.containsKey(MediaFormat.KEY_BIT_RATE)) videoBps = f.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                } else if (mime.startsWith("audio/") && mime != MediaFormat.MIMETYPE_AUDIO_AAC) {
                    audioOk = false
                }
            }
            if (videoMime == null) throw IllegalArgumentException("This file has no video")
            // Bitrate unknown: the whole file's average is an upper bound for the video's.
            if (videoBps <= 0 && duration > 0) videoBps = file.length() * 8 * 1000 / duration
            val mp4 = file.extension.lowercase() in setOf("mp4", "m4v", "mov")
            return Source(duration, width, height, videoBps, file.length(),
                mp4 && audioOk && videoMime == MediaFormat.MIMETYPE_VIDEO_AVC)
        } finally {
            extractor.release()
        }
    }
}

/** Runs a [SmallCopy.Plan] with the media3 Transformer (blocking, worker thread). */
object SmallCopyMaker {
    class CancelledException : Exception("cancelled")
    class FailedException(message: String, cause: Throwable? = null) : Exception(message, cause)

    private val main = Handler(Looper.getMainLooper())

    @OptIn(UnstableApi::class)
    fun make(
        context: Context,
        input: File,
        output: File,
        plan: SmallCopy.Plan,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ) {
        val finished = CountDownLatch(1)
        var failure: Throwable? = null
        var transformer: Transformer? = null
        val app = context.applicationContext
        main.post {
            try {
                val encoders = DefaultEncoderFactory.Builder(app)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(plan.videoBps).build())
                    .setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(plan.audioBps).build())
                    // A phone whose encoder can't do the size/bitrate gets the closest it can.
                    .setEnableFallback(true)
                    .build()
                val t = Transformer.Builder(app)
                    .setLooper(Looper.getMainLooper())
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoders)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            finished.countDown()
                        }

                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            failure = exportException
                            finished.countDown()
                        }
                    })
                    .build()
                val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                    .setEffects(Effects(emptyList(), listOf(Presentation.createForShortSide(plan.shortSide))))
                    .build()
                val composition = Composition.Builder(EditedMediaItemSequence.Builder(item).build())
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()
                t.start(composition, output.absolutePath)
                transformer = t
            } catch (e: Throwable) {
                failure = e
                finished.countDown()
            }
        }
        val holder = ProgressHolder()
        while (!finished.await(400, TimeUnit.MILLISECONDS)) {
            if (cancelled()) {
                main.post { transformer?.cancel() }
                throw CancelledException()
            }
            main.post {
                val t = transformer ?: return@post
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress.coerceIn(0, 100))
            }
        }
        failure?.let { e ->
            val code = (e as? ExportException)?.errorCodeName
            throw FailedException(listOfNotNull(code, e.message).joinToString(": "), e)
        }
        if (!output.isFile || output.length() == 0L) throw FailedException("The copy came out empty")
    }
}
