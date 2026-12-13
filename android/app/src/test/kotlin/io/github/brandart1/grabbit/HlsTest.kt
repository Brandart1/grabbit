package io.github.brandart1.grabbit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class HlsTest {
    private fun resource(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("hls/$name")!!.use { it.readBytes() }

    // ---- playlists ----------------------------------------------------------------------------

    private val youtubeLike = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-PLAYLIST-TYPE:VOD
        #EXT-X-TARGETDURATION:8
        #EXTINF:4.8,
        https://rr2---sn-x.googlevideo.com/videoplayback/id/1/playlist/index.m3u8/govp/slices%3D0-1514164/gosq/0/file/seg.ts
        #EXTINF:7.0,
        https://rr2---sn-x.googlevideo.com/videoplayback/id/1/playlist/index.m3u8/govp/slices%3D0-741,1514165-4265192/gosq/1/file/seg.ts
        #EXTINF:6.64,
        seg2.ts
        #EXT-X-ENDLIST
    """.trimIndent()

    @Test
    fun parsesAVodPlaylist() {
        val p = Hls.parsePlaylist(youtubeLike, "https://manifest.example.com/api/a/index.m3u8")
        assertEquals(3, p.segments.size)
        assertEquals(listOf(0L, 4_800_000L, 11_800_000L), p.segments.map { it.startUs })
        assertEquals(18_440_000L, p.durationUs)
        assertEquals("https://manifest.example.com/api/a/seg2.ts", p.segments[2].uri)
        assertTrue(p.segments[1].uri.endsWith("gosq/1/file/seg.ts"))
    }

    @Test
    fun durationsDoNotDrift() {
        // 1000 × 0.1 s must be exactly 100 s (no floating point sum).
        val text = "#EXTM3U\n" + (0 until 1000).joinToString("") { "#EXTINF:0.1,\ns$it.ts\n" } + "#EXT-X-ENDLIST\n"
        assertEquals(100_000_000L, Hls.parsePlaylist(text, "https://h/p.m3u8").durationUs)
    }

    @Test
    fun rejectsWhatItCannotDownload() {
        fun rejects(text: String) {
            try {
                Hls.parsePlaylist(text, "https://h/p.m3u8")
                fail("accepted: $text")
            } catch (e: Hls.Unsupported) {
            }
        }
        rejects("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n")
        rejects("#EXTM3U\n#EXT-X-MAP:URI=\"i.mp4\",BYTERANGE=\"700@0\"\n#EXTINF:6,\na.m4s\n#EXT-X-ENDLIST\n")
        rejects("#EXTM3U\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:6,\na.m4s\n#EXT-X-MAP:URI=\"j.mp4\"\n#EXTINF:6,\nb.m4s\n#EXT-X-ENDLIST\n")
        rejects("#EXTM3U\n#EXT-X-MAP:BYTES=1\n#EXTINF:6,\na.m4s\n#EXT-X-ENDLIST\n")
        rejects("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:6,\na.ts\n#EXT-X-ENDLIST\n")
        rejects("#EXTM3U\n#EXTINF:6,\na.ts\n") // live: no ENDLIST
        rejects("#EXTM3U\n#EXTINF:6,\n#EXT-X-BYTERANGE:100@0\na.ts\n#EXT-X-ENDLIST\n")
        rejects("#EXTM3U\n#EXTINF:6,\na.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:6,\nb.ts\n#EXT-X-ENDLIST\n")
        rejects("<html>")
        // Not rejected: an explicit METHOD=NONE.
        Hls.parsePlaylist("#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:6,\na.ts\n#EXT-X-ENDLIST\n", "https://h/p.m3u8")
    }

    @Test
    fun parsesAnFmp4Playlist() {
        // YouTube's VP9 HLS (628, 2160p): an init segment, then fragments.
        val text = "#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TARGETDURATION:8\n" +
            "#EXT-X-MAP:URI=\"https://rr2.googlevideo.com/videoplayback/itag/628/govp/slices%3D0-22573596/gosq/0?is=1&file=seg.ts\"\n" +
            "#EXTINF:6.84,\nhttps://rr2.googlevideo.com/videoplayback/itag/628/gosq/1/file/seg.ts\n" +
            "#EXTINF:7.007,\nseg2.ts\n#EXT-X-ENDLIST\n"
        val p = Hls.parsePlaylist(text, "https://manifest.example.com/a/index.m3u8")
        assertEquals("https://rr2.googlevideo.com/videoplayback/itag/628/govp/slices%3D0-22573596/gosq/0?is=1&file=seg.ts", p.initUri)
        assertEquals(listOf(0L, 6_840_000L), p.segments.map { it.startUs })
        assertEquals("https://manifest.example.com/a/seg2.ts", p.segments[1].uri)
        assertNull(Hls.parsePlaylist(youtubeLike, "https://h/p.m3u8").initUri)
    }

    @Test
    fun selectsOverlappingSegments() {
        val p = Hls.parsePlaylist(youtubeLike, "https://h/p.m3u8")
        assertEquals(listOf(0), Hls.select(p, 0, 4_800_000).map { it.index })
        assertEquals(listOf(0, 1), Hls.select(p, 4_000_000, 5_000_000).map { it.index })
        assertEquals(listOf(1, 2), Hls.select(p, 4_800_000, 12_000_000).map { it.index })
        assertEquals(listOf(2), Hls.select(p, 15_000_000, 99_000_000).map { it.index })
        assertTrue(Hls.select(p, 20_000_000, 30_000_000).isEmpty())
    }

    @Test
    fun sizeHintFromYoutubeSlices() {
        val p = Hls.parsePlaylist(youtubeLike, "https://h/p.m3u8")
        assertEquals(1514165L, Hls.sizeHint(p.segments[0].uri))
        assertEquals(742L + (4265192 - 1514165 + 1), Hls.sizeHint(p.segments[1].uri))
        assertEquals(0L, Hls.sizeHint(p.segments[2].uri))
        assertEquals(11L, Hls.sizeHint("https://h/x?slices=0-4,10-15"))
        assertEquals(0L, Hls.sizeHint("https://h/slices%3D5-1/x"))
    }

    // ---- clock and offsets --------------------------------------------------------------------

    @Test
    fun timestamps() {
        // PTS 0x699cb (from a YouTube segment) in the PES 5-byte form.
        val v = 0x699cbL
        val b = byteArrayOf(
            (0x21 or ((v shr 29).toInt() and 0x0E)).toByte(),
            (v shr 22).toByte(), ((v shr 14).toInt() or 1).toByte(),
            (v shr 7).toByte(), ((v shl 1).toInt() or 1).toByte(),
        )
        assertEquals(v, Hls.pesTimestamp(b, 0))
        assertEquals(4_806_522L, Hls.ticksToUs(v)) // 432587 / 90 kHz
        assertEquals(1_794_000_000L, Hls.ticksToUs(161_460_000))
        assertEquals(-12L, Hls.ticksToUs(-1)) // floor (-11.1 → -12)
    }

    @Test
    fun nalUnits() {
        val au = byteArrayOf(0, 0, 0, 1, 9, 0x10, 0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 1, 0x65, 7, 7)
        assertEquals(listOf(9, 7, 8, 5), H264.types(au))
        assertTrue(H264.hasIdr(au))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 1, 2), H264.nal(au, 7))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x68, 3), H264.nal(au, 8))
        assertNull(H264.nal(au, 6))
        assertFalse(H264.hasIdr(byteArrayOf(0, 0, 1, 0x41, 1)))
    }

    @Test
    fun demuxesTsSegments() {
        val units = mutableListOf<TsDemuxer.AccessUnit>()
        TsDemuxer.demux(resource("v0.ts")) { units += it }
        assertEquals(50, units.size)
        assertTrue(units[0].keyframe)
        assertEquals(129_600L, units[0].pts) // ffmpeg's TS start: 1.44 s
        assertEquals(126_000L, units[0].dts)
        assertEquals(2, units.count { it.keyframe }) // GOP of 25 frames
        // Decode order: DTS rises by one frame (3600 ticks at 25 fps).
        assertTrue(units.zipWithNext().all { (a, b) -> b.dts - a.dts == 3600L })
        assertTrue(H264.nal(units[0].data, 7) != null)
    }

    /**
     * Regression (alpha.5 "Best" sections slower than "Max"): Best's HLS video is MPEG-TS,
     * and the demuxer took a fresh 64 KB buffer per frame plus copies, ~12× the input
     * in allocations (real 1080p60 segments: 380 MB for 31 MB), mostly arrays big
     * enough for Android's large-object space. Now one buffer is reused: the allocations
     * stay near one copy of the frames. (JVM allocation counter; skipped without it.)
     */
    @Test
    fun demuxDoesNotAllocateABufferPerFrame() {
        val allocated: () -> Long = runCatching {
            val mx = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
            val m = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            val id = Thread.currentThread().id
            m.invoke(mx, id) as Long
            ({ m.invoke(mx, id) as Long })
        }.getOrNull() ?: return org.junit.Assume.assumeTrue(false)
        val ts = resource("v0.ts")
        var frames = 0
        repeat(3) { TsDemuxer.demux(ts) { frames++ } } // warm up
        frames = 0
        val before = allocated()
        repeat(20) { TsDemuxer.demux(ts) { frames++ } }
        val perFrame = (allocated() - before) / frames
        val bytesPerFrame = ts.size / 50
        // Before: > 64 KB per frame for frames of ~300 bytes. Now: the frame's copy, the
        // access unit and one reused buffer per segment (256 KB / 50 frames).
        assertTrue("allocated $perFrame bytes per frame of ~$bytesPerFrame", perFrame < 16 * 1024)
        assertEquals(50 * 20, frames)
    }

    @Test
    fun idrDetectionStopsAtTheFirstSlice() {
        // AUD, SEI, then a non-IDR slice whose data happens to contain "00 00 01 65".
        val p = byteArrayOf(0, 0, 0, 1, 9, 0x30, 0, 0, 1, 6, 5, 1, 0, 0, 0, 1, 0x41, 9, 0, 0, 3, 0, 0, 1, 0x65)
        assertFalse(H264.hasIdr(p))
        assertTrue(H264.hasIdr(byteArrayOf(0, 0, 0, 1, 9, 0x10, 0, 0, 1, 6, 5, 0, 0, 1, 0x65, 1)))
        assertFalse(H264.hasIdr(byteArrayOf(0, 0, 1)))
    }

    @Test
    fun refusesNonTs() {
        try {
            TsDemuxer.demux(ByteArray(188 * 2)) {}
            fail()
        } catch (e: Hls.Unsupported) {
        }
    }

    // ---- packed audio -------------------------------------------------------------------------

    /** An ID3v2.4 tag with Apple's PRIV timestamp, as in HLS packed audio. */
    private fun id3(ticks: Long): ByteArray {
        val owner = "com.apple.streaming.transportStreamTimestamp".toByteArray(Charsets.ISO_8859_1)
        val frame = ByteArrayOutputStream().apply {
            write(owner)
            write(0)
            for (k in 7 downTo 0) write((ticks shr (8 * k)).toInt() and 0xFF)
        }.toByteArray()
        fun syncsafe(n: Int) = byteArrayOf((n shr 21 and 0x7F).toByte(), (n shr 14 and 0x7F).toByte(), (n shr 7 and 0x7F).toByte(), (n and 0x7F).toByte())
        val body = "PRIV".toByteArray() + syncsafe(frame.size) + byteArrayOf(0, 0) + frame
        return "ID3".toByteArray() + byteArrayOf(4, 0, 0) + syncsafe(body.size) + body
    }

    /** Splits the fixture's ADTS stream into packed-audio segments of [perSegment] frames. */
    private fun packedSegments(firstTicks: Long, perSegment: Int): List<ByteArray> {
        val all = Adts.parse(resource("a.aac"))
        val raw = resource("a.aac")
        val rate = all.config.sampleRate
        return all.frames.chunked(perSegment).mapIndexed { k, frames ->
            val ticks = firstTicks + k.toLong() * perSegment * 1024 * 90_000 / rate
            val headerStart = { f: Adts.Frame -> f.payload - 7 }
            id3(ticks) + raw.copyOfRange(headerStart(frames.first()), frames.last().end)
        }
    }

    @Test
    fun parsesPackedAudio() {
        val whole = Adts.parse(resource("a.aac"))
        assertNull(whole.timestampTicks)
        assertEquals(Adts.Config(2, 4, 1), whole.config) // AAC LC, 44.1 kHz, mono
        assertArrayEquals(byteArrayOf(0x12, 0x08), whole.config.audioSpecificConfig())
        val segs = packedSegments(127_800, 100)
        val first = Adts.parse(segs[0])
        assertEquals(127_800L, first.timestampTicks)
        assertEquals(100, first.frames.size)
        assertEquals(whole.frames.size - 100, Adts.parse(segs[1]).frames.size)
    }

    @Test
    fun refusesBrokenAudio() {
        try {
            Adts.parse(id3(0) + byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
            fail()
        } catch (e: Hls.Unsupported) {
        }
    }

    // ---- assembling ---------------------------------------------------------------------------

    @Test
    fun assemblesTheSectionFromVideoAndAudio() {
        val dir = Files.createTempDirectory("hls").toFile()
        try {
            val v = listOf("v0.ts", "v1.ts").map { n -> File(dir, n).apply { writeBytes(resource(n)) } }
            // Video time: first keyframe DTS 1.4 s, 25 fps, 100 frames, keyframes every 1 s.
            // Audio starting 20 ms later: 126000 + 1800 ticks.
            val a = packedSegments(127_800, 100).mapIndexed { i, b -> File(dir, "a$i.aac").apply { writeBytes(b) } }
            val out = File(dir, "out.mp4")
            var lastPct = -1
            val r = HlsAssembler.assembleSection(HlsAssembler.Video.Ts(v), a, out, ClipRange(2_620, 4_000), { false }) {
                assertTrue(it >= lastPct)
                lastPct = it
            }
            assertEquals(100, lastPct)
            assertTrue(r.report.covers(2_620_000, inputEnded = false))
            assertEquals("video/avc", r.videoCodec)

            // What media3 (ExoPlayer) reads: the keyframe at 2.4 s is 220 ms before the start.
            val tracks = Mp4Probe.read(out)
            val video = tracks.single { it.mime == "video/avc" }
            val audio = tracks.single { it.mime == "audio/mp4a-latm" }
            assertEquals(-220_000L, video.times.first())
            assertTrue(video.keys.first())
            val shown = video.times.filter { it >= 0 }.sorted()
            assertEquals((0 until 34).map { 20_000L + it * 40_000L }, shown) // 2.64 … 3.96 s
            assertEquals(0.0, audio.times.first().toDouble(), 1.0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aSectionBeforeTheSegmentsIsNotCovered() {
        val dir = Files.createTempDirectory("hls").toFile()
        try {
            val v = listOf("v0.ts", "v1.ts").map { n -> File(dir, n).apply { writeBytes(resource(n)) } }
            val a = packedSegments(127_800, 100).mapIndexed { i, b -> File(dir, "a$i.aac").apply { writeBytes(b) } }
            val out = File(dir, "out.mp4")
            val r = HlsAssembler.assembleSection(HlsAssembler.Video.Ts(v), a, out, ClipRange(1_300, 2_000), { false })
            assertFalse(r.report.covers(1_300_000, inputEnded = false))
            // Past the end of the segments: covered only if the playlist ends there.
            val r2 = HlsAssembler.assembleSection(HlsAssembler.Video.Ts(v), a, out, ClipRange(5_000, 6_000), { false })
            assertFalse(r2.report.covers(5_000_000, inputEnded = false))
            assertTrue(r2.report.covers(5_000_000, inputEnded = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun assemblesAudioOnly() {
        val dir = Files.createTempDirectory("hls").toFile()
        try {
            // Audio from video time 10 s.
            val a = packedSegments(900_000, 50).mapIndexed { i, b -> File(dir, "a$i.aac").apply { writeBytes(b) } }
            val out = File(dir, "out.m4a")
            val r = HlsAssembler.assembleSection(null, a, out, ClipRange(10_500, 11_000), { false })
            assertEquals(0, r.videoFrames)
            assertTrue(r.report.covers(10_500_000, inputEnded = false))
            val t = Mp4Probe.read(out).single()
            assertEquals("audio/mp4a-latm", t.mime)
            assertEquals(0.0, t.times.first().toDouble(), 1.0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun assemblyStopsOnCancel() {
        val dir = Files.createTempDirectory("hls").toFile()
        try {
            val v = listOf(File(dir, "v0.ts").apply { writeBytes(resource("v0.ts")) })
            val out = File(dir, "out.mp4")
            try {
                HlsAssembler.assembleSection(HlsAssembler.Video.Ts(v), emptyList(), out, ClipRange(1_500, 2_000), { true })
                fail()
            } catch (e: InterruptedException) {
            }
            assertFalse(out.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun assemblyRefusesAGap() {
        val dir = Files.createTempDirectory("hls").toFile()
        try {
            // v1 twice: the second copy goes back in time.
            val v = listOf("v0.ts", "v1.ts").map { n -> File(dir, n).apply { writeBytes(resource(n)) } } +
                File(dir, "v1b.ts").apply { writeBytes(resource("v1.ts")) }
            try {
                HlsAssembler.assembleSection(HlsAssembler.Video.Ts(v), emptyList(), File(dir, "out.mp4"), ClipRange(1_500, 6_000), { false })
                fail()
            } catch (e: HlsAssembler.AssembleException) {
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
