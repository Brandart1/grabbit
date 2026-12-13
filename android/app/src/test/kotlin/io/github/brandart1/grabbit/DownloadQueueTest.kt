package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueueTest {
    @Test
    fun twoAtATime() {
        assertEquals(2, DownloadQueue.MAX_PARALLEL)
    }

    @Test
    fun entriesRoundTripInOrder() {
        val entries = listOf(
            DownloadQueue.Entry("a", "https://youtu.be/1", "mp4", "best", false, "jpg", null),
            DownloadQueue.Entry("b", "https://www.tiktok.com/@a/video/1", "m4a", "best", true, "webp", ClipRange(1000, 5000)),
            DownloadQueue.Entry("c", "https://www.instagram.com/p/X/", "webm", "720", false, "png", null),
        )
        assertEquals(entries, DownloadQueue.decode(DownloadQueue.encode(entries)))
    }

    @Test
    fun brokenOrOddEntriesAreSkippedOrNormalized() {
        val json = """[
            {"id":"a","url":"https://youtu.be/1","format":"flac","quality":"8k","keepCopy":true,"imageFormat":"gif"},
            {"id":"","url":"https://youtu.be/2"},
            {"id":"c","url":"file:///etc/passwd"},
            "nonsense",
            {"id":"d","url":"https://youtu.be/4","format":"mp3","quality":"720","clipStartMs":5000,"clipEndMs":5500}
        ]"""
        val list = DownloadQueue.decode(json)
        assertEquals(listOf("a", "d"), list.map { it.id })
        assertEquals("mp4", list[0].format)
        assertEquals("best", list[0].quality)
        assertEquals("jpg", list[0].imageFormat)
        assertTrue(list[0].keepCopy)
        // Audio ignores quality; a too-short section is dropped (full video).
        assertEquals("best", list[1].quality)
        assertNull(list[1].clip)
        assertTrue(DownloadQueue.decode("not json").isEmpty())
        assertTrue(DownloadQueue.decode(null).isEmpty())
    }

    @Test
    fun notificationSummary() {
        assertEquals("2 downloading, 3 waiting", DownloadQueue.summary(2, 3))
        assertEquals("1 downloading", DownloadQueue.summary(1, 0))
        assertEquals("3 waiting", DownloadQueue.summary(0, 3))
        assertEquals("Grabbit", DownloadQueue.summary(0, 0))
    }
}
