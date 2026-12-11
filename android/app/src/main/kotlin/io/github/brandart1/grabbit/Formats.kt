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

    /** Returns yt-dlp command line arguments (option, value, option, ...). */
    fun args(format: String, quality: String): List<String> {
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
                "--audio-quality", if (smallest) "7" else "2",
            ) + if (smallest) listOf("-S", "+size,+br") else emptyList()

            "webm" -> listOf(
                // Real webm (VP9/Opus) where the site has it. Sites without webm
                // (TikTok, Instagram) fall back to their native container instead of
                // a slow on-device re-encode; the reported mimeType follows the file.
                "-f",
                if (cap.isEmpty()) "bv*[ext=webm]+ba[ext=webm]/b[ext=webm]/bv*+ba/b"
                else "bv*[ext=webm]$cap+ba[ext=webm]/b[ext=webm]$cap/bv*$cap+ba/b$cap/bv*+ba/b",
                "--merge-output-format", "webm/mp4/mkv",
            ) + if (smallest) listOf("-S", "+res,+size,+br") else emptyList()

            else -> listOf(
                // mp4: prefer H.264 + AAC (plays everywhere), fall back to anything, end up in MP4.
                "-f",
                if (cap.isEmpty()) "bv*+ba/b" else "bv*$cap+ba/b$cap/bv*+ba/b",
                "-S",
                if (smallest) "+res,vcodec:h264,acodec:aac,+size" else "vcodec:h264,res,acodec:aac",
                "--merge-output-format", "mp4",
                "--remux-video", "mp4",
            )
        }
    }

    fun mimeFor(file: File): String = when (file.extension.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "opus", "ogg" -> "audio/ogg"
        else -> "application/octet-stream"
    }
}

/** Maps yt-dlp's stderr to the contract's errorCode. */
object Errors {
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
    private val unsupported = listOf(
        "unsupported url", "is not a valid url", "no video formats found",
        "there is no video in this post", "no media found", "no video could be found",
        "does not exist", "video unavailable", "has been removed", "http error 404",
    )
    private val network = listOf(
        "urlopen error", "timed out", "name or service not known", "name resolution",
        "no address associated", "network is unreachable", "connection reset",
        "connection refused", "connection aborted", "transporterror", "getaddrinfo",
        "unable to connect", "ssl:", "failed to resolve", "incompleteread",
    )

    fun code(message: String): String {
        val m = message.lowercase()
        return when {
            private_.any(m::contains) -> "private"
            network.any(m::contains) -> "network"
            login.any(m::contains) -> "login_required"
            unsupported.any(m::contains) -> "unsupported"
            else -> "unknown"
        }
    }

    /** The ERROR line(s) of yt-dlp's output, or its tail when there is none. */
    fun details(message: String): String {
        val lines = message.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val errors = lines.filter { it.startsWith("ERROR") }
        val picked = if (errors.isNotEmpty()) errors.takeLast(3) else lines.takeLast(3)
        return picked.joinToString("\n").take(1500)
    }
}
