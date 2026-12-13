package io.github.brandart1.grabbit

import java.io.IOException
import java.math.BigDecimal
import java.net.URI
import java.net.URLDecoder

/**
 * Pure parts of the own HLS section downloader ([HlsSection]): media playlists,
 * choosing the segments of a window, MPEG-TS (H.264) and packed ADTS audio, and the
 * time base of the result.
 *
 * What YouTube serves (checked on the homelab, 2026-12): HLS H.264 variants (itags
 * 269/229/230/231/232/270, 144p–1080p) are VOD media playlists without EXT-X-MAP or
 * keys; every segment is a self-contained MPEG-TS (PAT, PMT, one H.264 PES per frame)
 * cut from the DASH file of the same quality (the URL carries its byte ranges as
 * `slices=0-741,a-b`). Audio (itags 233/234) is packed ADTS AAC, each segment starting
 * with an ID3 tag whose PRIV `com.apple.streaming.transportStreamTimestamp` is the
 * 90 kHz time of its first frame. Video and audio playlists have the same segment
 * durations (3–7 s). The VP9 variants (602–628, up to 2160p; HDR 636–642) are
 * fragmented MP4: an EXT-X-MAP init segment (`ftyp`+`moov`, timescale 1000, no edit
 * list) and `moof`+`mdat` fragments whose `tfdt` is the playlist time, each starting
 * with a keyframe, cut from the WebM DASH file of the same quality. AV1 is DASH only.
 */
object Hls {
    class Unsupported(message: String) : IOException(message)

    data class Segment(val index: Int, val uri: String, val startUs: Long, val durationUs: Long) {
        val endUs get() = startUs + durationUs
    }

    /** [initUri]: the EXT-X-MAP init segment of a fragmented MP4 playlist, else null (MPEG-TS / packed audio). */
    data class Playlist(val segments: List<Segment>, val ended: Boolean, val initUri: String? = null) {
        val durationUs: Long get() = segments.lastOrNull()?.endUs ?: 0
    }

    /**
     * A VOD media playlist. Throws [Unsupported] for what [HlsSection] can't download:
     * master playlists, encryption, byte ranges, more than one EXT-X-MAP, live playlists.
     */
    fun parsePlaylist(text: String, baseUrl: String): Playlist {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() != "#EXTM3U") throw Unsupported("not a playlist")
        val segments = mutableListOf<Segment>()
        var duration: Long? = null
        var start = 0L
        var ended = false
        var init: String? = null
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-STREAM-INF") -> throw Unsupported("master playlist")
                line.startsWith("#EXT-X-KEY") && !line.contains("METHOD=NONE") -> throw Unsupported("encrypted")
                line.startsWith("#EXT-X-MAP:") -> {
                    if (init != null || segments.isNotEmpty()) throw Unsupported("init segment changes")
                    if (line.contains("BYTERANGE=")) throw Unsupported("byte ranges")
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                        ?: throw Unsupported("EXT-X-MAP without URI")
                    init = resolve(baseUrl, uri)
                }
                line.startsWith("#EXT-X-BYTERANGE") -> throw Unsupported("byte ranges")
                line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") ->
                    throw Unsupported("discontinuity")
                line == "#EXT-X-ENDLIST" -> ended = true
                line.startsWith("#EXTINF:") -> {
                    val value = line.removePrefix("#EXTINF:").substringBefore(',').trim()
                    duration = runCatching { BigDecimal(value).movePointRight(6).toLong() }.getOrNull()
                        ?: throw Unsupported("bad EXTINF")
                }
                line.startsWith("#") -> {}
                else -> {
                    val d = duration ?: throw Unsupported("segment without EXTINF")
                    segments += Segment(segments.size, resolve(baseUrl, line), start, d)
                    start += d
                    duration = null
                }
            }
        }
        if (!ended) throw Unsupported("live playlist")
        if (segments.isEmpty()) throw Unsupported("no segments")
        return Playlist(segments, ended, init)
    }

    private fun resolve(base: String, uri: String): String =
        if (uri.startsWith("http://") || uri.startsWith("https://")) uri
        else URI(base).resolve(uri).toString()

    /** The segments that overlap [startUs, endUs) (playlist times). */
    fun select(playlist: Playlist, startUs: Long, endUs: Long): List<Segment> =
        playlist.segments.filter { it.startUs < endUs && it.endUs > startUs }

    /**
     * YouTube's size hint: the byte ranges a segment is cut from (`slices=0-741,a-b`
     * in its URL, URL-encoded or not), summed. The segment itself is ~3 % bigger (TS
     * packet overhead). 0 when there is none.
     */
    fun sizeHint(uri: String): Long {
        val m = Regex("slices(?:%3D|=)([0-9,%C\\-]+)", RegexOption.IGNORE_CASE).find(uri) ?: return 0
        val ranges = runCatching { URLDecoder.decode(m.groupValues[1], "UTF-8") }.getOrNull() ?: return 0
        var sum = 0L
        for (r in ranges.split(',')) {
            val parts = r.split('-')
            if (parts.size != 2) return 0
            val a = parts[0].toLongOrNull() ?: return 0
            val b = parts[1].toLongOrNull() ?: return 0
            if (b < a) return 0
            sum += b - a + 1
        }
        return sum
    }

    // ---- 90 kHz clock -------------------------------------------------------------------------

    fun ticksToUs(ticks: Long): Long = Math.floorDiv(ticks * 100, 9)

    /** 33-bit timestamp from a PES header's 5 bytes at [o]. */
    fun pesTimestamp(b: ByteArray, o: Int): Long =
        ((b[o].toLong() shr 1) and 0x07 shl 30) or
            ((b[o + 1].toLong() and 0xFF) shl 22) or
            ((b[o + 2].toLong() and 0xFF shr 1) shl 15) or
            ((b[o + 3].toLong() and 0xFF) shl 7) or
            ((b[o + 4].toLong() and 0xFF) shr 1)
}

/**
 * Demultiplexes the H.264 stream of one MPEG-TS segment into access units: PAT →
 * PMT → the PID with stream type 0x1B; every PES is one access unit (as in YouTube's
 * and Apple's HLS) with its PTS and DTS in 90 kHz ticks. Anything else (other video
 * codecs, PSI split over packets, PES without PTS) throws [Hls.Unsupported].
 */
object TsDemuxer {
    const val PACKET = 188
    private const val STREAM_TYPE_H264 = 0x1B

    class AccessUnit(val data: ByteArray, val pts: Long, val dts: Long, val keyframe: Boolean)

    fun demux(ts: ByteArray, onUnit: (AccessUnit) -> Unit) {
        if (ts.size < PACKET || ts.size % PACKET != 0) throw Hls.Unsupported("not whole TS packets")
        var pmtPid = -1
        var videoPid = -1
        // One growing buffer for the PES being collected, reused for every frame: a
        // fresh 64 KB stream per frame plus its copies allocated ~12× the input
        // (measured: 380 MB for 31 MB of 1080p60 TS), mostly arrays big enough for
        // Android's large-object space, where every one is costly to allocate and free.
        var buf = ByteArray(256 * 1024)
        var len = 0
        var open = false
        fun flush() {
            if (!open) return
            open = false
            onUnit(parsePes(buf, len))
        }
        var o = 0
        while (o < ts.size) {
            if (ts[o] != 0x47.toByte()) throw Hls.Unsupported("lost TS sync")
            val pusi = ts[o + 1].toInt() and 0x40 != 0
            val pid = (ts[o + 1].toInt() and 0x1F shl 8) or (ts[o + 2].toInt() and 0xFF)
            val afc = ts[o + 3].toInt() shr 4 and 3
            var p = o + 4
            if (afc == 2 || afc == 3) p += 1 + (ts[p].toInt() and 0xFF)
            val end = o + PACKET
            if (afc == 1 || afc == 3) if (p < end) {
                when {
                    pid == 0 && pusi -> pmtPid = patPmtPid(ts, p, end)
                    pid == pmtPid && pusi && videoPid < 0 -> videoPid = pmtVideoPid(ts, p, end)
                    pid == videoPid && videoPid >= 0 -> {
                        if (pusi) {
                            flush()
                            open = true
                            len = 0
                        }
                        if (open) {
                            val n = end - p
                            if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
                            System.arraycopy(ts, p, buf, len, n)
                            len += n
                        }
                    }
                }
            }
            o = end
        }
        flush()
        if (videoPid < 0) throw Hls.Unsupported("no H.264 stream")
    }

    private fun section(ts: ByteArray, p: Int, end: Int): Pair<Int, Int> {
        val start = p + 1 + (ts[p].toInt() and 0xFF) // pointer field
        if (start + 3 > end) throw Hls.Unsupported("PSI out of packet")
        val length = (ts[start + 1].toInt() and 0x0F shl 8) or (ts[start + 2].toInt() and 0xFF)
        if (start + 3 + length > end) throw Hls.Unsupported("PSI over several packets")
        return start to start + 3 + length - 4 // without CRC
    }

    private fun patPmtPid(ts: ByteArray, p: Int, end: Int): Int {
        val (s, e) = section(ts, p, end)
        var i = s + 8
        while (i + 4 <= e) {
            val program = (ts[i].toInt() and 0xFF shl 8) or (ts[i + 1].toInt() and 0xFF)
            val pid = (ts[i + 2].toInt() and 0x1F shl 8) or (ts[i + 3].toInt() and 0xFF)
            if (program != 0) return pid
            i += 4
        }
        throw Hls.Unsupported("no program")
    }

    private fun pmtVideoPid(ts: ByteArray, p: Int, end: Int): Int {
        val (s, e) = section(ts, p, end)
        val infoLength = (ts[s + 10].toInt() and 0x0F shl 8) or (ts[s + 11].toInt() and 0xFF)
        var i = s + 12 + infoLength
        var other: Int? = null
        while (i + 5 <= e) {
            val type = ts[i].toInt() and 0xFF
            val pid = (ts[i + 1].toInt() and 0x1F shl 8) or (ts[i + 2].toInt() and 0xFF)
            val esLength = (ts[i + 3].toInt() and 0x0F shl 8) or (ts[i + 4].toInt() and 0xFF)
            if (type == STREAM_TYPE_H264) return pid
            other = type
            i += 5 + esLength
        }
        throw Hls.Unsupported("no H.264 stream" + (other?.let { " (stream type $it)" } ?: ""))
    }

    /** The PES packet in the first [size] bytes of [b]; the access unit gets its own copy. */
    private fun parsePes(b: ByteArray, size: Int): AccessUnit {
        if (size < 9 || b[0].toInt() != 0 || b[1].toInt() != 0 || b[2].toInt() != 1) throw Hls.Unsupported("bad PES")
        val flags = b[7].toInt() and 0xC0
        val headerLength = b[8].toInt() and 0xFF
        if (flags and 0x80 == 0) throw Hls.Unsupported("PES without PTS")
        val pts = Hls.pesTimestamp(b, 9)
        val dts = if (flags == 0xC0) Hls.pesTimestamp(b, 14) else pts
        if (9 + headerLength > size) throw Hls.Unsupported("bad PES")
        val data = b.copyOfRange(9 + headerLength, size)
        return AccessUnit(data, pts, dts, H264.hasIdr(data))
    }
}

/** H.264 Annex-B helpers. */
object H264 {
    /** Start offsets of the NAL units (after their start codes) in [b]. */
    fun nalStarts(b: ByteArray): List<Int> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 3 <= b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                starts += i + 3
                i += 3
            } else i++
        }
        return starts
    }

    fun types(b: ByteArray): List<Int> = nalStarts(b).filter { it < b.size }.map { b[it].toInt() and 0x1F }

    /**
     * Whether the access unit [b] is an IDR picture. Looks only at the NAL units up to
     * the first slice (AUD, SPS, PPS and SEI come first), not through the picture data.
     */
    fun hasIdr(b: ByteArray): Boolean {
        var i = 0
        while (i + 3 < b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                val type = b[i + 3].toInt() and 0x1F
                if (type == 5) return true
                if (type in 1..4) return false // the first slice of a non-IDR picture
                i += 3
            } else i++
        }
        return false
    }

    /**
     * The first NAL unit of [type] (7 = SPS, 8 = PPS) with a 4-byte start code, as
     * MediaCodec's csd-0/csd-1 and media3's muxer expect; null if there is none.
     */
    fun nal(b: ByteArray, type: Int): ByteArray? {
        val starts = nalStarts(b)
        for ((k, s) in starts.withIndex()) {
            if (s >= b.size || b[s].toInt() and 0x1F != type) continue
            var end = if (k + 1 < starts.size) starts[k + 1] - 3 else b.size
            while (end > s && b[end - 1].toInt() == 0) end-- // trailing zeros of a 4-byte start code
            return byteArrayOf(0, 0, 0, 1) + b.copyOfRange(s, end)
        }
        return null
    }
}

/** Packed audio (HLS): an ID3 tag with the segment's timestamp, then ADTS AAC frames. */
object Adts {
    private val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    private const val TIMESTAMP_OWNER = "com.apple.streaming.transportStreamTimestamp"

    /** One frame: the raw AAC payload is bytes [payload, end) of the segment. */
    data class Frame(val payload: Int, val end: Int)

    data class Config(val objectType: Int, val rateIndex: Int, val channels: Int) {
        val sampleRate get() = rates[rateIndex]

        /** AudioSpecificConfig (2 bytes) for the MP4 sample entry. */
        fun audioSpecificConfig(): ByteArray {
            val v = (objectType shl 11) or (rateIndex shl 7) or (channels shl 3)
            return byteArrayOf((v shr 8).toByte(), v.toByte())
        }
    }

    class Segment(val timestampTicks: Long?, val config: Config, val frames: List<Frame>)

    /** Parses one packed-audio segment. Throws [Hls.Unsupported] on anything unexpected. */
    fun parse(b: ByteArray): Segment {
        var o = 0
        var timestamp: Long? = null
        while (o + 10 <= b.size && b[o] == 'I'.code.toByte() && b[o + 1] == 'D'.code.toByte() && b[o + 2] == '3'.code.toByte()) {
            val size = syncsafe(b, o + 6)
            val footer = if (b[o + 5].toInt() and 0x10 != 0) 10 else 0
            val tagEnd = o + 10 + size + footer
            if (tagEnd > b.size) throw Hls.Unsupported("ID3 tag too long")
            timestamp = timestamp ?: id3Timestamp(b, o, tagEnd)
            o = tagEnd
        }
        var config: Config? = null
        val frames = mutableListOf<Frame>()
        while (o < b.size) {
            if (o + 7 > b.size) throw Hls.Unsupported("truncated ADTS header")
            if (b[o].toInt() and 0xFF != 0xFF || b[o + 1].toInt() and 0xF6 != 0xF0) throw Hls.Unsupported("lost ADTS sync")
            val protectionAbsent = b[o + 1].toInt() and 1 == 1
            val profile = b[o + 2].toInt() shr 6 and 3
            val rateIndex = b[o + 2].toInt() shr 2 and 0x0F
            val channels = (b[o + 2].toInt() and 1 shl 2) or (b[o + 3].toInt() shr 6 and 3)
            val length = (b[o + 3].toInt() and 3 shl 11) or (b[o + 4].toInt() and 0xFF shl 3) or (b[o + 5].toInt() and 0xFF shr 5)
            val blocks = b[o + 6].toInt() and 3
            val header = if (protectionAbsent) 7 else 9
            if (rateIndex >= rates.size || channels == 0) throw Hls.Unsupported("unsupported ADTS config")
            if (blocks != 0) throw Hls.Unsupported("several AAC blocks per ADTS frame")
            if (length <= header || o + length > b.size) throw Hls.Unsupported("bad ADTS length")
            val c = Config(profile + 1, rateIndex, channels)
            if (config == null) config = c else if (c != config) throw Hls.Unsupported("ADTS config changes")
            frames += Frame(o + header, o + length)
            o += length
        }
        return Segment(timestamp, config ?: throw Hls.Unsupported("no ADTS frames"), frames)
    }

    private fun syncsafe(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0x7F shl 21) or (b[o + 1].toInt() and 0x7F shl 14) or
            (b[o + 2].toInt() and 0x7F shl 7) or (b[o + 3].toInt() and 0x7F)

    /** The PRIV transportStreamTimestamp of the ID3 tag [start, end), or null. */
    private fun id3Timestamp(b: ByteArray, start: Int, end: Int): Long? {
        val version = b[start + 3].toInt()
        var o = start + 10
        while (o + 10 <= end) {
            val id = String(b, o, 4, Charsets.ISO_8859_1)
            if (id[0].code == 0) break
            val size = if (version >= 4) syncsafe(b, o + 4) else
                (b[o + 4].toInt() and 0xFF shl 24) or (b[o + 5].toInt() and 0xFF shl 16) or
                    (b[o + 6].toInt() and 0xFF shl 8) or (b[o + 7].toInt() and 0xFF)
            val data = o + 10
            if (size < 0 || data + size > end) return null
            if (id == "PRIV") {
                val owner = TIMESTAMP_OWNER.toByteArray(Charsets.ISO_8859_1)
                if (size == owner.size + 1 + 8 && b.copyOfRange(data, data + owner.size).contentEquals(owner)) {
                    var v = 0L
                    for (k in 0 until 8) v = v shl 8 or (b[data + owner.size + 1 + k].toLong() and 0xFF)
                    return v and 0x1FFFFFFFFL
                }
            }
            o = data + size
        }
        return null
    }
}

/**
 * The time base of YouTube's HLS segments ("video time"). Measured against YouTube's DASH
 * files (frame MD5s and audio samples, homelab 2026-12): a video frame's time in the
 * video is its TS PTS minus the first keyframe's PTS−DTS (the encoder's reorder delay,
 * which the DASH MP4 hides with an edit list; 0.04 s at 25 fps with one B-frame), and
 * the time of an audio frame is its ID3 timestamp (+ 1024 samples per frame) as is.
 *
 * [HlsAssembler] passes these video times to the [SectionWriter], which cuts the
 * section out of them.
 */
object HlsTiming {
    /** Video time (µs) of the first keyframe's DTS (90 kHz); TS frames count from there. */
    fun windowStartUs(firstKeyframeDts: Long): Long = Hls.ticksToUs(firstKeyframeDts)

    /** Time of a video frame after the first keyframe's DTS. */
    fun videoUs(pts: Long, firstKeyframePts: Long): Long = Hls.ticksToUs(pts - firstKeyframePts)

    /** Video time of frame [n] of an audio segment whose first frame is at [timestampTicks]. */
    fun audioVideoTimeUs(timestampTicks: Long, n: Int, sampleRate: Int, samplesPerFrame: Int = 1024): Long =
        Hls.ticksToUs(timestampTicks) + n.toLong() * samplesPerFrame * 1_000_000 / sampleRate
}
