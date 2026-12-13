package io.github.brandart1.grabbit

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Puts downloaded HLS segments (MPEG-TS with H.264, packed ADTS audio; see [Hls])
 * into one MP4 without re-encoding, with media3's [Mp4Muxer] (pure Java, the muxer
 * the Transformer itself uses). Timestamps are rebased as in [HlsTiming]: file time 0
 * is the first video keyframe, so [Result.windowStartUs] says exactly where the
 * user's section lies in the file. Audio-only (M4A): file time 0 is the first audio
 * frame.
 */
@OptIn(UnstableApi::class)
object HlsAssembler {
    class AssembleException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /**
     * [windowStartUs] = video time of file time 0; [videoStartUs]/[videoEndUs] and
     * [audioStartUs]/[audioEndUs] = the video times each track covers (null if absent).
     */
    data class Result(
        val windowStartUs: Long,
        val videoStartUs: Long?,
        val videoEndUs: Long?,
        val audioStartUs: Long?,
        val audioEndUs: Long?,
        val videoFrames: Int,
        val audioFrames: Int,
    ) {
        /** Whether both tracks cover [startUs, endUs) (video time). */
        fun covers(startUs: Long, endUs: Long, slackUs: Long = 0): Boolean {
            val v = videoStartUs == null || (videoStartUs <= startUs && videoEndUs!! + slackUs >= endUs)
            val a = audioStartUs == null || (audioStartUs <= startUs && audioEndUs!! + slackUs >= endUs)
            return v && a && (videoStartUs != null || audioStartUs != null)
        }
    }

    /** Most frames a GOP may span backwards: B-frames before a later keyframe's PTS. */
    private const val MAX_GAP_US = 1_000_000L

    /**
     * Blocking. [video] / [audio]: the segment files in order (either may be empty,
     * not both). Throws [AssembleException] (output deleted) on anything unexpected,
     * InterruptedException when [cancelled].
     */
    fun assemble(video: List<File>, audio: List<File>, output: File, cancelled: () -> Boolean): Result {
        require(video.isNotEmpty() || audio.isNotEmpty())
        output.delete()
        try {
            return FileOutputStream(output).use { out ->
                val muxer = Mp4Muxer.Builder(out).build()
                var closed = false
                try {
                    val r = write(muxer, video, audio, cancelled)
                    muxer.close()
                    closed = true
                    r
                } finally {
                    if (!closed) runCatching { muxer.close() }
                }
            }.also {
                if (!output.isFile || output.length() == 0L) throw AssembleException("empty output")
            }
        } catch (e: Throwable) {
            output.delete()
            throw when (e) {
                is InterruptedException, is AssembleException -> e
                else -> AssembleException("${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }

    /** Reads the audio segments one at a time, as frames with their video time. */
    private class AudioCursor(private val files: List<File>) {
        var config: Adts.Config? = null
        private var fileIndex = -1
        private var bytes = ByteArray(0)
        private var segment: Adts.Segment? = null
        private var frame = 0
        var frames = 0
            private set

        /** Video time (µs) of the next frame, or null at the end. */
        fun peekUs(): Long? {
            while (true) {
                val s = segment
                if (s != null && frame < s.frames.size) {
                    return HlsTiming.audioVideoTimeUs(s.timestampTicks!!, frame, s.config.sampleRate)
                }
                if (fileIndex + 1 >= files.size) return null
                fileIndex++
                bytes = files[fileIndex].readBytes()
                val next = Adts.parse(bytes)
                if (next.timestampTicks == null) throw AssembleException("audio segment without timestamp")
                if (config == null) config = next.config
                else if (next.config != config) throw AssembleException("audio config changes")
                segment = next
                frame = 0
            }
        }

        fun take(): ByteBuffer {
            val f = segment!!.frames[frame++]
            frames++
            return ByteBuffer.wrap(bytes.copyOfRange(f.payload, f.end))
        }

        fun skip() {
            frame++
        }

        fun frameUs(): Long = config?.let { 1024L * 1_000_000 / it.sampleRate } ?: 0
    }

    private fun write(muxer: Mp4Muxer, video: List<File>, audio: List<File>, cancelled: () -> Boolean): Result {
        val audioCursor = AudioCursor(audio)
        val firstAudioUs = if (audio.isNotEmpty()) audioCursor.peekUs() ?: throw AssembleException("no audio frames") else null
        val audioConfig = audioCursor.config

        var videoTrack = -1
        var audioTrack = -1
        fun addAudioTrack() {
            val c = audioConfig ?: return
            audioTrack = muxer.addTrack(
                Format.Builder()
                    .setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setCodecs("mp4a.40.${c.objectType}")
                    .setSampleRate(c.sampleRate)
                    .setChannelCount(c.channels)
                    .setInitializationData(listOf(c.audioSpecificConfig()))
                    .build()
            )
        }

        if (video.isEmpty()) {
            // Audio only: file time 0 = the first audio frame.
            val start = firstAudioUs!!
            addAudioTrack()
            var last = start
            while (true) {
                if (cancelled()) throw InterruptedException("cancelled")
                val t = audioCursor.peekUs() ?: break
                if (t < last) throw AssembleException("audio goes back in time")
                last = t
                val data = audioCursor.take()
                muxer.writeSampleData(audioTrack, data, BufferInfo(t - start, data.remaining(), C.BUFFER_FLAG_KEY_FRAME))
            }
            return Result(start, null, null, start, last + audioCursor.frameUs(), 0, audioCursor.frames)
        }

        var firstKeyPts = -1L
        var firstKeyDts = -1L
        var windowStartUs = 0L
        var lastDts = Long.MIN_VALUE
        var maxPtsUs = Long.MIN_VALUE
        var frameUs = 40_000L
        var videoFrames = 0
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var audioStartUs: Long? = null
        var audioEndUs: Long? = null

        fun writeAudioUpTo(fileUs: Long) {
            if (audioTrack < 0) return
            while (true) {
                val t = audioCursor.peekUs() ?: return
                val ft = t - windowStartUs
                if (ft > fileUs) return
                if (ft < 0) {
                    audioCursor.skip()
                    continue
                }
                if (audioStartUs == null) audioStartUs = t
                val data = audioCursor.take()
                muxer.writeSampleData(audioTrack, data, BufferInfo(ft, data.remaining(), C.BUFFER_FLAG_KEY_FRAME))
                audioEndUs = t + audioCursor.frameUs()
            }
        }

        for (file in video) {
            if (cancelled()) throw InterruptedException("cancelled")
            val bytes = file.readBytes()
            TsDemuxer.demux(bytes) { unit ->
                if (firstKeyPts < 0) {
                    if (!unit.keyframe) return@demux // a segment should start with one; skip until it does
                    firstKeyPts = unit.pts
                    firstKeyDts = unit.dts
                    windowStartUs = HlsTiming.windowStartUs(unit.dts)
                    sps = H264.nal(unit.data, 7)
                    pps = H264.nal(unit.data, 8)
                    val s = sps ?: throw AssembleException("no SPS before the first keyframe")
                    val p = pps ?: throw AssembleException("no PPS before the first keyframe")
                    val info = NalUnitUtil.parseSpsNalUnit(s, 4, s.size)
                    videoTrack = muxer.addTrack(
                        Format.Builder()
                            .setSampleMimeType(MimeTypes.VIDEO_H264)
                            .setWidth(info.width)
                            .setHeight(info.height)
                            .setInitializationData(listOf(s, p))
                            .build()
                    )
                    addAudioTrack()
                }
                if (unit.dts <= lastDts) throw AssembleException("video DTS not increasing")
                if (lastDts != Long.MIN_VALUE) {
                    val step = Hls.ticksToUs(unit.dts - lastDts)
                    if (step > MAX_GAP_US) throw AssembleException("gap in the video")
                    if (videoFrames == 1) frameUs = step
                }
                lastDts = unit.dts
                // Leading frames that show before the first keyframe (open GOP) would need
                // the GOP before it; YouTube's segments start closed.
                if (unit.pts < firstKeyPts) throw AssembleException("frame before the first keyframe")
                if (unit.keyframe) {
                    val s = H264.nal(unit.data, 7)
                    if (s != null && !s.contentEquals(sps)) throw AssembleException("SPS changes")
                }
                val ptsUs = HlsTiming.videoUs(unit.pts, firstKeyPts)
                val dtsUs = HlsTiming.videoUs(unit.dts, firstKeyPts)
                writeAudioUpTo(dtsUs)
                muxer.writeSampleData(
                    videoTrack, ByteBuffer.wrap(unit.data),
                    BufferInfo(ptsUs, unit.data.size, if (unit.keyframe) C.BUFFER_FLAG_KEY_FRAME else 0),
                )
                videoFrames++
                if (ptsUs > maxPtsUs) maxPtsUs = ptsUs
            }
        }
        if (videoFrames == 0) throw AssembleException("no video keyframe")
        writeAudioUpTo(Long.MAX_VALUE)
        if (audio.isNotEmpty() && audioStartUs == null) throw AssembleException("no audio inside the video")
        return Result(
            windowStartUs = windowStartUs,
            videoStartUs = windowStartUs,
            videoEndUs = windowStartUs + maxPtsUs + frameUs,
            audioStartUs = audioStartUs,
            audioEndUs = audioEndUs,
            videoFrames = videoFrames,
            audioFrames = audioCursor.frames,
        )
    }
}
