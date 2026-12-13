package io.github.brandart1.grabbit

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Cutting a section without re-encoding, the way ffmpeg's stream copy does it:
 * video samples from the last keyframe at or before the start up to the last sample
 * before the end, audio from just before the start to the end, every timestamp
 * shifted so that the chosen start is time 0. The samples before the start get
 * negative times; media3's [Mp4Muxer] then writes an MP4 edit list (`elst`
 * media_time = how far before the start the track begins, see its `Boxes.edts`) so
 * players begin exactly at the start, and [Mp4Durations] trims the edit, track and
 * movie durations to the section's length so it also ends exactly there.
 *
 * Players that ignore edit lists (a few) show the frames from the keyframe on, i.e. up
 * to one GOP (a couple of seconds) before the chosen start.
 */
class CutSample(val timeUs: Long, val flags: Int, val data: ByteArray) {
    val key: Boolean get() = flags and C.BUFFER_FLAG_KEY_FRAME != 0
}

/**
 * Which video samples a copy cut keeps, fed in decode order ([offer]); returns the
 * samples to write, in decode order. Keeps everything from the last keyframe at or
 * before [startUs] (frames before the start are needed to decode the ones after it)
 * through the last sample, in decode order, that shows before [endUs]; a reference
 * frame that shows at or after the end but is decoded before such a sample (B-frames)
 * is kept too, the edit list hides it. Leading frames of an open GOP (shown before the
 * chosen keyframe, decodable only with the GOP before it) are dropped.
 */
class VideoTrim(private val startUs: Long, private val endUs: Long) {
    /** Time of the keyframe the section starts from, null until there is one. */
    var keyUs: Long? = null
        private set

    /** True once nothing more can be kept (the caller may stop reading). */
    var done = false
        private set

    /** Whether a sample at or after the end arrived (the input covers the section). */
    var sawEnd = false
        private set

    private var committed = false
    private val pending = ArrayList<CutSample>()
    private val tail = ArrayList<CutSample>()

    fun offer(s: CutSample): List<CutSample> {
        if (done) return emptyList()
        if (!committed) {
            if (s.key && s.timeUs <= startUs) {
                pending.clear()
                keyUs = s.timeUs
                pending += s
                return emptyList()
            }
            val k = keyUs
            if (k == null) {
                if (!s.key) return emptyList() // before the first keyframe
                // The first keyframe comes after the start: the section starts there.
                keyUs = s.timeUs
                committed = true
                return accept(s)
            }
            if (s.key) {
                committed = true
                val out = ArrayList(pending)
                pending.clear()
                out += accept(s)
                return out
            }
            if (s.timeUs < k) return emptyList() // leading frame of an open GOP
            pending += accept(s)
            if (done) {
                committed = true
                return ArrayList(pending).also { pending.clear() }
            }
            return emptyList()
        }
        return accept(s)
    }

    private fun accept(s: CutSample): List<CutSample> {
        if (s.timeUs >= endUs) {
            sawEnd = true
            if (s.key || s.timeUs >= endUs + LOOKAHEAD_US) {
                done = true
                tail.clear()
            } else {
                tail += s
            }
            return emptyList()
        }
        if (tail.isEmpty()) return listOf(s)
        val out = ArrayList(tail)
        tail.clear()
        out += s
        return out
    }

    /** End of the input: what is still held back (the section ends inside the first GOP). */
    fun finish(): List<CutSample> {
        done = true
        tail.clear()
        committed = true
        return ArrayList(pending).also { pending.clear() }
    }

    companion object {
        /**
         * How far past the end a frame decoded before one that still shows can lie
         * (B-frame reordering is a few frames; this is generous).
         */
        const val LOOKAHEAD_US = 1_000_000L
    }
}

/**
 * Which audio frames a copy cut keeps (every frame is a sync sample): the frame that
 * contains [startUs] plus a short preroll before it (AAC and Opus decoders need the
 * frames before to produce the first one correctly; the edit list hides them), then
 * every frame that starts before [endUs]. [prerollUs] stays below media3's limit for
 * applying an audio edit list sample-exactly (4 frames).
 */
class AudioTrim(private val startUs: Long, private val endUs: Long, private val prerollUs: Long = PREROLL_US) {
    /** Time of the first kept frame, null until known. */
    var firstUs: Long? = null
        private set
    var done = false
        private set
    var sawEnd = false
        private set

    private var started = false
    private val head = ArrayDeque<CutSample>()

    fun offer(s: CutSample): List<CutSample> {
        if (done) return emptyList()
        if (s.timeUs >= endUs) {
            sawEnd = true
            done = true
            return flushHead()
        }
        if (!started) {
            if (s.timeUs <= startUs) {
                head.addLast(s)
                while (head.size > 1 && head[1].timeUs <= startUs - prerollUs) head.removeFirst()
                return emptyList()
            }
            val out = flushHead() + s
            if (firstUs == null) firstUs = out.first().timeUs
            return out
        }
        return listOf(s)
    }

    private fun flushHead(): List<CutSample> {
        if (started) return emptyList()
        started = true
        val out = head.toList()
        head.clear()
        if (out.isNotEmpty()) firstUs = out.first().timeUs
        return out
    }

    fun finish(): List<CutSample> {
        done = true
        return flushHead()
    }

    companion object {
        const val PREROLL_US = 50_000L
    }
}

/**
 * Writes the copy-cut section [startUs, endUs) (source time) of the tracks added with
 * [addTrack] into an MP4 [output] with media3's [Mp4Muxer]. Samples go in per track in
 * decode order ([sample]); [done] turns true when nothing more is needed. [finish]
 * closes the file and sets its durations; any failure deletes [output].
 */
@OptIn(UnstableApi::class)
class SectionWriter(private val output: File, val startUs: Long, val endUs: Long) {
    class Unsupported(message: String) : IOException(message)

    /** What the section's tracks cover, for the caller's checks. */
    class TrackReport(val video: Boolean, val startUs: Long?, val sawEnd: Boolean, val samples: Int)

    class Report(val tracks: List<TrackReport>, val durationUs: Long) {
        /**
         * Whether every track starts at or before the section's start ([slackUs] of
         * tolerance) and reaches its end (or the input ended, [inputEnded]).
         */
        fun covers(startUs: Long, inputEnded: Boolean, slackUs: Long = 0): Boolean =
            tracks.isNotEmpty() && tracks.all {
                it.samples > 0 && it.startUs != null && it.startUs <= startUs + slackUs && (it.sawEnd || inputEnded)
            }
    }

    private class Track(val id: Int, val video: Boolean, val videoTrim: VideoTrim?, val audioTrim: AudioTrim?) {
        var samples = 0
        var maxRelUs = Long.MIN_VALUE
        var secondMaxRelUs = Long.MIN_VALUE
    }

    private val stream = FileOutputStream(output)
    private val muxer = Mp4Muxer.Builder(stream).build()
    private val tracks = ArrayList<Track>()
    private var closed = false
    private var orientationSet = false

    val durationUs: Long get() = endUs - startUs

    init {
        require(endUs > startUs) { "empty section" }
    }

    /** Adds a video or audio track; throws [Unsupported] for codecs MP4 can't hold here. */
    fun addTrack(input: Format): Int {
        var format = input
        if (format.sampleMimeType == MimeTypes.AUDIO_OPUS && format.initializationData.isNotEmpty()) {
            val dops = OpusConfig.forMuxer(format.initializationData[0]) ?: throw Unsupported("Opus header")
            format = format.buildUpon().setInitializationData(listOf(dops)).build()
        }
        val mime = format.sampleMimeType ?: throw Unsupported("track without MIME type")
        val video = MimeTypes.isVideo(mime)
        when {
            video && mime !in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES -> throw Unsupported("video $mime")
            !video && mime !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES -> throw Unsupported("audio $mime")
            video && mime == MimeTypes.VIDEO_VP9 && format.initializationData.isEmpty() ->
                throw Unsupported("VP9 without codec configuration")
        }
        if (video && !orientationSet && format.rotationDegrees in setOf(90, 180, 270)) {
            muxer.addMetadataEntry(Mp4OrientationData(format.rotationDegrees))
            orientationSet = true
        }
        val id = try {
            muxer.addTrack(format)
        } catch (e: Exception) {
            throw Unsupported("muxer refused $mime: ${e.message}")
        }
        tracks += Track(
            id, video,
            if (video) VideoTrim(startUs, endUs) else null,
            if (video) null else AudioTrim(startUs, endUs),
        )
        return tracks.size - 1
    }

    val done: Boolean
        get() = tracks.isNotEmpty() && tracks.all { it.videoTrim?.done ?: it.audioTrim!!.done }

    fun trackDone(track: Int): Boolean = tracks[track].let { it.videoTrim?.done ?: it.audioTrim!!.done }

    /** One sample of [track] in decode order, [timeUs] on the source's timeline. */
    fun sample(track: Int, timeUs: Long, flags: Int, data: ByteArray) {
        val t = tracks[track]
        val s = CutSample(timeUs, flags and (C.BUFFER_FLAG_KEY_FRAME), data)
        write(t, t.videoTrim?.offer(s) ?: t.audioTrim!!.offer(s))
    }

    private fun write(t: Track, samples: List<CutSample>) {
        for (s in samples) {
            val rel = s.timeUs - startUs
            muxer.writeSampleData(t.id, ByteBuffer.wrap(s.data), BufferInfo(rel, s.data.size, s.flags))
            t.samples++
            if (rel > t.maxRelUs) {
                t.secondMaxRelUs = t.maxRelUs
                t.maxRelUs = rel
            } else if (rel > t.secondMaxRelUs) {
                t.secondMaxRelUs = rel
            }
        }
    }

    /** Writes what is held back, closes the MP4 and trims its durations to the section. */
    fun finish(): Report {
        try {
            for (t in tracks) {
                write(t, t.videoTrim?.finish() ?: t.audioTrim!!.finish())
                if (t.video && t.samples > 0) {
                    // The last frame shows until the section's end (or for one frame if a
                    // kept reference frame lies beyond it; the edit list ends it anyway).
                    val gap = if (t.secondMaxRelUs != Long.MIN_VALUE) t.maxRelUs - t.secondMaxRelUs else 0L
                    val eos = maxOf(durationUs, t.maxRelUs + maxOf(gap, 1))
                    muxer.writeSampleData(t.id, ByteBuffer.allocate(0), BufferInfo(eos, 0, C.BUFFER_FLAG_END_OF_STREAM))
                }
            }
            if (tracks.none { it.samples > 0 }) throw Unsupported("nothing inside the section")
            muxer.close()
            closed = true
            stream.close()
            Mp4Durations.limit(output, durationUs)
            return report()
        } catch (e: Throwable) {
            abort()
            throw e
        }
    }

    fun report() = Report(
        tracks.map {
            TrackReport(it.video, it.videoTrim?.keyUs ?: it.audioTrim!!.firstUs, it.videoTrim?.sawEnd ?: it.audioTrim!!.sawEnd, it.samples)
        },
        durationUs,
    )

    /** Closes and deletes the output. */
    fun abort() {
        if (!closed) {
            closed = true
            runCatching { muxer.close() }
        }
        runCatching { stream.close() }
        output.delete()
    }
}

/**
 * Sets the presentation length of an MP4 written by [Mp4Muxer]: every track's edit
 * (`elst`), track (`tkhd`) and the movie (`mvhd`) duration become at most
 * [durationUs]. A track without an edit list (its first sample was at exactly 0) gets
 * one (`media_time` 0), so a reference frame kept past the end stays hidden there too.
 * The `moov` only grows into the `free` box the muxer leaves after it, or at the end of
 * the file when it is the last box, so no sample offset changes; if neither is possible
 * the missing edit lists are left out.
 */
object Mp4Durations {
    private class Box(val type: String, val start: Int, val end: Int, val header: Int)

    fun limit(file: File, durationUs: Long) {
        RandomAccessFile(file, "rw").use { raf ->
            val top = topBoxes(raf)
            val index = top.indexOfFirst { it.first == "moov" }
            if (index < 0) throw IOException("no moov box")
            val (_, moovStart, moovEnd) = top[index]
            val next = top.getOrNull(index + 1)
            val bytes = ByteArray((moovEnd - moovStart).toInt())
            raf.seek(moovStart)
            raf.readFully(bytes)

            val withEdits = patch(bytes, durationUs, insertEdits = true)
            val growth = withEdits.size - bytes.size
            val nextIsFree = next != null && next.first == "free" && next.second == moovEnd
            val freeSize = if (nextIsFree) next!!.third - next.second else 0L
            when {
                growth == 0 -> write(raf, moovStart, withEdits)
                nextIsFree && (freeSize == growth.toLong() || freeSize >= growth + 8L) -> {
                    write(raf, moovStart, withEdits)
                    val left = freeSize - growth
                    if (left > 0) {
                        raf.seek(moovStart + withEdits.size)
                        raf.writeInt(left.toInt())
                        raf.write("free".toByteArray(Charsets.ISO_8859_1))
                    }
                }
                next == null -> write(raf, moovStart, withEdits)
                else -> write(raf, moovStart, patch(bytes, durationUs, insertEdits = false))
            }
        }
    }

    private fun write(raf: RandomAccessFile, at: Long, bytes: ByteArray) {
        raf.seek(at)
        raf.write(bytes)
    }

    /** (type, start, end) of the top-level boxes. */
    private fun topBoxes(raf: RandomAccessFile): List<Triple<String, Long, Long>> {
        val out = ArrayList<Triple<String, Long, Long>>()
        var p = 0L
        val length = raf.length()
        while (p + 8 <= length) {
            raf.seek(p)
            var size = raf.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.ISO_8859_1)
            if (size == 1L) size = raf.readLong() else if (size == 0L) size = length - p
            if (size < 8 || p + size > length) throw IOException("bad box $type")
            out += Triple(type, p, p + size)
            p += size
        }
        return out
    }

    private fun children(b: ByteArray, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var p = from
        while (p + 8 <= to) {
            var size = ByteBuffer.wrap(b, p, 4).int.toLong() and 0xFFFFFFFFL
            val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                size = ByteBuffer.wrap(b, p + 8, 8).long
                header = 16
            } else if (size == 0L) size = (to - p).toLong()
            if (size < header || p + size > to) throw IOException("bad box $type")
            out += Box(type, p, (p + size).toInt(), header)
            p += size.toInt()
        }
        return out
    }

    /** The patched `moov` (the whole box, [moov] includes its header). */
    private fun patch(moov: ByteArray, durationUs: Long, insertEdits: Boolean): ByteArray {
        val b = moov.copyOf()
        val buf = ByteBuffer.wrap(b)
        val moovBox = children(b, 0, b.size).single()
        val kids = children(b, moovBox.header, b.size)
        val mvhd = kids.firstOrNull { it.type == "mvhd" } ?: throw IOException("no mvhd")
        val mvhdVersion = b[mvhd.start + 8].toInt()
        val mvhdScaleAt = mvhd.start + 12 + if (mvhdVersion == 1) 16 else 8
        val movieTimescale = buf.getInt(mvhdScaleAt).toLong() and 0xFFFFFFFFL
        if (movieTimescale <= 0) throw IOException("bad mvhd")
        val limit = Math.floorDiv(durationUs * movieTimescale + 500_000, 1_000_000)
        fun readDur(at: Int, v1: Boolean) = if (v1) buf.getLong(at) else buf.getInt(at).toLong() and 0xFFFFFFFFL
        fun writeDur(at: Int, v1: Boolean, d: Long) {
            if (v1) buf.putLong(at, d) else buf.putInt(at, d.toInt())
        }

        val inserts = ArrayList<Pair<Int, ByteArray>>() // (offset after tkhd, edts box)
        val grownTraks = ArrayList<Box>()
        var movie = 0L
        for (trak in kids.filter { it.type == "trak" }) {
            val parts = children(b, trak.start + trak.header, trak.end)
            val tkhd = parts.firstOrNull { it.type == "tkhd" } ?: continue
            val tkhdV1 = b[tkhd.start + 8].toInt() == 1
            val tkhdDurAt = tkhd.start + 12 + if (tkhdV1) 24 else 16
            var presented: Long? = null
            parts.firstOrNull { it.type == "edts" }?.let { edts ->
                children(b, edts.start + edts.header, edts.end).firstOrNull { it.type == "elst" }?.let { elst ->
                    val v1 = b[elst.start + 8].toInt() == 1
                    val count = buf.getInt(elst.start + 12)
                    var total = 0L
                    for (i in 0 until count) {
                        val at = elst.start + 16 + i * if (v1) 20 else 12
                        val d = readDur(at, v1)
                        val nd = minOf(d, maxOf(0L, limit - total))
                        writeDur(at, v1, nd)
                        total += nd
                    }
                    presented = total
                }
            }
            val trackDuration = readDur(tkhdDurAt, tkhdV1)
            val newDuration = presented ?: minOf(trackDuration, limit)
            writeDur(tkhdDurAt, tkhdV1, newDuration)
            movie = maxOf(movie, newDuration)
            if (presented == null && insertEdits) {
                inserts += tkhd.end to edts(newDuration)
                grownTraks += trak
            }
        }
        writeDur(mvhdScaleAt + 4, mvhdVersion == 1, movie)
        if (inserts.isEmpty()) return b

        // Splice the new boxes in and grow the sizes of their traks and the moov.
        val out = java.io.ByteArrayOutputStream(b.size + inserts.size * 44)
        var p = 0
        for ((at, box) in inserts.sortedBy { it.first }) {
            out.write(b, p, at - p)
            out.write(box)
            p = at
        }
        out.write(b, p, b.size - p)
        val r = out.toByteArray()
        val rb = ByteBuffer.wrap(r)
        fun shift(pos: Int) = pos + inserts.filter { it.first <= pos }.sumOf { it.second.size }
        for (trak in grownTraks) {
            if (trak.header != 8) throw IOException("64-bit trak")
            val added = inserts.filter { it.first > trak.start && it.first <= trak.end }.sumOf { it.second.size }
            rb.putInt(shift(trak.start), (trak.end - trak.start) + added)
        }
        if (moovBox.header != 8) throw IOException("64-bit moov")
        rb.putInt(0, r.size)
        return r
    }

    /** An `edts` with one edit: the media from time 0 for [duration] (movie timescale). */
    private fun edts(duration: Long): ByteArray {
        val bb = ByteBuffer.allocate(44)
        bb.putInt(44).put("edts".toByteArray(Charsets.ISO_8859_1))
        bb.putInt(36).put("elst".toByteArray(Charsets.ISO_8859_1))
        bb.putInt(1 shl 24) // version 1, no flags
        bb.putInt(1) // one entry
        bb.putLong(duration)
        bb.putLong(0) // media_time
        bb.putShort(1).putShort(0) // rate 1.0
        return bb.array()
    }
}

/**
 * VP9 codec configuration for MP4 (`vpcC`) when the source has none (YouTube's WebM
 * files carry no CodecPrivate): profile, bit depth and chroma subsampling from the
 * first keyframe's uncompressed header, the level from the picture size and rate.
 * Returned as Matroska CodecPrivate features (id, length 1, value), which media3's
 * Mp4Muxer turns into the `vpcC` box.
 */
object Vp9Config {
    /** VP9 levels (×10) with their max luma picture size and luma sample rate. */
    private val levels = listOf(
        Triple(10, 36_864L, 829_440L), Triple(11, 73_728L, 2_764_800L),
        Triple(20, 122_880L, 4_608_000L), Triple(21, 245_760L, 9_216_000L),
        Triple(30, 552_960L, 20_736_000L), Triple(31, 983_040L, 36_864_000L),
        Triple(40, 2_228_224L, 83_558_400L), Triple(41, 2_228_224L, 160_432_128L),
        Triple(50, 8_912_896L, 311_951_360L), Triple(51, 8_912_896L, 588_251_136L),
        Triple(52, 8_912_896L, 1_176_502_272L), Triple(60, 35_651_584L, 1_176_502_272L),
        Triple(61, 35_651_584L, 2_353_004_544L), Triple(62, 35_651_584L, 4_706_009_088L),
    )

    fun level(width: Int, height: Int, fps: Float): Int {
        val picture = width.toLong() * height
        val rate = (picture * (if (fps > 0) fps else 30f)).toLong()
        return levels.firstOrNull { picture <= it.second && rate <= it.third }?.first ?: 62
    }

    /** The CodecPrivate for [keyframe] (one VP9 frame or superframe), or null if it is no keyframe. */
    fun codecPrivate(keyframe: ByteArray, width: Int, height: Int, fps: Float): ByteArray? {
        val r = Bits(keyframe)
        if (r.read(2) != 2) return null // frame_marker
        val profile = r.read(1) or (r.read(1) shl 1)
        if (profile == 3) r.read(1)
        if (r.read(1) == 1) return null // show_existing_frame
        if (r.read(1) != 0) return null // not a keyframe
        r.read(2) // show_frame, error_resilient_mode
        if (r.read(24) != 0x498342) return null // sync code
        var bitDepth = 8
        if (profile >= 2) bitDepth = if (r.read(1) == 1) 12 else 10
        val colorSpace = r.read(3)
        // vpcC chroma_subsampling: 1 = 4:2:0 (colocated), 2 = 4:2:2, 3 = 4:4:4.
        var subsampling = 1
        if (colorSpace != 7) {
            r.read(1) // color_range
            if (profile == 1 || profile == 3) {
                val x = r.read(1)
                val y = r.read(1)
                subsampling = when {
                    x == 1 && y == 1 -> 1
                    x == 1 -> 2
                    else -> 3
                }
            }
        } else subsampling = 3
        return byteArrayOf(
            1, 1, profile.toByte(),
            2, 1, level(width, height, fps).toByte(),
            3, 1, bitDepth.toByte(),
            4, 1, subsampling.toByte(),
        )
    }

    private class Bits(val b: ByteArray) {
        var pos = 0
        fun read(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = pos ushr 3
                if (byte >= b.size) throw IOException("VP9 header too short")
                v = (v shl 1) or ((b[byte].toInt() ushr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }
    }
}

/**
 * Opus in MP4: media3's Mp4Muxer writes the `dOps` box as the codec header's bytes
 * after "OpusHead", but `dOps` is version 0 and big-endian while the Ogg/Matroska
 * OpusHead is version 1 and little-endian (ffmpeg refuses such a file). This rewrites
 * an OpusHead so that the muxer's output is a correct `dOps`.
 */
object OpusConfig {
    fun forMuxer(head: ByteArray): ByteArray? {
        if (head.size < 19 || String(head, 0, 8, Charsets.ISO_8859_1) != "OpusHead") return null
        val le = ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val channels = head[9]
        val preSkip = le.getShort(10)
        val rate = le.getInt(12)
        val gain = le.getShort(16)
        val family = head[18]
        val rest = if (family.toInt() != 0) head.copyOfRange(19, minOf(head.size, 21 + (channels.toInt() and 0xFF))) else ByteArray(0)
        val out = ByteBuffer.allocate(8 + 11 + rest.size) // big-endian
        out.put("OpusHead".toByteArray(Charsets.ISO_8859_1))
        out.put(0) // dOps version
        out.put(channels)
        out.putShort(preSkip)
        out.putInt(rate)
        out.putShort(gain)
        out.put(family)
        out.put(rest)
        return out.array()
    }
}
