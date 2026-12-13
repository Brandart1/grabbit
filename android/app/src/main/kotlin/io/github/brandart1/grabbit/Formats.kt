package io.github.brandart1.grabbit

import java.io.File

/** yt-dlp arguments for the format/quality pairs of docs/channel-contract.md. */
object Formats {
    fun isAudio(format: String) = format == "m4a" || format == "mp3"

    private fun height(quality: String): Int? = when (quality) {
        "1080" -> 1080
        "720" -> 720
        else -> null
    }

    /** "max" on MP4 merges whatever has the most pixels, which ffmpeg may refuse to put in MP4. */
    fun canFallBackToMkv(format: String, quality: String) = format == "mp4" && quality == "max"

    /**
     * Returns yt-dlp command line arguments (option, value, option, ...).
     * [mkvFallback]: second attempt for mp4/max after ffmpeg could not write an MP4.
     * [forSection]: a section will be cut from the file afterwards; MP3 is then made
     * with a constant bitrate, so [Mp3Cutter]'s cut has a correct length in players.
     */
    fun args(
        format: String, quality: String, mkvFallback: Boolean = false, forSection: Boolean = false,
    ): List<String> {
        val smallest = quality == "smallest"
        val cap = height(quality)?.let { "[height<=$it]" } ?: ""
        return when (format) {
            "m4a" -> listOf(
                "-f", "ba[ext=m4a]/ba/b",
                "-x", "--audio-format", "m4a",
            ) + if (smallest) listOf("-S", "+size,+br") else emptyList()

            "mp3" -> listOf(
                "-f", "ba/b",
                "-x", "--audio-format", "mp3",
                "--audio-quality",
                if (forSection) (if (smallest) "96K" else "192K") else if (smallest) "7" else "2",
            ) + if (smallest) listOf("-S", "+size,+br") else emptyList()

            "webm" -> listOf(
                // Real webm (VP9/Opus) where the site has it. Sites without webm
                // (TikTok, Instagram) fall back to their native container instead of
                // a slow on-device re-encode; the reported mimeType follows the file.
                // yt-dlp's default order already puts resolution first, so "max"
                // (the best resolution webm) is the same as "best" here.
                "-f",
                if (cap.isEmpty()) "bv*[ext=webm]+ba[ext=webm]/b[ext=webm]/bv*+ba/b"
                else "bv*[ext=webm]$cap+ba[ext=webm]/b[ext=webm]$cap/bv*$cap+ba/b$cap/bv*+ba/b",
                "--merge-output-format", "webm/mp4/mkv",
            ) + if (smallest) listOf("-S", "+res,+size,+br") else emptyList()

            else -> if (quality == "max") {
                // Resolution first (4K on YouTube is VP9/AV1 only); H.264 and AAC only
                // break ties. AAC audio also keeps the merged file a valid MP4.
                listOf("-f", "bv*+ba/b", "-S", "res,vcodec:h264,acodec:aac") +
                    if (mkvFallback) listOf("--merge-output-format", "mkv")
                    // A single "mp4" forces MP4 for any codec; "mp4/mkv" would make
                    // yt-dlp pick mkv for every VP9/AV1 video.
                    else listOf("--merge-output-format", "mp4", "--remux-video", "mp4")
            } else listOf(
                // mp4: prefer H.264 + AAC (plays everywhere), fall back to anything, end up in MP4.
                // "smallest" sorts by +res, which puts formats without a height first:
                // YouTube's IAMF audio-only format 773 would then win and the "video"
                // would be audio. [height>0] keeps only formats that have a picture (a bare
                // "[height]" is no valid yt-dlp filter: it stopped every "smallest" MP4
                // download with "Invalid filter specification"; checked on 2026.12.12).
                "-f",
                when {
                    cap.isNotEmpty() -> "bv*$cap+ba/b$cap/bv*+ba/b"
                    smallest -> "bv*[height>0]+ba/b[height>0]/bv*+ba/b"
                    else -> "bv*+ba/b"
                },
                "-S",
                if (smallest) "+res,vcodec:h264,acodec:aac,+size" else "vcodec:h264,res,acodec:aac",
                "--merge-output-format", "mp4",
                "--remux-video", "mp4",
            )
        }
    }

    /**
     * yt-dlp arguments to download only [window] of the video (see [Sections]), for a
     * section that is cut exactly afterwards. Falls back to [args] with forSection when
     * this fails.
     *
     * Video (mp4 and webm, whose sections are MP4 anyway): H.264 first up to the chosen
     * quality (YouTube has it up to 1080p; plays everywhere); "max" keeps resolution
     * first, which on YouTube means the VP9 HLS variants (fMP4, up to 2160p) that
     * [HlsSection] downloads in parallel too. Sections are copied, never re-encoded
     * ([SectionWriter]), so the codec stays. HLS (m3u8) video is preferred: ffmpeg fetches it segment by segment, while YouTube throttles
     * its single open-ended request for a DASH file to about 1.8× playback speed
     * (measured: a 60 s 720p section took 15 s over HLS and 40 s over DASH). Formats
     * whose codec yt-dlp doesn't know (YouTube's IAMF and HLS audio) are avoided first.
     * The result must be MP4 ([Sections.isExact]), so there is no --remux-video: a WebM
     * remuxed afterwards would look like MP4 but start early.
     */
    fun sectionArgs(format: String, quality: String, window: ClipRange): List<String> {
        val cap = height(quality)?.let { "[height<=$it]" } ?: ""
        // HLS first for video AND audio: ffmpeg reads a DASH (https) stream with one
        // open-ended request, which YouTube throttles to about playback speed. Measured
        // for a 4 min section of a 1 h video: DASH audio alone took 129 s, HLS audio
        // 18 s; the whole section 134 s before, 26 s with HLS video + HLS audio.
        val select = when (format) {
            "m4a", "mp3" -> args(format, quality, forSection = true).let { a ->
                val i = a.indexOf("-f")
                a.toMutableList().apply { this[i + 1] = "ba[protocol^=m3u8]/" + a[i + 1] }
            }
            else -> listOf(
                "-f",
                "bv*[protocol^=m3u8][vcodec!=none]$cap+ba[protocol^=m3u8]/" +
                "bv*[vcodec!=none]$cap+ba[acodec!=none]/b[vcodec!=none]$cap/" +
                    (if (cap.isEmpty()) "bv*+ba/b" else "bv*$cap+ba/b$cap/bv*+ba/b"),
                "-S",
                when (quality) {
                    "max" -> "res,vcodec:h264,fps,proto:m3u8,acodec:aac"
                    "smallest" -> "+res,vcodec:h264,proto:m3u8,acodec:aac,+size"
                    else -> "vcodec:h264,res,fps,proto:m3u8,acodec:aac"
                },
                "--merge-output-format", "mp4",
            )
        }
        return select + listOf("--download-sections", Sections.spec(window))
    }

    /**
     * Only the format choice (`-f`, `-S`) of [sectionArgs]: what [HlsSection] asks
     * yt-dlp to pick from the cached info (`--load-info-json … --simulate --print`), so
     * its formats follow exactly the rules of the yt-dlp section download.
     */
    fun sectionSelection(format: String, quality: String, window: ClipRange): List<String> {
        val all = sectionArgs(format, quality, window)
        return all.indices.filter { all[it] == "-f" || all[it] == "-S" }
            .flatMap { listOf(all[it], all[it + 1]) }
    }

    fun mimeFor(file: File): String = when (file.extension.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "opus", "ogg" -> "audio/ogg"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    /**
     * One MIME type for several files (ACTION_SEND_MULTIPLE, history): the type itself
     * when all are equal, "image/" or "video/" plus a wildcard when they share the top
     * level, else the wildcard type (written out in docs/channel-contract.md).
     */
    fun commonMime(mimes: List<String>): String {
        val distinct = mimes.distinct()
        if (distinct.size == 1) return distinct[0]
        val tops = distinct.map { it.substringBefore('/') }.distinct()
        return if (tops.size == 1 && distinct.isNotEmpty()) "${tops[0]}/*" else "*/*"
    }
}

/** Maps yt-dlp's stderr to the contract's errorCode. */
object Errors {
    private val storage = listOf(
        "no space left on device", "enospc", "errno 28", "not enough space", "disk full",
    )
    private val private_ = listOf(
        "private video", "video is private", "this video is private", "is private",
        "private account", "this account is private", "only available to followers",
        "members-only", "join this channel",
    )
    private val login = listOf(
        "login required", "log in", "logged in", "sign in", "--cookies", "cookies",
        "confirm your age", "age-restricted", "age restricted", "requested content is not available",
        "authentication", "rate-limit reached",
    )
    private val unavailable = listOf(
        "video unavailable", "video is unavailable", "has been removed", "has been deleted",
        "was deleted", "been terminated", "does not exist", "doesn't exist",
        "no longer available", "is not available", "isn't available", "page not found",
        "http error 404", "http error 410",
    )
    // "is not available" that does not mean the video is gone.
    private val notGone = listOf(
        "requested format", "your country", "your location", "geo-restrict", "geo restrict",
    )
    private val unsupported = listOf(
        "unsupported url", "is not a valid url", "no video formats found",
        "there is no video in this post", "no media found", "no video could be found",
    )
    private val network = listOf(
        "urlopen error", "timed out", "name or service not known", "name resolution",
        "no address associated", "network is unreachable", "connection reset",
        "connection refused", "connection aborted", "transporterror", "getaddrinfo",
        "unable to connect", "ssl:", "failed to resolve", "incompleteread",
    )
    private val postprocessing = listOf("postprocessing", "conversion failed", "ffmpeg")

    /**
     * Order matters: a full disk is unambiguous; "Video unavailable. This video is
     * private" is private; "content is not available ... or login required" is login;
     * anything else that is gone is unavailable; unsupported comes last.
     */
    fun code(message: String): String {
        val m = message.lowercase()
        return when {
            storage.any(m::contains) -> "storage"
            private_.any(m::contains) -> "private"
            network.any(m::contains) -> "network"
            login.any(m::contains) -> "login_required"
            unsupported.any(m::contains) -> "unsupported"
            unavailable.any(m::contains) && notGone.none(m::contains) -> "unavailable"
            else -> "unknown"
        }
    }

    /** True when yt-dlp downloaded the streams but ffmpeg failed to merge/convert them. */
    fun isPostprocessing(message: String): Boolean {
        val m = details(message).lowercase()
        return postprocessing.any(m::contains) && code(message) != "storage"
    }

    /** The ERROR line(s) of yt-dlp's output, or its tail when there is none. */
    fun details(message: String): String {
        val lines = message.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val errors = lines.filter { it.startsWith("ERROR") }
        val picked = if (errors.isNotEmpty()) errors.takeLast(3) else lines.takeLast(3)
        return picked.joinToString("\n").take(1500)
    }
}
