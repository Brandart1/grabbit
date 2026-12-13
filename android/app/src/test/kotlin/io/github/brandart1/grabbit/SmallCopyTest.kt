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
}
