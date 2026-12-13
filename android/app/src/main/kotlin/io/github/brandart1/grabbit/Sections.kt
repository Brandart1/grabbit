package io.github.brandart1.grabbit

import java.util.Locale

/**
 * Downloading only a section with yt-dlp's `--download-sections "*a-b"` (ffmpeg reads
 * just the needed byte ranges and copies the streams, no re-encode).
 *
 * Measured on ffmpeg 7.1 (the version youtubedl-android 0.18.1 bundles) with YouTube:
 * ffmpeg starts the copy at the keyframe before `a` and, in an **MP4**, hides that
 * pre-roll with an edit list, so time 0 of the file is exactly `a` (frames and audio
 * verified against the full download). media3's Mp4Extractor applies the edit list the
 * same way, so the section's own range in the file is simply [range] − `a`.
 * WebM/Matroska has no edit lists: there the pre-roll is shifted in and the start is
 * early by up to a GOP, so only MP4 results are trusted ([isExact]).
 */
object Sections {
    /** Extra time downloaded before and after the section; the exact cut happens later. */
    const val MARGIN_BEFORE_MS = 3000L
    const val MARGIN_AFTER_MS = 3000L

    /**
     * The part of the video to download for [range]: the margins added, the start
     * clamped to 0. An end past the video's end is fine (ffmpeg stops at the end), so
     * the duration is not needed.
     */
    fun window(range: ClipRange): ClipRange =
        ClipRange(maxOf(0L, range.startMs - MARGIN_BEFORE_MS), range.endMs + MARGIN_AFTER_MS)

    /** yt-dlp's `--download-sections` value for [window], e.g. "*297.000-323.000". */
    fun spec(window: ClipRange): String =
        "*${seconds(window.startMs)}-${seconds(window.endMs)}"

    /** [range] relative to the start of the downloaded [window]. */
    fun shift(range: ClipRange, window: ClipRange): ClipRange {
        require(window.startMs <= range.startMs) { "the window starts after the section" }
        return ClipRange(range.startMs - window.startMs, range.endMs - window.startMs)
    }

    /**
     * Whether a section downloaded as [extension] starts exactly at its window's start.
     * Video only in MP4-family containers (edit list, see above). Audio has no keyframe
     * pre-roll worth mentioning (every AAC/Opus packet is a sync sample), so any audio
     * container is fine.
     */
    fun isExact(extension: String, audioOnly: Boolean): Boolean =
        audioOnly || extension.lowercase() in setOf("mp4", "m4v", "mov")

    private fun seconds(ms: Long) = String.format(Locale.US, "%d.%03d", ms / 1000, ms % 1000)
}

/**
 * When media3 Transformer's trim optimization can work: it re-encodes only from the
 * cut to the next keyframe and copies the rest. Transformer 1.9.2 abandons it whenever
 * the video would be transcoded anyway, which includes any HDR mode other than
 * KEEP_HDR and a video MIME type that differs from the input's. So it is only tried for
 * SDR H.264/H.265 in MP4, with the output kept in the input's codec; everything else
 * gets the full re-encode to H.264 (HDR tone-mapped to SDR).
 */
object TrimPlan {
    const val MIME_H264 = "video/avc"
    const val MIME_H265 = "video/hevc"

    /** MediaFormat.COLOR_TRANSFER_ST2084 (PQ) and COLOR_TRANSFER_HLG. */
    private val hdrTransfers = setOf(6, 7)

    /**
     * [videoMime] / [colorTransfer]: the input's video track (MediaFormat values; null
     * when unknown or absent).
     */
    fun canOptimize(extension: String, videoMime: String?, colorTransfer: Int?): Boolean =
        extension.lowercase() in setOf("mp4", "m4v", "mov") &&
            (videoMime == MIME_H264 || videoMime == MIME_H265) &&
            colorTransfer !in hdrTransfers
}
