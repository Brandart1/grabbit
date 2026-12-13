package io.github.brandart1.grabbit

import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/** A section of a video to keep, in milliseconds from the start (end exclusive). */
data class ClipRange(val startMs: Long, val endMs: Long) {
    val durationMs get() = endMs - startMs

    companion object {
        /** Shortest section; same as Dart's `minClipMs`. */
        const val MIN_MS = 1000L

        /**
         * Validates the `clipStartMs` / `clipEndMs` arguments of `startDownload`.
         * Both null → null (full video). Throws [IllegalArgumentException] when only
         * one is given, the start is negative or the section is shorter than [MIN_MS].
         */
        fun of(start: Number?, end: Number?): ClipRange? {
            if (start == null && end == null) return null
            require(start != null && end != null) { "clipStartMs and clipEndMs go together" }
            val s = start.toLong()
            val e = end.toLong()
            require(s >= 0) { "clipStartMs must not be negative" }
            require(e - s >= MIN_MS) { "the section must be at least $MIN_MS ms long" }
            return ClipRange(s, e)
        }
    }
}

/** File names and formats of cut sections. */
object Clips {
    /** 5000 → "0m05s", 42000 → "0m42s", 3723000 → "1h02m03s", 42500 → "0m42.5s" (ASCII, filename-safe). */
    fun stamp(ms: Long): String {
        val totalSeconds = ms / 1000
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        val tenths = (ms % 1000) / 100
        val sec = if (tenths > 0) "$s.$tenths" else "$s"
        val secPadded = sec.padStart(if (tenths > 0) 4 else 2, '0')
        return if (h > 0) String.format(Locale.US, "%dh%02dm%ss", h, m, secPadded)
        else "${m}m${secPadded}s"
    }

    /** "Title_id.webm" + 42 s..70 s + "mp4" → "Title_id_0m42s-1m10s.mp4". */
    fun fileName(inputName: String, range: ClipRange, extension: String): String {
        val base = inputName.substringBeforeLast('.', inputName).ifEmpty { "clip" }
        return "${base}_${stamp(range.startMs)}-${stamp(range.endMs)}.$extension"
    }

    /**
     * The container a section is written in. The Transformer can write MP4 only,
     * so WebM (and the mkv fallback of "max") sections become MP4; M4A stays M4A;
     * MP3 is cut frame by frame ([Mp3Cutter]) and stays MP3.
     */
    fun outputExtension(format: String): String = when (format) {
        "m4a" -> "m4a"
        "mp3" -> "mp3"
        else -> "mp4"
    }

    /** The format recorded in the history for a section of [format]. */
    fun outputFormat(format: String): String = if (format == "webm") "mp4" else format
}

/**
 * The `getInfo` answer (docs/channel-contract.md) from yt-dlp's `-J` JSON: title,
 * duration, thumbnail and a low-resolution stream that ExoPlayer can play for the
 * section preview.
 */
object InfoJson {
    private val liveStates = setOf("is_live", "is_upcoming", "post_live")

    fun parse(json: String): Map<String, Any?> {
        var o = JSONObject(json)
        var multi = false
        if (o.optString("_type") == "playlist") {
            val entries = o.optJSONArray("entries")
            val first = entries?.optJSONObject(0)
                ?: throw IllegalArgumentException("There is no video in this link")
            multi = entries.length() > 1
            o = first
        }
        val live = o.optBoolean("is_live", false) || o.optString("live_status") in liveStates
        val seconds = o.optDouble("duration", Double.NaN)
        // A post with several videos has no single length to cut.
        val durationMs =
            if (live || multi || seconds.isNaN() || seconds <= 0) null
            else Math.round(seconds * 1000)
        val preview = previewFormat(o)
        val headers = preview?.optJSONObject("http_headers") ?: o.optJSONObject("http_headers")
        return mapOf(
            "title" to o.optString("title").ifEmpty { null },
            "durationMs" to durationMs,
            "thumbnailUrl" to thumbnail(o),
            "previewUrl" to preview?.optString("url")?.ifEmpty { null },
            "previewHeaders" to headers?.let { h ->
                h.keys().asSequence().associateWith { h.optString(it) }
            },
            "previewIsHls" to (preview?.optString("protocol")?.startsWith("m3u8") == true),
            "isLive" to live,
            "sizes" to if (live) emptyMap() else SizeEstimates.of(o),
        )
    }

    private fun thumbnail(o: JSONObject): String? {
        o.optString("thumbnail").ifEmpty { null }?.let { return it }
        val list = o.optJSONArray("thumbnails") ?: return null
        // yt-dlp sorts thumbnails worst to best.
        for (i in list.length() - 1 downTo 0) {
            list.optJSONObject(i)?.optString("url")?.ifEmpty { null }?.let { return it }
        }
        return null
    }

    private fun protocolRank(p: String): Int? = when (p) {
        "https", "http", "" -> 0
        "m3u8", "m3u8_native" -> 1
        else -> null // DASH segments, RTMP, etc. cannot be played from one URL
    }

    private fun codecRank(vcodec: String): Int = when {
        vcodec.startsWith("avc") || vcodec.startsWith("h264") -> 0 // decodes everywhere
        vcodec.isEmpty() -> 1
        vcodec.startsWith("vp9") || vcodec.startsWith("vp09") || vcodec.startsWith("hev") ||
            vcodec.startsWith("hvc") || vcodec.startsWith("h265") -> 2
        else -> 3 // AV1 and others: not every phone decodes them
    }

    /** 240p–480p is enough for a preview frame and quick to load. */
    private fun sizeRank(height: Int): Int = when {
        height in 240..480 -> 0
        height in 1..239 -> 1
        height > 480 -> 2
        else -> 3
    }

    /** The format the preview player should open, or null when none is playable. */
    fun previewFormat(o: JSONObject): JSONObject? {
        val formats = o.optJSONArray("formats")
        val candidates = mutableListOf<JSONObject>()
        if (formats != null) {
            for (i in 0 until formats.length()) formats.optJSONObject(i)?.let(candidates::add)
        }
        if (candidates.isEmpty()) candidates.add(o) // single-format extractors
        return candidates
            .filter { f ->
                f.optString("url").startsWith("http") &&
                    f.optString("vcodec") != "none" &&
                    f.optString("ext") != "mhtml" &&
                    protocolRank(f.optString("protocol")) != null
            }
            .minWithOrNull(
                compareBy<JSONObject> { protocolRank(it.optString("protocol")) }
                    .thenBy { sizeRank(it.optInt("height", 0)) }
                    .thenBy { codecRank(it.optString("vcodec").lowercase()) }
                    .thenBy { Math.abs(it.optInt("height", 0) - 360) }
            )
    }
}

/**
 * Cuts an MP3 at frame boundaries, without decoding (there is no MP3 encoder on
 * Android, so the Transformer cannot write MP3). Every MPEG audio frame can be
 * copied on its own; a frame is ~26 ms, and frames are picked by their nearest
 * boundary, so the cut is within half a frame of the asked time.
 *
 * ID3v2 / ID3v1 tags are kept. The Xing/Info/VBRI frame is dropped: its frame
 * count would be wrong. Sections are downloaded as constant-bitrate MP3, for which
 * players compute the length from the file size.
 */
object Mp3Cutter {
    class Result(val framesWritten: Int, val firstFrameMs: Double, val endMs: Double)

    private val bitratesV1L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val bitratesV2L3 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
    private val sampleRatesV1 = intArrayOf(44100, 48000, 32000, 0)

    /** Header fields of one MPEG audio Layer III frame. */
    class Frame(val length: Int, val samples: Int, val sampleRate: Int, val sideInfo: Int)

    /** Parses a 4-byte frame header; null if it is not a valid Layer III header. */
    fun parseHeader(b0: Int, b1: Int, b2: Int, b3: Int): Frame? {
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val version = (b1 shr 3) and 3 // 0 = 2.5, 2 = 2, 3 = 1
        val layer = (b1 shr 1) and 3 // 1 = Layer III
        if (version == 1 || layer != 1) return null
        val bitrateIndex = (b2 shr 4) and 0xF
        val rateIndex = (b2 shr 2) and 3
        if (bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3) return null
        val padding = (b2 shr 1) and 1
        val mono = ((b3 shr 6) and 3) == 3
        val v1 = version == 3
        val bitrate = (if (v1) bitratesV1L3 else bitratesV2L3)[bitrateIndex] * 1000
        val sampleRate = sampleRatesV1[rateIndex] / when (version) {
            3 -> 1
            2 -> 2
            else -> 4
        }
        val samples = if (v1) 1152 else 576
        val length = (if (v1) 144 else 72) * bitrate / sampleRate + padding
        val sideInfo = if (v1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
        return Frame(length, samples, sampleRate, sideInfo)
    }

    private fun isInfoFrame(frame: ByteArray, f: Frame): Boolean {
        fun tagAt(offset: Int): String? =
            if (offset + 4 <= frame.size) String(frame, offset, 4, Charsets.ISO_8859_1) else null
        val tag = tagAt(4 + f.sideInfo)
        return tag == "Xing" || tag == "Info" || tagAt(4 + 32) == "VBRI"
    }

    /**
     * Copies the frames of [range] from [input] to [output]. Throws
     * [IllegalArgumentException] when no frame falls into the range or the input is
     * not an MP3.
     */
    fun cut(input: InputStream, output: OutputStream, range: ClipRange): Result {
        val src = input.buffered(1 shl 16)
        val out = output.buffered(1 shl 16)
        var timeMs = 0.0
        var written = 0
        var firstMs = -1.0
        var lastEndMs = 0.0
        var first = true
        var frames = 0

        val head = ByteArray(10)
        src.mark(10)
        if (readFully(src, head) == 10 && head[0] == 'I'.code.toByte() &&
            head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()
        ) {
            // ID3v2: syncsafe size, plus a 10-byte footer if flagged. Keep it (title, artist).
            val size = ((head[6].toInt() and 0x7F) shl 21) or ((head[7].toInt() and 0x7F) shl 14) or
                ((head[8].toInt() and 0x7F) shl 7) or (head[9].toInt() and 0x7F)
            val footer = if ((head[5].toInt() and 0x10) != 0) 10 else 0
            out.write(head)
            copy(src, out, size + footer)
        } else {
            src.reset()
        }

        val header = IntArray(4)
        while (true) {
            src.mark(4)
            val b0 = src.read()
            if (b0 < 0) break
            if (b0 != 0xFF) {
                // A trailing ID3v1 tag ("TAG", 128 bytes) is kept; other junk is skipped.
                if (b0 == 'T'.code) {
                    src.reset()
                    src.mark(128)
                    val tag = ByteArray(128)
                    if (readFully(src, tag) == 128 && tag[1] == 'A'.code.toByte() &&
                        tag[2] == 'G'.code.toByte() && src.read() < 0
                    ) {
                        out.write(tag)
                        break
                    }
                    src.reset()
                    src.read()
                }
                continue
            }
            header[0] = b0
            for (i in 1..3) header[i] = src.read()
            if (header[3] < 0) break
            val f = parseHeader(header[0], header[1], header[2], header[3])
            if (f == null || f.length < 4) {
                // Not a frame start: resync one byte further on.
                src.reset()
                src.read()
                continue
            }
            val frame = ByteArray(f.length)
            for (i in 0..3) frame[i] = header[i].toByte()
            if (readFully(src, frame, 4) < f.length) break
            frames++
            if (first) {
                first = false
                if (isInfoFrame(frame, f)) continue // metadata only, no audio
            }
            val durMs = f.samples * 1000.0 / f.sampleRate
            // Nearest frame boundary to the asked start and end.
            val keep = timeMs + durMs / 2 > range.startMs && timeMs + durMs / 2 <= range.endMs
            if (keep) {
                if (firstMs < 0) firstMs = timeMs
                out.write(frame)
                written++
                lastEndMs = timeMs + durMs
            }
            timeMs += durMs
        }
        out.flush()
        if (frames == 0) throw IllegalArgumentException("Not an MP3 file")
        if (written == 0) throw IllegalArgumentException("The section is outside the audio")
        return Result(written, firstMs, lastEndMs)
    }

    private fun readFully(src: InputStream, buf: ByteArray, offset: Int = 0): Int {
        var n = offset
        while (n < buf.size) {
            val r = src.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    private fun copy(src: InputStream, out: OutputStream, count: Int) {
        val buf = ByteArray(8192)
        var left = count
        while (left > 0) {
            val r = src.read(buf, 0, minOf(buf.size, left))
            if (r < 0) throw EOFException("truncated ID3 tag")
            out.write(buf, 0, r)
            left -= r
        }
    }
}

/**
 * Rough size of the whole video per quality ("max", "best", "1080", "720",
 * "smallest"; MP4 video, picture + sound) from yt-dlp's `-J` JSON, for the Grab page's
 * "this will be big" hint. It mimics [Formats.args] loosely: Max = highest resolution,
 * then frame rate, H.264 before VP9 before the rest (yt-dlp's order differs in detail,
 * so 4K can be off by ~20 %); the others = H.264 first, up to their height. Sizes are
 * filesize / filesize_approx, else bitrate × duration. HLS variants only count when
 * there is nothing else: their bitrate is a peak, ~3× YouTube's real size. Qualities
 * without a known size are left out.
 */
object SizeEstimates {
    private class F(val height: Int, val fps: Double, val codec: Int, val sdr: Boolean, val bytes: Long, val withSound: Boolean)

    private fun codecRank(vcodec: String): Int = when {
        vcodec.startsWith("avc") || vcodec.startsWith("h264") -> 0
        vcodec.startsWith("vp09") || vcodec.startsWith("vp9") -> 1
        else -> 2
    }

    private fun bytes(f: JSONObject, seconds: Double): Long {
        fun num(k: String) = if (f.isNull(k)) Double.NaN else f.optDouble(k)
        val size = num("filesize").takeIf { it > 0 } ?: num("filesize_approx").takeIf { it > 0 }
        if (size != null) return size.toLong()
        val tbr = num("tbr")
        return if (tbr > 0 && seconds > 0) (tbr * 125 * seconds).toLong() else 0L
    }

    fun of(o: JSONObject): Map<String, Long> {
        val seconds = o.optDouble("duration", 0.0).takeIf { !it.isNaN() } ?: 0.0
        val list = o.optJSONArray("formats") ?: return emptyMap()
        val all = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
            .filter { it.optString("ext") != "mhtml" }
        fun has(f: JSONObject, k: String) = f.optString(k, "none").let { it != "none" && it.isNotEmpty() && it != "null" }
        val hls = { f: JSONObject -> f.optString("protocol").startsWith("m3u8") }
        // Real sizes (DASH/progressive) when there are any; HLS bitrates only otherwise.
        val sized = all.filter { !hls(it) && bytes(it, seconds) > 0 }
        val pool = if (sized.any { has(it, "vcodec") }) sized else all.filter { bytes(it, seconds) > 0 }
        val videos = pool.filter { has(it, "vcodec") && it.optInt("height", 0) > 0 }.map {
            F(
                it.optInt("height"), it.optDouble("fps", 0.0).takeIf { f -> !f.isNaN() } ?: 0.0,
                codecRank(it.optString("vcodec").lowercase()),
                it.optString("dynamic_range", "SDR").let { d -> d == "SDR" || d.isEmpty() || d == "null" },
                bytes(it, seconds), has(it, "acodec"),
            )
        }
        if (videos.isEmpty()) return emptyMap()
        val audios = pool.filter { !has(it, "vcodec") && has(it, "acodec") }
        val aac = audios.filter { it.optString("acodec").startsWith("mp4a") }.ifEmpty { audios }
        val bestAudio = aac.maxOfOrNull { bytes(it, seconds) } ?: 0L
        val smallAudio = aac.minOfOrNull { bytes(it, seconds) } ?: 0L
        fun total(f: F?, audio: Long) = f?.let { it.bytes + if (it.withSound) 0 else audio }

        val sdr = videos.filter { it.sdr }.ifEmpty { videos }
        val max = sdr.sortedWith(
            compareByDescending<F> { it.height }.thenByDescending { it.fps }.thenBy { it.codec }.thenBy { it.bytes }
        ).firstOrNull()
        fun best(cap: Int?): F? {
            val capped = sdr.filter { cap == null || it.height <= cap }.ifEmpty { listOf(sdr.minBy { it.height }) }
            return capped.sortedWith(
                compareBy<F> { it.codec != 0 }.thenByDescending { it.height }.thenByDescending { it.fps }.thenBy { it.bytes }
            ).firstOrNull()
        }
        val smallest = sdr.sortedWith(compareBy<F> { it.height }.thenBy { it.codec }.thenBy { it.bytes }).firstOrNull()
        return buildMap {
            total(max, bestAudio)?.let { put("max", it) }
            total(best(null), bestAudio)?.let { put("best", it) }
            total(best(1080), bestAudio)?.let { put("1080", it) }
            total(best(720), bestAudio)?.let { put("720", it) }
            total(smallest, smallAudio)?.let { put("smallest", it) }
        }
    }
}
