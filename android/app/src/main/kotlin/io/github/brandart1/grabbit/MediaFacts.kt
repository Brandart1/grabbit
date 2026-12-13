package io.github.brandart1.grabbit

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/**
 * What a finished file really holds, for the History entry ("MP4 · 2160p VP9 · Max"):
 * the picture size and video codec, or the sound's bitrate. Read from the file itself
 * (MediaExtractor), so it is right whichever path (yt-dlp, Worker, HLS, a cut) made it.
 */
data class MediaFacts(
    val width: Int = 0,
    val height: Int = 0,
    /** Short codec name ([codecName]), null when there is no video track. */
    val videoCodec: String? = null,
    /** Kilobits per second of the sound (audio files only), 0 = unknown. */
    val audioKbps: Int = 0,
) {
    companion object {
        /** A friendly codec name for a MediaFormat MIME type; null for unknown ones. */
        fun codecName(mime: String?): String? = when (mime?.lowercase()) {
            null -> null
            "video/avc" -> "H.264"
            "video/hevc" -> "H.265"
            "video/x-vnd.on2.vp9" -> "VP9"
            "video/x-vnd.on2.vp8" -> "VP8"
            "video/av01" -> "AV1"
            "video/mp4v-es" -> "MPEG-4"
            "video/3gpp" -> "H.263"
            "video/dolby-vision" -> "Dolby Vision"
            else -> mime.substringAfter('/').substringAfterLast('-').uppercase().takeIf { it.isNotEmpty() }
        }

        /** Rounds a bitrate to whole kbit/s, to the usual 8 kbit/s steps when close (127.6 → 128). */
        fun kbps(bitsPerSecond: Long): Int {
            if (bitsPerSecond <= 0) return 0
            val k = (bitsPerSecond + 500) / 1000
            val step = ((k + 4) / 8) * 8
            return (if (kotlin.math.abs(step - k) <= 2) step else k).toInt()
        }

        /**
         * The facts of [file] (blocking, a few ms). Null when it can't be read. Audio
         * bitrate: the track's own value, else the file's average (size × 8 / length).
         */
        fun probe(file: File): MediaFacts? {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(file.absolutePath)
                var facts = MediaFacts()
                var hasVideo = false
                var audioBps = 0L
                var durationUs = 0L
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (f.containsKey(MediaFormat.KEY_DURATION)) durationUs = maxOf(durationUs, f.getLong(MediaFormat.KEY_DURATION))
                    if (mime.startsWith("video/") && !hasVideo) {
                        hasVideo = true
                        facts = facts.copy(
                            width = f.getInteger(MediaFormat.KEY_WIDTH),
                            height = f.getInteger(MediaFormat.KEY_HEIGHT),
                            videoCodec = codecName(mime),
                        )
                    } else if (mime.startsWith("audio/") && audioBps == 0L && f.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        audioBps = f.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                    }
                }
                if (!hasVideo) {
                    if (audioBps <= 0 && durationUs > 0) audioBps = file.length() * 8 * 1_000_000 / durationUs
                    facts = facts.copy(audioKbps = kbps(audioBps))
                }
                facts
            } catch (e: Exception) {
                null
            } finally {
                extractor.release()
            }
        }
    }
}
