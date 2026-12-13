package io.github.brandart1.grabbit

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import java.io.File
import java.io.RandomAccessFile

/**
 * Test helper: reads an MP4 with media3's Mp4Extractor (what the Clipper's
 * Transformer uses) and returns per track the MIME type and sample times (µs) plus
 * key flags, in the order the extractor delivers them.
 */
@OptIn(UnstableApi::class)
object Mp4Probe {
    class Track(var mime: String? = null, val times: MutableList<Long> = mutableListOf(), val keys: MutableList<Boolean> = mutableListOf())

    fun read(file: File, maxSamples: Int = Int.MAX_VALUE): List<Track> {
        val tracks = mutableListOf<Track>()
        val output = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val t = Track()
                tracks += t
                return object : TrackOutput {
                    override fun format(format: Format) { t.mime = format.sampleMimeType }
                    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                        val buf = ByteArray(length)
                        return input.read(buf, 0, length)
                    }
                    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length) }
                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                        if (t.times.size < maxSamples) {
                            t.times += timeUs
                            t.keys += flags and C.BUFFER_FLAG_KEY_FRAME != 0
                        }
                    }
                }
            }
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }
        RandomAccessFile(file, "r").use { raf ->
            val reader = object : DataReader {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (length == 0) return 0
                    val n = raf.read(buffer, offset, length)
                    return if (n < 0) C.RESULT_END_OF_INPUT else n
                }
            }
            val extractor: Extractor = Mp4Extractor(androidx.media3.extractor.text.SubtitleParser.Factory.UNSUPPORTED)
            extractor.init(output)
            var input = DefaultExtractorInput(reader, 0, raf.length())
            val position = PositionHolder()
            while (true) {
                val r = extractor.read(input, position)
                if (r == Extractor.RESULT_END_OF_INPUT) break
                if (r == Extractor.RESULT_SEEK) {
                    raf.seek(position.position)
                    input = DefaultExtractorInput(reader, position.position, raf.length())
                }
                if (tracks.isNotEmpty() && tracks.all { it.times.size >= maxSamples }) break
            }
            extractor.release()
        }
        return tracks
    }
}
