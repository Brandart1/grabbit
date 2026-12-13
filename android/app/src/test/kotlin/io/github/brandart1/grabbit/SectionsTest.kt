package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SectionsTest {
    @Test
    fun window_addsMarginsOnBothSides() {
        assertEquals(ClipRange(297_000, 323_000), Sections.window(ClipRange(300_000, 320_000)))
    }

    @Test
    fun window_clampsTheStartToZero() {
        assertEquals(ClipRange(0, 13_000), Sections.window(ClipRange(0, 10_000)))
        assertEquals(ClipRange(0, 14_500), Sections.window(ClipRange(1_200, 11_500)))
        assertEquals(ClipRange(0, 8_000), Sections.window(ClipRange(3_000, 5_000)))
    }

    @Test
    fun spec_isSecondsWithMilliseconds() {
        assertEquals("*297.000-323.000", Sections.spec(ClipRange(297_000, 323_000)))
        assertEquals("*0.000-1.005", Sections.spec(ClipRange(0, 1_005)))
        assertEquals("*3723.042-3730.900", Sections.spec(ClipRange(3_723_042, 3_730_900)))
    }

    @Test
    fun shift_makesTheRangeRelativeToTheWindow() {
        val range = ClipRange(300_000, 320_000)
        val window = Sections.window(range)
        assertEquals(ClipRange(3_000, 23_000), Sections.shift(range, window))
        // At the very start there is no margin before.
        val early = ClipRange(1_200, 11_500)
        assertEquals(ClipRange(1_200, 11_500), Sections.shift(early, Sections.window(early)))
        // The length never changes.
        assertEquals(range.durationMs, Sections.shift(range, window).durationMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun shift_rejectsAWindowAfterTheSection() {
        Sections.shift(ClipRange(1_000, 5_000), ClipRange(2_000, 8_000))
    }

    @Test
    fun isExact_onlyMp4ForVideo() {
        for (ext in listOf("mp4", "MP4", "m4v", "mov")) assertTrue(ext, Sections.isExact(ext, false))
        for (ext in listOf("webm", "mkv", "flv", "ts")) assertFalse(ext, Sections.isExact(ext, false))
        for (ext in listOf("m4a", "mp3", "webm", "opus")) assertTrue(ext, Sections.isExact(ext, true))
    }

    @Test
    fun trimPlan_sdrH264AndH265InMp4Only() {
        assertTrue(TrimPlan.canOptimize("mp4", "video/avc", null))
        assertTrue(TrimPlan.canOptimize("mp4", "video/hevc", 3)) // SDR video transfer
        assertTrue(TrimPlan.canOptimize("MOV", "video/avc", 1))
        // HDR (PQ, HLG) needs tone mapping, which the optimization can't do.
        assertFalse(TrimPlan.canOptimize("mp4", "video/hevc", 6))
        assertFalse(TrimPlan.canOptimize("mp4", "video/hevc", 7))
        // VP9/AV1 are re-encoded to H.264 anyway.
        assertFalse(TrimPlan.canOptimize("mp4", "video/x-vnd.on2.vp9", null))
        assertFalse(TrimPlan.canOptimize("mp4", "video/av01", null))
        // Not MP4 (mkv fallback of "max", WebM) or no video.
        assertFalse(TrimPlan.canOptimize("mkv", "video/avc", null))
        assertFalse(TrimPlan.canOptimize("webm", "video/avc", null))
        assertFalse(TrimPlan.canOptimize("m4a", null, null))
    }
}
