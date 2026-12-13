package io.github.brandart1.grabbit

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CopyCutTest {
    private val key = C.BUFFER_FLAG_KEY_FRAME

    private fun s(ms: Long, k: Boolean = false) = CutSample(ms * 1000, if (k) key else 0, ByteArray(1))

    private fun VideoTrim.feed(vararg samples: CutSample): List<Long> {
        val out = ArrayList<Long>()
        for (x in samples) {
            out += offer(x).map { it.timeUs / 1000 }
            if (done) break
        }
        out += finish().map { it.timeUs / 1000 }
        return out
    }

    // ---- video sample range -------------------------------------------------------------------

    @Test
    fun videoStartsAtTheLastKeyframeBeforeTheStart() {
        // 10 fps, keyframes every 1 s, no reordering; section 1.25–2.25 s.
        val t = VideoTrim(1_250_000, 2_250_000)
        val frames = (0L until 40).map { s(it * 100, it % 10 == 0L) }.toTypedArray()
        val kept = t.feed(*frames)
        assertEquals((10L..22).map { it * 100 }, kept)
        assertEquals(1_000_000L, t.keyUs)
        assertTrue(t.sawEnd)
    }

    @Test
    fun keyframeExactlyAtTheStartIsUsed() {
        val t = VideoTrim(1_000_000, 1_500_000)
        val kept = t.feed(*(0L until 30).map { s(it * 100, it % 10 == 0L) }.toTypedArray())
        assertEquals(listOf(1000L, 1100, 1200, 1300, 1400), kept)
    }

    @Test
    fun bFramesBeforeTheEndKeepTheirLaterReference() {
        // Decode order I0 P300 B100 B200 P600 B400 B500 I900 ... (display 0..), end at 250 ms:
        // P300 shows after the end but B100/B200 need it; B400/B500 and P600 are not needed.
        val t = VideoTrim(0, 250_000)
        val kept = t.feed(s(0, true), s(300), s(100), s(200), s(600), s(400), s(500), s(900, true), s(700))
        assertEquals(listOf(0L, 300, 100, 200), kept)
    }

    @Test
    fun endOnAReferenceFrameDropsTheTail() {
        val t = VideoTrim(0, 350_000)
        val kept = t.feed(s(0, true), s(300), s(100), s(200), s(600), s(400), s(500), s(900, true))
        assertEquals(listOf(0L, 300, 100, 200), kept)
    }

    @Test
    fun openGopLeadingFramesOfTheFirstKeyframeAreDropped() {
        // Keyframe at 1000 decoded before B-frames showing at 900/950 that need the GOP before.
        val t = VideoTrim(1_000_000, 2_000_000)
        val kept = t.feed(s(1000, true), s(900), s(950), s(1100), s(1050), s(2100), s(2000, true))
        assertEquals(listOf(1000L, 1100, 1050), kept)
    }

    @Test
    fun sectionInsideOneGopIsWrittenAtTheEndOfInput() {
        val t = VideoTrim(200_000, 400_000)
        val kept = t.feed(s(0, true), s(100), s(200), s(300))
        assertEquals(listOf(0L, 100, 200, 300), kept)
        assertFalse(t.sawEnd)
    }

    @Test
    fun noKeyframeBeforeTheStartStartsAtTheFirstOne() {
        val t = VideoTrim(0, 1_000_000)
        val kept = t.feed(s(10), s(40, true), s(80), s(1200, true))
        assertEquals(listOf(40L, 80), kept)
        assertEquals(40_000L, t.keyUs)
    }

    // ---- audio --------------------------------------------------------------------------------

    @Test
    fun audioKeepsAShortPrerollAndEndsBeforeTheEnd() {
        // AAC at 48 kHz: 21.333 ms frames.
        val frames = (0 until 200).map { CutSample(it * 64_000L / 3, key, ByteArray(1)) }
        val t = AudioTrim(1_000_000, 2_000_000)
        val kept = ArrayList<Long>()
        for (f in frames) {
            kept += t.offer(f).map { it.timeUs }
            if (t.done) break
        }
        kept += t.finish().map { it.timeUs }
        // Frame 46 (981.3 ms) holds the start; preroll back to > 950 ms - 1 frame.
        assertEquals(44 * 64_000L / 3, kept.first())
        assertTrue(kept.first() > 1_000_000 - AudioTrim.PREROLL_US - 21_334)
        assertEquals(93 * 64_000L / 3, kept.last()) // 1984 ms; 2005.3 ms is past the end
        assertTrue(t.sawEnd)
        assertEquals(kept.first(), t.firstUs)
    }

    @Test
    fun audioStartingAfterTheStartKeepsItsFirstFrame() {
        val t = AudioTrim(0, 100_000)
        assertEquals(listOf(5_000L), t.offer(CutSample(5_000, key, ByteArray(1))).map { it.timeUs })
        assertEquals(5_000L, t.firstUs)
    }

    // ---- whole files (ffmpeg-made fixtures, read back with media3's Mp4Extractor) ---------------

    private fun fixture(name: String): File {
        val f = Files.createTempFile("cut", "-$name").toFile()
        javaClass.classLoader!!.getResourceAsStream("cut/$name")!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        f.deleteOnExit()
        return f
    }

    private fun elst(file: File): List<Pair<Long, Long>> {
        val b = file.readBytes()
        val out = ArrayList<Pair<Long, Long>>()
        var i = 0
        while (true) {
            i = String(b, Charsets.ISO_8859_1).indexOf("elst", i)
            if (i < 0) break
            val v = b[i + 4].toInt()
            val n = java.nio.ByteBuffer.wrap(b, i + 8, 4).int
            var p = i + 12
            repeat(n) {
                val bb = java.nio.ByteBuffer.wrap(b, p, 20)
                out += if (v == 1) bb.long to bb.long.also { p += 20 } else bb.int.toLong() to bb.int.toLong().also { p += 12 }
            }
            i += 4
        }
        return out
    }

    private fun mvhdDurationUs(file: File): Long {
        val b = file.readBytes()
        val i = String(b, Charsets.ISO_8859_1).indexOf("mvhd")
        val bb = java.nio.ByteBuffer.wrap(b, i + 4, 32)
        val v = bb.get().toInt()
        bb.position(bb.position() + 3 + if (v == 1) 16 else 8)
        val scale = bb.int.toLong()
        val d = if (v == 1) bb.long else bb.int.toLong()
        return d * 1_000_000 / scale
    }

    @Test
    fun cutsAnH264FileWithBFramesExactly() {
        // 8 s, 25 fps, keyframe every 1 s, 3 B-frames, AAC 48 kHz.
        val src = fixture("h264-bframes.mp4")
        val out = Files.createTempFile("cut", ".mp4").toFile()
        val report = CopyCutter.cut(src, out, ClipRange(2_320, 5_640), audioOnly = false, { false }) {}
        assertTrue(report.covers(2_320_000, inputEnded = true))
        val tracks = Mp4Probe.read(out)
        val video = tracks.single { it.mime == "video/avc" }
        val audio = tracks.single { it.mime == "audio/mp4a-latm" }
        // media3 starts at the keyframe (2.0 s → −320 ms), the frame at the start is at 0.
        assertEquals(-320_000L, video.times.first())
        assertTrue(video.keys.first())
        assertTrue(0L in video.times)
        // Frames shown in the section: 2.32 … 5.60 s = 83 frames from 0 to 3.28 s.
        val shown = video.times.filter { it >= 0 && it < 3_320_000 }.sorted()
        assertEquals(83, shown.size)
        assertEquals(3_280_000L, shown.last())
        // The AAC preroll is trimmed sample-exactly (gapless), so audio starts at 0.
        assertEquals(0L, audio.times.first())
        assertEquals(3_320_000L, mvhdDurationUs(out))
        // Both edits present exactly the section (movie timescale 10000).
        assertTrue(elst(out).isNotEmpty())
        elst(out).forEach { (duration, _) -> assertEquals(33_200L, duration) }
        out.delete()
    }

    @Test
    fun cutsAudioOnlyToM4a() {
        val src = fixture("h264-bframes.mp4")
        val out = Files.createTempFile("cut", ".m4a").toFile()
        CopyCutter.cut(src, out, ClipRange(1_000, 3_000), audioOnly = true, { false }) {}
        val tracks = Mp4Probe.read(out)
        assertEquals(listOf("audio/mp4a-latm"), tracks.map { it.mime })
        assertEquals(2_000_000L, mvhdDurationUs(out))
        out.delete()
    }

    @Test
    fun refusesWhatItCannotRead() {
        val src = Files.createTempFile("cut", ".mp3").toFile()
        src.writeBytes(ByteArray(4096) { 0x11 })
        val out = Files.createTempFile("cut", ".mp4").toFile()
        try {
            CopyCutter.cut(src, out, ClipRange(0, 1_000), audioOnly = false, { false }) {}
            throw AssertionError("accepted garbage")
        } catch (e: SectionWriter.Unsupported) {
        }
        assertFalse(out.exists())
        src.delete()
    }

    @Test
    fun durationPatchOnlyShortens() {
        val src = fixture("h264-bframes.mp4")
        val copy = Files.createTempFile("cut", ".mp4").toFile()
        src.copyTo(copy, overwrite = true)
        Mp4Durations.limit(copy, 60_000_000) // longer than the file: nothing changes
        assertEquals(mvhdDurationUs(src), mvhdDurationUs(copy))
        Mp4Durations.limit(copy, 1_500_000)
        assertEquals(1_500_000L, mvhdDurationUs(copy))
        copy.delete()
    }

    /**
     * Manual check against real files: GRABBIT_CUT_IN=<file> GRABBIT_CUT_OUT=<file>
     * GRABBIT_CUT_RANGE=<startMs>-<endMs> [GRABBIT_CUT_AUDIO=1].
     */
    @Test
    fun manualCut() {
        val input = System.getenv("GRABBIT_CUT_IN")
        assumeTrue(input != null)
        val (a, b) = System.getenv("GRABBIT_CUT_RANGE")!!.split('-').map { it.toLong() }
        val out = File(System.getenv("GRABBIT_CUT_OUT")!!)
        val t = System.nanoTime()
        val r = CopyCutter.cut(File(input!!), out, ClipRange(a, b), System.getenv("GRABBIT_CUT_AUDIO") == "1", { false }) {}
        println("GRABBIT_CUT ms=${(System.nanoTime() - t) / 1_000_000} bytes=${out.length()} " +
            r.tracks.joinToString { "video=${it.video} start=${it.startUs} samples=${it.samples} sawEnd=${it.sawEnd}" })
        // What media3 (ExoPlayer, Transformer) sees: first sample times and the frames around 0.
        for (track in Mp4Probe.read(out, maxSamples = 400)) {
            println("GRABBIT_CUT media3 ${track.mime} first=${track.times.first()} key=${track.keys.first()} " +
                "aroundZero=${track.times.sorted().filter { it > -100_000 && it < 100_000 }}")
        }
    }
}
