package io.github.brandart1.grabbit

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.muxer.Mp4Muxer
import java.io.File
import java.io.IOException

/**
 * Turns downloaded HLS segments straight into the finished section, without
 * re-encoding and without an intermediate file: video from MPEG-TS (H.264, see [Hls])
 * or fragmented MP4 (init segment + fragments: VP9, AV1, H.264, H.265) and packed ADTS
 * audio are fed, with their times in the video's timeline, into a [SectionWriter],
 * which keeps the section (from the keyframe before its start, MP4 edit list for the
 * exact start) and writes it with media3's [Mp4Muxer].
 *
 * Time base: TS video as in [HlsTiming] (a frame's video time = its PTS minus the first
 * keyframe's reorder delay); fMP4 video = its decode time (`tfdt`) and composition
 * offsets as media3 reads them, which for YouTube equals the playlist (EXTINF) time
 * and the audio's ID3 time (checked on the homelab against the TS variant of the same
 * video); audio = the ID3 timestamp + 1024 samples per frame.
 */
@OptIn(UnstableApi::class)
object HlsAssembler {
    class AssembleException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** The video segments: MPEG-TS files, or an fMP4 init segment and its fragments. */
    sealed class Video {
        class Ts(val files: List<File>) : Video()
        class Fmp4(val init: File, val fragments: List<File>) : Video()
    }

    class Result(val report: SectionWriter.Report, val videoCodec: String?) {
        val videoFrames get() = report.tracks.filter { it.video }.sumOf { it.samples }
        val audioFrames get() = report.tracks.filter { !it.video }.sumOf { it.samples }
    }

    /** Most frames a GOP may span backwards: B-frames before a later keyframe's PTS. */
    private const val MAX_GAP_US = 1_000_000L

    /**
     * Blocking. Writes the section [range] (video time) of [video] (null = audio only,
     * an M4A) and [audio] (may be empty for video only) to [output]. [onProgress] gets
     * 0..100. Throws [AssembleException] or [SectionWriter.Unsupported] (output deleted)
     * on anything unexpected, InterruptedException when [cancelled]. Whether the result
     * covers the section is for the caller to check ([Result.report]).
     */
    fun assembleSection(
        video: Video?,
        audio: List<File>,
        output: File,
        range: ClipRange,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit = {},
    ): Result {
        require(video != null || audio.isNotEmpty())
        output.delete()
        val writer = SectionWriter(output, range.startMs * 1000, range.endMs * 1000)
        try {
            val progress = Progress(writer, onProgress)
            val audioCursor = AudioCursor(audio)
            if (audio.isNotEmpty() && audioCursor.peekUs() == null) throw AssembleException("no audio frames")
            var audioTrack = -1
            fun addAudioTrack() {
                val c = audioCursor.config ?: return
                audioTrack = writer.addTrack(
                    Format.Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_AAC)
                        .setCodecs("mp4a.40.${c.objectType}")
                        .setSampleRate(c.sampleRate)
                        .setChannelCount(c.channels)
                        .setInitializationData(listOf(c.audioSpecificConfig()))
                        .build()
                )
            }
            /** Writes the audio frames up to video time [us]. */
            fun audioUpTo(us: Long) {
                if (audioTrack < 0) return
                while (!writer.trackDone(audioTrack)) {
                    if (cancelled()) throw InterruptedException("cancelled")
                    val t = audioCursor.peekUs() ?: return
                    if (t > us) return
                    writer.sample(audioTrack, t, C.BUFFER_FLAG_KEY_FRAME, audioCursor.take())
                    if (video == null) progress.at(t)
                }
            }

            var codec: String? = null
            when (video) {
                null -> addAudioTrack()
                is Video.Ts -> codec = writeTs(video.files, writer, cancelled, progress, ::addAudioTrack, ::audioUpTo)
                is Video.Fmp4 -> codec = writeFmp4(video, writer, cancelled, progress, ::addAudioTrack, ::audioUpTo)
            }
            audioUpTo(Long.MAX_VALUE)
            val report = writer.finish()
            onProgress(100)
            return Result(report, codec)
        } catch (e: Throwable) {
            writer.abort()
            throw when (e) {
                is InterruptedException, is AssembleException, is SectionWriter.Unsupported -> e
                is Hls.Unsupported -> AssembleException(e.message ?: "unsupported", e)
                else -> AssembleException("${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }

    private class Progress(val writer: SectionWriter, val onProgress: (Int) -> Unit) {
        private var last = -1
        fun at(us: Long) {
            val pct = ((us - writer.startUs) * 100 / (writer.endUs - writer.startUs)).toInt().coerceIn(0, 99)
            if (pct > last) {
                last = pct
                onProgress(pct)
            }
        }
    }

    /** MPEG-TS video (H.264). Returns the codec. */
    private fun writeTs(
        files: List<File>,
        writer: SectionWriter,
        cancelled: () -> Boolean,
        progress: Progress,
        addAudioTrack: () -> Unit,
        audioUpTo: (Long) -> Unit,
    ): String {
        var videoTrack = -1
        var firstKeyPts = -1L
        var windowStartUs = 0L
        var lastDts = Long.MIN_VALUE
        var sps: ByteArray? = null
        for (file in files) {
            if (cancelled()) throw InterruptedException("cancelled")
            if (videoTrack >= 0 && writer.trackDone(videoTrack)) break
            val bytes = file.readBytes()
            TsDemuxer.demux(bytes) { unit ->
                if (videoTrack >= 0 && writer.trackDone(videoTrack)) return@demux
                if (firstKeyPts < 0) {
                    if (!unit.keyframe) return@demux // a segment should start with one; skip until it does
                    firstKeyPts = unit.pts
                    windowStartUs = HlsTiming.windowStartUs(unit.dts)
                    sps = H264.nal(unit.data, 7)
                    val s = sps ?: throw AssembleException("no SPS before the first keyframe")
                    val p = H264.nal(unit.data, 8) ?: throw AssembleException("no PPS before the first keyframe")
                    val info = NalUnitUtil.parseSpsNalUnit(s, 4, s.size)
                    videoTrack = writer.addTrack(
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
                if (lastDts != Long.MIN_VALUE && Hls.ticksToUs(unit.dts - lastDts) > MAX_GAP_US) {
                    throw AssembleException("gap in the video")
                }
                lastDts = unit.dts
                // Leading frames that show before the first keyframe (open GOP) would need
                // the GOP before it; YouTube's segments start closed.
                if (unit.pts < firstKeyPts) throw AssembleException("frame before the first keyframe")
                if (unit.keyframe) {
                    val s = H264.nal(unit.data, 7)
                    if (s != null && !s.contentEquals(sps)) throw AssembleException("SPS changes")
                }
                val timeUs = windowStartUs + HlsTiming.videoUs(unit.pts, firstKeyPts)
                audioUpTo(windowStartUs + HlsTiming.videoUs(unit.dts, firstKeyPts))
                writer.sample(videoTrack, timeUs, if (unit.keyframe) C.BUFFER_FLAG_KEY_FRAME else 0, unit.data)
                progress.at(timeUs)
            }
        }
        if (videoTrack < 0) throw AssembleException("no video keyframe")
        return MimeTypes.VIDEO_H264
    }

    /** Fragmented MP4 video, read with media3's FragmentedMp4Extractor. Returns the codec. */
    private fun writeFmp4(
        video: Video.Fmp4,
        writer: SectionWriter,
        cancelled: () -> Boolean,
        progress: Progress,
        addAudioTrack: () -> Unit,
        audioUpTo: (Long) -> Unit,
    ): String {
        var videoTrack = -1
        var codec: String? = null
        var lastUs = Long.MIN_VALUE
        FilesInput(listOf(video.init) + video.fragments).use { files ->
            CopyCutter.read(
                files, FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED), seekToUs = 0, cancelled,
                object : CopyCutter.Handler {
                    override fun tracks(formats: List<Format?>): IntArray {
                        val i = formats.indexOfFirst { MimeTypes.isVideo(it?.sampleMimeType) }
                        if (i < 0) throw AssembleException("no video track in the init segment")
                        codec = formats[i]!!.sampleMimeType
                        videoTrack = writer.addTrack(formats[i]!!)
                        addAudioTrack()
                        return IntArray(formats.size) { if (it == i) videoTrack else -1 }
                    }

                    override fun sample(track: Int, timeUs: Long, flags: Int, data: ByteArray) {
                        if (flags and C.BUFFER_FLAG_ENCRYPTED != 0) throw AssembleException("encrypted")
                        if (lastUs != Long.MIN_VALUE && timeUs - lastUs > MAX_GAP_US) throw AssembleException("gap in the video")
                        lastUs = maxOf(lastUs, timeUs)
                        audioUpTo(timeUs)
                        writer.sample(track, timeUs, flags, data)
                        progress.at(timeUs)
                    }

                    override fun done() = videoTrack >= 0 && writer.trackDone(videoTrack)
                })
        }
        if (videoTrack < 0) throw AssembleException("no video")
        return codec ?: "unknown"
    }

    /** Reads the audio segments one at a time, as frames with their video time. */
    private class AudioCursor(private val files: List<File>) {
        var config: Adts.Config? = null
        private var fileIndex = -1
        private var bytes = ByteArray(0)
        private var segment: Adts.Segment? = null
        private var frame = 0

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

        fun take(): ByteArray {
            val f = segment!!.frames[frame++]
            return bytes.copyOfRange(f.payload, f.end)
        }
    }
}
