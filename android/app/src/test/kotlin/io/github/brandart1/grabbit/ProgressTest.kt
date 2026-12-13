package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProgressTest {
    @Test
    fun etaEstimatorWaitsForWarmup() {
        val e = EtaEstimator(warmupMs = 3000)
        assertEquals(-1, e.update(0, 0, 10_000_000))
        assertEquals(-1, e.update(1000, 1_000_000, 10_000_000))
        assertEquals(-1, e.update(2000, 2_000_000, 10_000_000))
        // 1 MB/s steady, 7 MB left after 3 s.
        assertEquals(7, e.update(3000, 3_000_000, 10_000_000))
    }

    @Test
    fun etaEstimatorSmoothsABurst() {
        val e = EtaEstimator(tauMs = 4000.0, warmupMs = 0)
        e.update(0, 0, 100_000_000)
        var t = 0L
        var done = 0L
        repeat(10) {
            t += 1000
            done += 1_000_000
            e.update(t, done, 100_000_000)
        }
        // One second with 10× the speed (several segments finishing together).
        t += 1000
        done += 10_000_000
        val eta = e.update(t, done, 100_000_000)
        val raw = (100_000_000 - done) / 10_000_000 // what an unsmoothed meter would say
        assertTrue("eta $eta should stay far above the burst's $raw s", eta > 3 * raw)
        assertTrue(eta < (100_000_000 - done) / 1_000_000)
    }

    @Test
    fun etaEstimatorIgnoresTooShortIntervals() {
        val e = EtaEstimator(warmupMs = 0, minIntervalMs = 500)
        e.update(0, 0, 1000)
        assertEquals(-1, e.update(100, 900, 1000)) // no speed yet
        assertTrue(e.update(600, 900, 1000) >= 0)
    }

    @Test
    fun etaSmootherDropsSpikes() {
        val s = EtaSmoother(tauMs = 5000.0, warmupMs = 0)
        var t = 0L
        var raw = 120
        val shown = mutableListOf<Int>()
        repeat(20) { i ->
            // yt-dlp says ~2 min, with an occasional "almost an hour".
            val value = if (i % 7 == 3) 3000 else raw
            shown += s.update(t, value)
            t += 500
            raw = maxOf(0, raw - 1)
        }
        assertTrue("shown $shown", shown.all { it in 90..130 })
    }

    @Test
    fun etaSmootherWarmupAndReset() {
        val s = EtaSmoother(warmupMs = 3000)
        assertEquals(-1, s.update(0, 60))
        assertEquals(-1, s.update(2000, 58))
        assertTrue(s.update(3000, 57) in 55..60)
        s.reset()
        assertEquals(-1, s.update(3500, 10))
    }

    @Test
    fun etaSmootherCountsDownWithoutNewValues() {
        val s = EtaSmoother(warmupMs = 0)
        s.update(0, 60)
        assertEquals(50, s.update(10_000, -1))
    }

    @Test
    fun sizeEstimateUsesHintsAndCorrectsThem() {
        // Two video segments hinted 1000, two audio 100.
        val e = SizeEstimate(longArrayOf(1000, 1000, 100, 100), intArrayOf(0, 0, 1, 1))
        assertEquals(2200, e.total)
        e.finished(0, 1100) // video segments come out 10 % bigger
        assertEquals(1100 + 1100 + 200, e.total)
        e.progress(1, 500)
        assertEquals(1600, e.done)
        e.finished(2, 100)
        assertEquals(1100 + 1100 + 100 + 100, e.total)
    }

    @Test
    fun sizeEstimateWithoutHintsUsesTheMean() {
        val e = SizeEstimate(longArrayOf(0, 0, 0), intArrayOf(0, 0, 0))
        assertEquals(0, e.total)
        e.finished(0, 300)
        assertEquals(900, e.total)
        e.progress(1, 400) // bigger than the mean: never below what arrived
        assertEquals(300 + 400 + 300, e.total)
    }

    @Test
    fun sizeEstimateRestart() {
        val e = SizeEstimate(longArrayOf(100), intArrayOf(0))
        e.progress(0, 50)
        e.restart(0)
        assertEquals(0, e.done)
    }

    @Test
    fun monotonicPercent() {
        val p = MonotonicPercent()
        assertEquals(50.0, p.update(50, 100), 1e-9)
        assertEquals(50.0, p.update(50, 120), 1e-9) // total grew: don't go back
        assertEquals(99.9, p.update(100, 100), 1e-9)
        assertEquals(99.9, p.update(10, 0), 1e-9)
    }
}

class InfoCacheTest {
    private val video = """{"id":"x","title":"t","formats":[{"format_id":"1","url":"https://a"}]}"""

    @Test
    fun keyIsAHashOfTheTrimmedLink() {
        val k = InfoCache.key("https://www.youtube.com/watch?v=abc")
        assertEquals(64, k.length)
        assertTrue(k.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(k, InfoCache.key("  https://www.youtube.com/watch?v=abc\n"))
        assertFalse(k == InfoCache.key("https://www.youtube.com/watch?v=abd"))
        assertFalse(k.contains("youtube"))
    }

    @Test
    fun ttl() {
        assertTrue(InfoCache.isFresh(1000, 1000))
        assertTrue(InfoCache.isFresh(0, InfoCache.TTL_MS))
        assertFalse(InfoCache.isFresh(0, InfoCache.TTL_MS + 1))
        assertFalse(InfoCache.isFresh(2000, 1000)) // from the future (clock changed)
    }

    @Test
    fun onlySingleVideosAreCached() {
        assertTrue(InfoCache.isSingleVideo(video))
        assertTrue(InfoCache.isSingleVideo("""{"_type":"video","formats":[{}]}"""))
        assertFalse(InfoCache.isSingleVideo("""{"_type":"playlist","entries":[]}"""))
        assertFalse(InfoCache.isSingleVideo("""{"id":"x","formats":[]}"""))
        assertFalse(InfoCache.isSingleVideo("not json"))
    }

    @Test
    fun storeFreshCleanup() {
        val dir = Files.createTempDirectory("info").toFile()
        try {
            val url = "https://example.com/v"
            InfoCache.store(dir, url, video, nowMs = System.currentTimeMillis())
            val f = InfoCache.fresh(dir, url)
            assertTrue(f != null && f.readText() == video)
            assertEquals(null, InfoCache.fresh(dir, url, System.currentTimeMillis() + InfoCache.TTL_MS + 60_000))
            InfoCache.store(dir, "https://example.com/p", """{"_type":"playlist"}""")
            assertFalse(InfoCache.file(dir, "https://example.com/p").exists())
            // Stale files go on the next store/cleanup.
            val stale = File(dir, "old.json").apply { writeText("{}") }
            stale.setLastModified(System.currentTimeMillis() - InfoCache.TTL_MS - 1000)
            InfoCache.cleanup(dir)
            assertFalse(stale.exists())
            assertTrue(InfoCache.file(dir, url).exists())
            InfoCache.invalidate(dir, url)
            assertEquals(null, InfoCache.fresh(dir, url))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun awaitReturnsWhenGetInfoEnds() {
        val url = "https://example.com/wait"
        val latch = InfoCache.begin(url)
        Thread { Thread.sleep(300); InfoCache.end(url, latch) }.start()
        val t0 = System.currentTimeMillis()
        InfoCache.await(url, { false }, maxMs = 5000)
        val waited = System.currentTimeMillis() - t0
        assertTrue("waited $waited", waited in 200..3000)
        // Nothing pending: returns at once.
        val t1 = System.currentTimeMillis()
        InfoCache.await(url, { false }, maxMs = 5000)
        assertTrue(System.currentTimeMillis() - t1 < 100)
    }

    @Test
    fun awaitStopsOnCancel() {
        val url = "https://example.com/cancel"
        val latch = InfoCache.begin(url)
        val t0 = System.currentTimeMillis()
        InfoCache.await(url, { System.currentTimeMillis() - t0 > 300 }, maxMs = 5000)
        assertTrue(System.currentTimeMillis() - t0 < 2000)
        InfoCache.end(url, latch)
    }
}
