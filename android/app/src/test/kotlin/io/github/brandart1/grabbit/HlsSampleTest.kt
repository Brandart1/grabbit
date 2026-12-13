package io.github.brandart1.grabbit

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Manual check on real segments (not run in CI): set GRABBIT_HLS_SAMPLE to a folder
 * with `v/` (TS video segments, or fMP4 fragments plus `init.mp4` in the folder) and
 * `a/` (packed audio segments), named so they sort in playlist order, and
 * GRABBIT_HLS_RANGE to the section (video time, ms, e.g. "1800000-2100000"). Writes
 * `<folder>/assembled.mp4` and prints the result, for comparing with ffprobe/ffmpeg.
 */
class HlsSampleTest {
    @Test
    fun assembleRealSegments() {
        val dir = System.getenv("GRABBIT_HLS_SAMPLE")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        val v = File(dir, "v").listFiles()?.sortedBy { it.name } ?: emptyList()
        val a = File(dir, "a").listFiles()?.sortedBy { it.name } ?: emptyList()
        val out = File(dir, System.getenv("GRABBIT_HLS_OUT") ?: "assembled.mp4")
        val t0 = System.nanoTime()
        val (from, to) = (System.getenv("GRABBIT_HLS_RANGE") ?: "0-36000000").split('-').map { it.toLong() }
        val init = File(dir, "init.mp4").takeIf { it.isFile }
        val video = if (init != null) HlsAssembler.Video.Fmp4(init, v) else HlsAssembler.Video.Ts(v)
        val r = HlsAssembler.assembleSection(video, a, out, ClipRange(from, to), { false })
        println("RESULT codec=${r.videoCodec} frames=${r.videoFrames}/${r.audioFrames} " +
            r.report.tracks.joinToString { "video=${it.video} start=${it.startUs} sawEnd=${it.sawEnd}" } + " in ${(System.nanoTime() - t0) / 1_000_000} ms, ${out.length()} bytes")
        for (t in Mp4Probe.read(out, maxSamples = 400)) {
            val sorted = t.times.sorted()
            println("MP4EXTRACTOR ${t.mime} first=${sorted.take(3)} frame150=${sorted.getOrNull(150)} keys=${t.keys.count { it }}")
        }
    }
}
