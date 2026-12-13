package io.github.brandart1.grabbit

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Manual check on real segments (not run in CI): set GRABBIT_HLS_SAMPLE to a folder
 * with `v/` (TS video segments) and `a/` (packed audio segments), named so they sort
 * in playlist order. Writes `<folder>/assembled.mp4` and prints the timing result,
 * for comparing with ffprobe/ffmpeg against a direct download.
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
        val r = HlsAssembler.assemble(v, a, out) { false }
        println("RESULT $r in ${(System.nanoTime() - t0) / 1_000_000} ms, ${out.length()} bytes")
        for (t in Mp4Probe.read(out, maxSamples = 400)) {
            val sorted = t.times.sorted()
            println("MP4EXTRACTOR ${t.mime} first=${sorted.take(3)} frame150=${sorted.getOrNull(150)} keys=${t.keys.count { it }}")
        }
    }
}
