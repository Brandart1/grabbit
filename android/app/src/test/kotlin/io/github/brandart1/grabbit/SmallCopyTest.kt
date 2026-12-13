package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SmallCopyTest {
    private val target = SmallCopy.DEFAULT_TARGET_BYTES

    private fun src(
        minutes: Double, w: Int = 1920, h: Int = 1080, videoMbps: Double = 10.0,
        bytes: Long = 500_000_000, h264: Boolean = false,
    ) = SmallCopy.Source((minutes * 60_000).toLong(), w, h, (videoMbps * 1e6).toLong(), bytes, h264)

    @Test
    fun shortVideoKeeps1080pAtTheTierCap() {
        val p = SmallCopy.plan(src(1.0))
        assertTrue(p.reencode)
        assertEquals(1080, p.shortSide)
        assertEquals(8_000_000, p.videoBps)
        assertEquals(128_000, p.audioBps)
        assertTrue(p.fits)
        // 8.128 Mbps × 60 s / 8 / 0.95 ≈ 64 MB
        assertEquals(64_168_421L, p.estimatedBytes)
    }

    @Test
    fun budgetPicksTheResolution() {
        // 100 MB × 0.95 over 2 min ≈ 6.33 Mbps total → 1080p
        assertEquals(1080, SmallCopy.plan(src(2.0)).shortSide)
        // 5 min ≈ 2.53 Mbps → 720p at the budget
        val five = SmallCopy.plan(src(5.0))
        assertEquals(720, five.shortSide)
        assertEquals(2_405_333, five.videoBps)
        assertTrue(five.fits)
        // 12 min ≈ 1.06 Mbps → 480p
        assertEquals(480, SmallCopy.plan(src(12.0)).shortSide)
        // 30 min ≈ 0.42 Mbps → 360p, audio 96k
        val long = SmallCopy.plan(src(30.0))
        assertEquals(360, long.shortSide)
        assertEquals(96_000, long.audioBps)
        assertTrue(long.fits)
    }

    @Test
    fun copyIsNeverLargerThanTheTarget() {
        for (minutes in listOf(0.2, 0.5, 1.0, 3.0, 7.0, 15.0, 45.0, 90.0)) {
            val p = SmallCopy.plan(src(minutes))
            if (p.fits) assertTrue("$minutes min", p.estimatedBytes <= target)
        }
    }

    @Test
    fun veryLongVideosDoNotFitButStillGetTheFloor() {
        // 4 h: even 250 kbps + 96 kbps is ~520 MB.
        val p = SmallCopy.plan(src(240.0))
        assertEquals(SmallCopy.MIN_VIDEO_BPS, p.videoBps)
        assertFalse(p.fits)
    }

    @Test
    fun neverUpscalesNorExceedsTheSourceBitrate() {
        // A 540×960 TikTok at 1.2 Mbps, 1 minute: stays 540p, 1.2 Mbps.
        val p = SmallCopy.plan(src(1.0, 540, 960, 1.2, h264 = false))
        assertEquals(540, p.shortSide)
        assertEquals(1_200_000, p.videoBps)
        // Odd sizes become even.
        assertEquals(718, SmallCopy.plan(src(1.0, 719, 1280, 3.0)).shortSide)
        // 4K portrait: the short side is the width.
        assertEquals(1080, SmallCopy.plan(src(1.0, 2160, 3840, 40.0)).shortSide)
    }

    @Test
    fun anOriginalThatFitsIsSharedAsIs() {
        val p = SmallCopy.plan(src(1.0, 720, 1280, 2.0, bytes = 20_000_000, h264 = true))
        assertFalse(p.reencode)
        assertEquals(20_000_000L, p.estimatedBytes)
        // Too big, not H.264, or above 1080p: re-encoded.
        assertTrue(SmallCopy.plan(src(1.0, 720, 1280, 2.0, bytes = 120_000_000, h264 = true)).reencode)
        assertTrue(SmallCopy.plan(src(1.0, 720, 1280, 2.0, bytes = 20_000_000, h264 = false)).reencode)
        assertTrue(SmallCopy.plan(src(1.0, 2160, 3840, 2.0, bytes = 20_000_000, h264 = true)).reencode)
    }

    @Test
    fun unknownLengthGetsASafeMiddle() {
        val p = SmallCopy.plan(SmallCopy.Source(0, 1920, 1080, 0, 0, false))
        assertEquals(720, p.shortSide)
        assertEquals(4_000_000, p.videoBps)
    }

    @Test
    fun otherTargets() {
        // A 16 MB target (old WhatsApp video limit) for 1 minute: ~2 Mbps → 720p.
        val p = SmallCopy.plan(src(1.0), 16_000_000)
        assertEquals(720, p.shortSide)
        assertTrue(p.estimatedBytes <= 16_000_000)
    }

    @Test
    fun cacheNextToTheOriginal() {
        val dir = Files.createTempDirectory("small").toFile()
        try {
            val original = File(dir, "Title_abc.mp4").apply { writeText("x") }
            val copy = SmallCopy.outputFor(original)
            assertEquals("Title_abc_small.mp4", copy.name)
            assertEquals(dir, copy.parentFile)
            assertFalse(SmallCopy.isCached(original, copy))
            copy.writeText("y")
            copy.setLastModified(original.lastModified() + 1000)
            assertTrue(SmallCopy.isCached(original, copy))
            copy.setLastModified(original.lastModified() - 10_000)
            assertFalse(SmallCopy.isCached(original, copy))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- re-download instead of re-encode ----------------------------------------------

    /** A made-up YouTube-like info JSON: DASH H.264 (exact sizes), VP9, HLS H.264, AAC audio. */
    private fun info(durationSec: Int): String {
        val d = durationSec.toDouble()
        fun dash(id: String, h: Int, kbps: Int, codec: String = "avc1.4d401f") =
            """{"format_id":"$id","vcodec":"$codec","acodec":"none","width":${h * 16 / 9},"height":$h,"tbr":$kbps,"filesize":${(kbps * 125 * d).toLong()},"protocol":"https"}"""
        fun hls(id: String, h: Int, kbps: Int) =
            """{"format_id":"$id","vcodec":"avc1.4d401f","acodec":"none","width":${h * 16 / 9},"height":$h,"tbr":$kbps,"protocol":"m3u8_native"}"""
        val formats = listOf(
            """{"format_id":"sb0","vcodec":"none","acodec":"none","protocol":"mhtml"}""",
            """{"format_id":"139","vcodec":"none","acodec":"mp4a.40.5","tbr":48,"filesize":${(48 * 125 * d).toLong()},"protocol":"https"}""",
            """{"format_id":"140","vcodec":"none","acodec":"mp4a.40.2","tbr":129,"filesize":${(129 * 125 * d).toLong()},"protocol":"https"}""",
            """{"format_id":"251","vcodec":"none","acodec":"opus","tbr":140,"protocol":"https"}""",
            """{"format_id":"233","vcodec":"none","acodec":"mp4a.40.5","tbr":48,"protocol":"m3u8_native"}""",
            """{"format_id":"234","vcodec":"none","acodec":"mp4a.40.2","tbr":128,"protocol":"m3u8_native"}""",
            dash("160", 144, 80), dash("134", 360, 300), dash("135", 480, 600),
            dash("136", 720, 1200), dash("137", 1080, 2500), dash("313", 2160, 18000, "vp09.00.51.08"),
            dash("616", 1080, 5000, "vp09.00.40.08"),
            hls("230", 360, 700), hls("231", 480, 1100), hls("232", 720, 2000), hls("270", 1080, 4500),
            """{"format_id":"18","vcodec":"avc1.42001E","acodec":"mp4a.40.2","width":640,"height":360,"tbr":500,"protocol":"https"}""",
        )
        return """{"id":"abc","title":"T","duration":$durationSec,"formats":[${formats.joinToString(",")}]}"""
    }

    private fun pick(durationSec: Int, seconds: Double = durationSec.toDouble(), hlsOnly: Boolean = false): SmallCopy.Pick? {
        val (formats, duration) = SmallCopy.formatsOf(info(durationSec))
        assertEquals(durationSec.toDouble(), duration, 0.0)
        return SmallCopy.pickFormats(formats, seconds, duration, target, hlsOnly)
    }

    @Test
    fun shortVideoGets1080pH264WithGoodSound() {
        // 4 min: 1080p H.264 (2.5 Mbps) + 129 kbps AAC ≈ 79 MB fits; VP9 and 4K never.
        val p = pick(240)!!
        assertEquals("137+140", p.formatIds)
        assertEquals(1080, p.shortSide)
        assertTrue(p.fits)
        assertTrue(p.estimatedBytes in 70_000_000..95_000_000)
    }

    @Test
    fun longerVideoStepsDown() {
        // 10 min: 1080p would be ~197 MB; 720p (1.2 Mbps) + 129 kbps ≈ 100 MB is over the budget too → 720p with 48 kbps sound.
        val p = pick(600)!!
        assertEquals(720, p.shortSide)
        assertTrue(p.fits)
        assertTrue(p.estimatedBytes <= target * SmallCopy.OVERHEAD)
        assertEquals("136+139", p.formatIds)
    }

    @Test
    fun anHourIsTooLongSo360pAndATellingFlag() {
        val p = pick(3600)!!
        assertFalse(p.fits)
        assertEquals(360, p.shortSide)
        // The smallest 360p: the combined format 18 (500 kbps) vs 134+139 (348 kbps).
        assertEquals("134+139", p.formatIds)
        assertTrue(p.estimatedBytes > target)
    }

    @Test
    fun sectionsUseTheSectionLengthAndHlsOnly() {
        // 3 min of a 1 h video, HLS only (own section path): 1080p HLS 4.5 Mbps + 128 kbps ≈ 104 MB is over,
        // 720p HLS 2 Mbps + 128 kbps ≈ 48 MB fits.
        val p = pick(3600, seconds = 180.0, hlsOnly = true)!!
        assertEquals("232+234", p.formatIds)
        assertTrue(p.fits)
        // Without HLS only, the DASH sizes are scaled to the section: 1080p DASH (2.5 Mbps) fits.
        assertEquals("137+140", pick(3600, seconds = 180.0)!!.formatIds)
    }

    @Test
    fun neverAboveTheOriginal() {
        val (formats, d) = SmallCopy.formatsOf(info(240))
        // A 480p original: 1080p would fit, but the copy stays at 480p.
        assertEquals(480, SmallCopy.pickFormats(formats, 240.0, d, target, false, maxShortSide = 480)!!.shortSide)
        // A 240p original still gets 360p at least (the floor), unknown = 1080p cap.
        assertEquals(360, SmallCopy.pickFormats(formats, 240.0, d, target, false, maxShortSide = 240)!!.shortSide)
        assertEquals(1080, SmallCopy.pickFormats(formats, 240.0, d, target, false, maxShortSide = 0)!!.shortSide)
    }

    @Test
    fun nothingUsable() {
        val vp9Only = SmallCopy.formatsOf(
            """{"duration":60,"formats":[{"format_id":"1","vcodec":"vp9","acodec":"opus","height":720,"width":1280,"tbr":900,"protocol":"https"}]}""",
        ).first
        assertEquals(null, SmallCopy.pickFormats(vp9Only, 60.0, 60.0, target, false))
        assertEquals(null, SmallCopy.pickFormats(emptyList(), 60.0, 60.0, target, false))
        assertEquals(null, pick(60, seconds = 0.0))
    }

    @Test
    fun tiktokPick() {
        fun f(h: Int, size: Long, codec: String = "h264", audio: Boolean = true) =
            TikTok.Format("https://v.example/$h", emptyList(), emptyMap(), h * 9 / 16, h, codec, 0, size, hasAudio = audio)
        val formats = listOf(f(1920, 250_000_000, "h265"), f(1280, 150_000_000), f(1024, 80_000_000), f(854, 40_000_000))
        // H.264 only while there is H.264 (the H.265 1080p is skipped); 720p (150 MB) is over, 576p fits.
        val (best, fits) = SmallCopy.pickTikTok(formats, 600.0, 600.0, target)!!
        assertTrue(fits)
        assertEquals(576, best.shortSide) // 1024 high → 576 wide
        // A 1-minute section of the 10-minute video: the 720p file scales to 15 MB.
        assertEquals(720, SmallCopy.pickTikTok(formats, 60.0, 600.0, target)!!.first.shortSide)
        // Nothing fits → the smallest.
        val (small, ok) = SmallCopy.pickTikTok(listOf(f(1280, 900_000_000), f(854, 400_000_000)), 600.0, 600.0, target)!!
        assertFalse(ok)
        assertEquals(480, small.shortSide)
        assertEquals(null, SmallCopy.pickTikTok(listOf(f(1280, 1, audio = false)), 60.0, 60.0, target))
    }

    @Test
    fun whichLinksAreFetchedAgain() {
        assertTrue(SmallCopy.canRedownload("https://www.youtube.com/watch?v=abc"))
        assertTrue(SmallCopy.canRedownload("https://youtu.be/abc"))
        assertTrue(SmallCopy.canRedownload("https://www.tiktok.com/@a/video/1"))
        assertTrue(SmallCopy.canRedownload("https://www.instagram.com/reel/abc/"))
        assertFalse(SmallCopy.canRedownload("https://vimeo.com/1"))
        assertFalse(SmallCopy.canRedownload(""))
        assertFalse(SmallCopy.canRedownload(null))
    }

    @Test
    fun historyLookupForTheLink() {
        val e = HistoryJson.entry("T", "https://youtu.be/abc", "/d/a.mp4", "video/mp4", "mp4", "2026-12-13T10:00:00.000",
            clip = ClipRange(60_000, 120_000))
        val json = HistoryJson.add(null, e)
        val found = HistoryJson.find(json, "/d/a.mp4")!!
        assertEquals("https://youtu.be/abc", found.getString("url"))
        assertEquals(ClipRange(60_000, 120_000), HistoryJson.clipOf(found))
        assertEquals(null, HistoryJson.find(json, "/d/b.mp4"))
        val full = HistoryJson.entry("T", "u", "/d/b.mp4", "video/mp4", "mp4", "2026-12-13T10:00:00.000")
        assertEquals(null, HistoryJson.clipOf(full))
    }
}
