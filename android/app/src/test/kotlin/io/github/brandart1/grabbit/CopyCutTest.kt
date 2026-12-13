package io.github.brandart1.grabbit

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun keyframeAtTheStartStillGetsAnEditList() {
        // 2.0 s is a keyframe: no negative times, so the muxer writes no edit list; one is
        // added so the B-frame reference kept past the end stays hidden.
        val src = fixture("h264-bframes.mp4")
        val out = Files.createTempFile("cut", ".mp4").toFile()
        CopyCutter.cut(src, out, ClipRange(2_000, 4_100), audioOnly = false, { false }) {}
        val edits = elst(out)
        assertEquals(2, edits.size)
        edits.forEach { (duration, _) -> assertEquals(21_000L, duration) }
        assertEquals(0L, edits.first().second) // video: media_time 0
        assertEquals(2_100_000L, mvhdDurationUs(out))
        val video = Mp4Probe.read(out).single { it.mime == "video/avc" }
        assertEquals(0L, video.times.first())
        // media3 shows exactly the frames 2.00 … 4.08 s.
        assertEquals((0 until 53).map { it * 40_000L }, video.times.filter { it < 2_100_000 }.sorted())
        out.delete()
    }

    @Test
    fun cutsWebmToMp4WithoutReencoding() {
        // VP9 + Opus (what a WebM full download has) are copied into MP4.
        val src = fixture("vp9-opus.webm")
        val out = Files.createTempFile("cut", ".mp4").toFile()
        val report = CopyCutter.cut(src, out, ClipRange(1_100, 3_000), audioOnly = false, { false }) {}
        assertTrue(report.covers(1_100_000, inputEnded = true))
        val tracks = Mp4Probe.read(out)
        val video = tracks.single { it.mime == "video/x-vnd.on2.vp9" }
        assertEquals(-100_000L, video.times.first()) // keyframe at 1.0 s
        assertTrue(tracks.any { it.mime == "audio/opus" })
        // dOps: version 0, big-endian input sample rate 48000.
        val b = out.readBytes()
        val i = String(b, Charsets.ISO_8859_1).indexOf("dOps")
        assertEquals(0, b[i + 4].toInt())
        assertEquals(48_000, java.nio.ByteBuffer.wrap(b, i + 8, 4).int)
        assertTrue(String(b, Charsets.ISO_8859_1).contains("vpcC"))
        assertEquals(1_900_000L, mvhdDurationUs(out))
        out.delete()
    }

    @Test
    fun vp9ConfigFromAKeyframe() {
        // Profile 0 keyframe header: marker 10, profile 00, show_existing 0, keyframe 0,
        // show 1, error_res 0, sync 0x498342, color space 2 (BT.709), range 0.
        val header = byteArrayOf(0x82.toByte(), 0x49, 0x83.toByte(), 0x42, 0x00)
        val cp = Vp9Config.codecPrivate(header, 3840, 2160, 60f)!!
        assertEquals(listOf(1, 1, 0, 2, 1, 51, 3, 1, 8, 4, 1, 1), cp.map { it.toInt() })
        assertNull(Vp9Config.codecPrivate(byteArrayOf(0x86.toByte(), 0, 0, 0, 0), 640, 360, 30f)) // inter frame
        assertEquals(40, Vp9Config.level(1920, 1080, 30f))
        assertEquals(41, Vp9Config.level(1920, 1080, 60f))
        assertEquals(31, Vp9Config.level(1280, 720, 30f))
    }

    @Test
    fun opusHeadBecomesABigEndianDops() {
        val head = byteArrayOf(
            'O'.code.toByte(), 'p'.code.toByte(), 'u'.code.toByte(), 's'.code.toByte(),
            'H'.code.toByte(), 'e'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(),
            1, 2, 0x38, 0x01, 0x80.toByte(), 0xBB.toByte(), 0, 0, 0, 0, 0,
        )
        val d = OpusConfig.forMuxer(head)!!
        assertEquals(listOf(0, 2, 0x01, 0x38, 0, 0, 0xBB, 0x80, 0, 0, 0), d.drop(8).map { it.toInt() and 0xFF })
        assertNull(OpusConfig.forMuxer(ByteArray(19)))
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
    /** Manual: GRABBIT_PROBE=<mp4> prints what media3's Mp4Extractor reads (first times, frames around 0). */
    @Test
    fun manualProbe() {
        val file = System.getenv("GRABBIT_PROBE")
        assumeTrue(file != null)
        for (track in Mp4Probe.read(File(file!!), maxSamples = 600)) {
            println("GRABBIT_PROBE media3 ${track.mime} first=${track.times.first()} key=${track.keys.first()} " +
                "aroundZero=${track.times.sorted().filter { it > -60_000 && it < 60_000 }}")
        }
    }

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
