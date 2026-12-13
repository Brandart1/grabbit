package io.github.brandart1.grabbit

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Puts tracks from several MP4 files into one normal MP4/M4A without re-encoding
 * (MediaExtractor + MediaMuxer). Used for TikTok's DASH gears: a fragmented MP4 with
 * video only plus a fragmented MP4 with its AAC sound. The platform MP4 extractor reads
 * fragmented MP4 (moof/trun, sidx) as well as plain MP4.
 */
object Muxer {
    class MuxException(message: String, cause: Throwable? = null) : IOException(message, cause)

    const val VIDEO = "video/"
    const val AUDIO = "audio/"

    private class Track(val extractor: MediaExtractor, val index: Int, val buffer: ByteBuffer) {
        var done = false
        var samples = 0L
    }

    /**
     * Blocking. For each of [inputs] (file, [VIDEO] or [AUDIO]) the first track of that
     * kind goes into [output] (MPEG-4), samples interleaved by time. Throws MuxException
     * (output deleted) on any problem, InterruptedException when [cancelled].
     */
    fun mux(inputs: List<Pair<File, String>>, output: File, cancelled: () -> Boolean) {
        require(inputs.isNotEmpty())
        output.delete()
        val extractors = mutableListOf<MediaExtractor>()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            val m = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val tracks = inputs.map { (file, kind) ->
                val ex = MediaExtractor()
                extractors += ex
                ex.setDataSource(file.absolutePath)
                val i = (0 until ex.trackCount).firstOrNull {
                    ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true
                } ?: throw MuxException("no $kind track in ${file.name}")
                ex.selectTrack(i)
                val format = ex.getTrackFormat(i)
                if (kind == VIDEO && format.containsKey(MediaFormat.KEY_ROTATION)) {
                    m.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
                }
                val max = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                    format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
                Track(ex, m.addTrack(format), ByteBuffer.allocateDirect(maxOf(max, 4 shl 20)))
            }
            // MediaMuxer refuses negative times (e.g. AAC priming in an edit list): shift all
            // tracks by the same amount so they stay in sync.
            val shift = minOf(0L, tracks.minOf { it.extractor.sampleTime })
            m.start()
            started = true
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (cancelled()) throw InterruptedException("cancelled")
                // The track whose next sample comes first, so the output is interleaved.
                val t = tracks.filter { !it.done }.minByOrNull { it.extractor.sampleTime } ?: break
                val ex = t.extractor
                val size = ex.readSampleData(t.buffer, 0)
                if (size < 0) {
                    t.done = true
                    continue
                }
                val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, ex.sampleTime - shift, flags)
                m.writeSampleData(t.index, t.buffer, info)
                t.samples++
                if (!ex.advance()) t.done = true
            }
            if (tracks.any { it.samples == 0L }) throw MuxException("a track had no samples")
            m.stop()
            started = false
            m.release()
            muxer = null
            check(output, inputs.size)
        } catch (e: Throwable) {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            muxer = null
            output.delete()
            throw when (e) {
                is InterruptedException, is MuxException -> e
                else -> MuxException(e.message ?: e.javaClass.simpleName, e)
            }
        } finally {
            extractors.forEach { runCatching { it.release() } }
        }
    }

    /** The result must open and have all tracks. */
    private fun check(output: File, tracks: Int) {
        if (!output.isFile || output.length() == 0L) throw MuxException("empty output")
        val ex = MediaExtractor()
        try {
            ex.setDataSource(output.absolutePath)
            if (ex.trackCount != tracks) throw MuxException("output has ${ex.trackCount} of $tracks tracks")
        } finally {
            ex.release()
        }
    }
}
