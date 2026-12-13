package io.github.brandart1.grabbit

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Cuts a section out of a finished file without re-encoding ([SectionWriter]): reads
 * MP4, fragmented MP4 or Matroska/WebM with media3's extractors (pure Java, the ones
 * ExoPlayer and the Transformer use) and writes an MP4/M4A. The result is exact
 * through its edit list. Throws [SectionWriter.Unsupported] for what it can't copy
 * (other containers, codecs MP4 can't hold, encrypted samples); the caller then
 * re-encodes with the Transformer.
 */
@OptIn(UnstableApi::class)
object CopyCutter {
    /** How far before the start the reading begins after a seek (audio preroll, keyframe search). */
    private const val SEEK_BEFORE_US = 1_000_000L

    /**
     * Blocking. [range] = the section in [input]'s time. [audioOnly]: only the audio
     * track (M4A). [onProgress] gets 0..100. Throws InterruptedException when
     * [cancelled]. Returns the writer's report (already checked: the file covers the
     * section).
     */
    fun cut(
        input: File,
        output: File,
        range: ClipRange,
        audioOnly: Boolean,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): SectionWriter.Report {
        output.delete()
        val startUs = range.startMs * 1000
        val endUs = range.endMs * 1000
        val writer = SectionWriter(output, startUs, endUs)
        try {
            FilesInput(listOf(input)).use { files ->
                sniff(files) ?: throw SectionWriter.Unsupported("container not recognized")
                val vp9Config = vp9ConfigIfMissing(files, cancelled)
                val extractor = sniff(files)!!
                var lastPct = -1
                val result = read(files, extractor, seekToUs = maxOf(0L, startUs - SEEK_BEFORE_US), cancelled,
                    object : Handler {
                        override fun tracks(formats: List<Format?>): IntArray = IntArray(formats.size) { i ->
                            var f = formats[i]
                            if (f != null && f.sampleMimeType == MimeTypes.VIDEO_VP9 && f.initializationData.isEmpty() && vp9Config != null) {
                                f = f.buildUpon().setInitializationData(listOf(vp9Config)).build()
                            }
                            val mime = f?.sampleMimeType
                            when {
                                f == null || mime == null -> -1
                                MimeTypes.isVideo(mime) && !audioOnly -> writer.addTrack(f)
                                MimeTypes.isAudio(mime) -> writer.addTrack(f)
                                else -> -1
                            }
                        }

                        override fun sample(track: Int, timeUs: Long, flags: Int, data: ByteArray) {
                            if (flags and C.BUFFER_FLAG_ENCRYPTED != 0) throw SectionWriter.Unsupported("encrypted")
                            writer.sample(track, timeUs, flags, data)
                            val pct = ((timeUs - startUs) * 100 / (endUs - startUs)).toInt().coerceIn(0, 99)
                            if (pct > lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }

                        override fun done() = writer.done
                    })
                if (result.noTracks) throw SectionWriter.Unsupported("no audio or video track")
                val report = writer.finish()
                if (!report.covers(startUs, inputEnded = true, slackUs = START_SLACK_US)) {
                    output.delete()
                    throw SectionWriter.Unsupported("the file doesn't cover the section")
                }
                onProgress(100)
                return report
            }
        } catch (e: Throwable) {
            writer.abort()
            throw e
        }
    }

    /**
     * VP9 in WebM usually has no codec configuration, which MP4 needs (`vpcC`): made
     * from the first keyframe ([Vp9Config]); null when not needed or not possible.
     */
    private fun vp9ConfigIfMissing(files: FilesInput, cancelled: () -> Boolean): ByteArray? {
        var format: Format? = null
        var config: ByteArray? = null
        var finished = false
        val extractor = sniff(files) ?: return null
        read(files, extractor, seekToUs = 0, cancelled, object : Handler {
            override fun tracks(formats: List<Format?>): IntArray {
                format = formats.firstOrNull {
                    it?.sampleMimeType == MimeTypes.VIDEO_VP9 && it.initializationData.isEmpty()
                }
                if (format == null) finished = true
                return IntArray(formats.size) { if (formats[it] === format) 0 else -1 }
            }

            override fun sample(track: Int, timeUs: Long, flags: Int, data: ByteArray) {
                if (finished || flags and C.BUFFER_FLAG_KEY_FRAME == 0) return
                val f = format!!
                config = runCatching { Vp9Config.codecPrivate(data, f.width, f.height, f.frameRate) }.getOrNull()
                finished = true
            }

            override fun done() = finished
        })
        return config
    }

    /**
     * A section starting at 0 may begin a frame before the file's first keyframe
     * (rounding, or audio starting a few ms late); that much is tolerated.
     */
    const val START_SLACK_US = 50_000L

    interface Handler {
        /** The tracks' formats (null = no format); returns the sink's track per index, -1 = skip. */
        fun tracks(formats: List<Format?>): IntArray
        fun sample(track: Int, timeUs: Long, flags: Int, data: ByteArray)
        /** True when nothing more is needed (stops reading). */
        fun done(): Boolean
    }

    class ReadResult(val noTracks: Boolean, val reachedEnd: Boolean)

    /** The extractor that recognizes [files] (MP4, fragmented MP4, Matroska/WebM), or null. */
    fun sniff(files: FilesInput): Extractor? {
        val candidates = listOf(
            { Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED) },
            { FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED) },
            { MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED) },
        )
        for (make in candidates) {
            val e = make()
            val ok = runCatching { e.sniff(DefaultExtractorInput(files.readerAt(0), 0, files.length)) }.getOrDefault(false)
            if (ok) return e
            e.release()
        }
        return null
    }

    /**
     * Runs [extractor] over [files], handing every sample (decode order per track,
     * data as one array; H.264/H.265 in Annex-B as media3 delivers it) to [handler].
     * [seekToUs] > 0: jumps there first when the file has a seek map.
     */
    fun read(
        files: FilesInput,
        extractor: Extractor,
        seekToUs: Long,
        cancelled: () -> Boolean,
        handler: Handler,
    ): ReadResult {
        val outputs = ArrayList<SampleCollector>()
        var seekMap: SeekMap? = null
        var mapping: IntArray? = null
        fun map(): IntArray = mapping ?: handler.tracks(outputs.map { it.format }).also { mapping = it }
        val out = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput =
                SampleCollector(outputs.size) { index, timeUs, flags, data ->
                    // Some extractors (fragmented MP4) deliver samples without endTracks first.
                    val target = map().getOrElse(index) { -1 }
                    if (target >= 0) handler.sample(target, timeUs, flags, data)
                }.also { outputs += it }

            override fun endTracks() {
                map()
            }

            override fun seekMap(map: SeekMap) {
                seekMap = map
            }
        }
        try {
            extractor.init(out)
            var input = DefaultExtractorInput(files.readerAt(0), 0, files.length)
            val position = PositionHolder()
            var seeked = seekToUs <= 0
            var reachedEnd = false
            while (true) {
                if (cancelled()) throw InterruptedException("cancelled")
                if (mapping?.none { it >= 0 } == true) return ReadResult(noTracks = true, reachedEnd = false)
                val map = seekMap
                if (!seeked && map != null && mapping != null) {
                    seeked = true
                    if (map.isSeekable) {
                        val point = map.getSeekPoints(seekToUs).first
                        extractor.seek(point.position, seekToUs)
                        outputs.forEach { it.reset() }
                        input = DefaultExtractorInput(files.readerAt(point.position), point.position, files.length)
                        continue
                    }
                }
                if (mapping != null && handler.done()) break
                val r = extractor.read(input, position)
                if (r == Extractor.RESULT_END_OF_INPUT) {
                    reachedEnd = true
                    break
                }
                if (r == Extractor.RESULT_SEEK) {
                    input = DefaultExtractorInput(files.readerAt(position.position), position.position, files.length)
                }
            }
            if (map().none { it >= 0 }) return ReadResult(noTracks = true, reachedEnd = reachedEnd)
            return ReadResult(noTracks = false, reachedEnd = reachedEnd)
        } finally {
            extractor.release()
        }
    }

    /** Collects one track's sample bytes (media3 may deliver a sample in pieces). */
    private class SampleCollector(
        val index: Int,
        val onSample: (index: Int, timeUs: Long, flags: Int, data: ByteArray) -> Unit,
    ) : TrackOutput {
        var format: Format? = null
        private var buf = ByteArray(1 shl 16)
        private var len = 0

        fun reset() {
            len = 0
        }

        private fun ensure(extra: Int) {
            if (len + extra > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + extra))
        }

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            ensure(length)
            val n = input.read(buf, len, length)
            if (n == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw java.io.EOFException()
            }
            len += n
            return n
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            ensure(length)
            data.readBytes(buf, len, length)
            len += length
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val end = len - offset
            val start = end - size
            if (start < 0) throw IOException("sample data missing")
            val data = buf.copyOfRange(start, end)
            // Keep the bytes that already belong to the next sample.
            System.arraycopy(buf, end, buf, 0, offset)
            len = offset
            onSample(index, timeUs, flags, data)
        }
    }
}

/**
 * Several files read as one (HLS: init segment + fragments), or just one; random
 * access by position.
 */
class FilesInput(private val files: List<File>) : Closeable {
    private val starts = LongArray(files.size)
    val length: Long
    private val open = arrayOfNulls<RandomAccessFile>(files.size)

    init {
        var p = 0L
        files.forEachIndexed { i, f ->
            starts[i] = p
            p += f.length()
        }
        length = p
    }

    /** A reader starting at [position]. */
    fun readerAt(position: Long): DataReader = object : DataReader {
        var pos = position
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (pos >= this@FilesInput.length) return C.RESULT_END_OF_INPUT
            var i = starts.indexOfLast { it <= pos }
            while (i < files.size - 1 && starts[i + 1] <= pos) i++ // skip empty files
            val raf = open[i] ?: RandomAccessFile(files[i], "r").also { open[i] = it }
            raf.seek(pos - starts[i])
            val n = raf.read(buffer, offset, length)
            if (n < 0) return C.RESULT_END_OF_INPUT
            pos += n
            return n
        }
    }

    override fun close() {
        open.forEach { runCatching { it?.close() } }
    }
}
