package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [YtdlpProgress] against yt-dlp progress recorded on the homelab (2026-12, yt-dlp
 * 2026.12.12, `--newline --progress-template` = [YtdlpProgress.TEMPLATE], lines
 * prefixed with the milliseconds since the start):
 * - `full-4k-max`: a 5-min 4K video at Max (315 VP9 942 MB + 140 AAC 5 MB), ~28 MB/s.
 * - `full-1080-best-2mbs`: a 3-min 1080p video at Best (137 + 140, 86 MB) with
 *   `--limit-rate 2M`, closer to a phone's speed.
 */
class YtdlpProgressTest {
    private class Replay(val etas: List<Pair<Long, Int>>, val rawEtas: List<Pair<Long, Int>>, val percents: List<Double>, val lastDone: Long, val lastTotal: Long)

    private fun resource(name: String) =
        javaClass.classLoader!!.getResource("progress/$name")!!.readText()

    private fun replay(name: String): Replay {
        val sizes = YtdlpProgress.expectedSizes(resource("$name.formats"))
        val p = YtdlpProgress(sizes)
        val eta = YtdlpProgress.etaEstimator()
        val pct = MonotonicPercent()
        val etas = mutableListOf<Pair<Long, Int>>()
        val raw = mutableListOf<Pair<Long, Int>>()
        val percents = mutableListOf<Double>()
        var done = 0L
        var total = 0L
        for (row in resource("$name.log").lines()) {
            val ms = row.substringBefore('\t').toLongOrNull() ?: continue
            val line = YtdlpProgress.parse(row.substringAfter('\t')) ?: continue
            val r = p.update(line)
            done = r.first
            total = r.second
            percents += pct.update(done, total)
            val e = eta.update(ms, done, total)
            if (e >= 0) etas += ms to e
            row.substringAfterLast('|').toIntOrNull()?.let { raw += ms to it }
        }
        return Replay(etas, raw, percents, done, total)
    }

    /**
     * Largest rise of the ETA over [minGapMs] or more, relative to where a steady
     * count-down would be: (eta(t2) − (eta(t1) − elapsed)) / eta(t1).
     */
    private fun worstJump(etas: List<Pair<Long, Int>>, untilMs: Long): Double {
        var worst = 0.0
        val list = etas.filter { it.first <= untilMs }
        for (i in 1 until list.size) {
            val (t1, e1) = list[i - 1]
            val (t2, e2) = list[i]
            if (e1 < 10) continue
            val expected = e1 - (t2 - t1) / 1000.0
            worst = maxOf(worst, (e2 - expected) / e1)
        }
        return worst
    }

    /**
     * How far the predicted end (time + ETA) wanders between [fromMs] and [untilMs],
     * as a fraction of the real duration [endMs]. A steady estimate keeps it small.
     */
    private fun finishSpread(etas: List<Pair<Long, Int>>, fromMs: Long, untilMs: Long, endMs: Long): Double {
        val ends = etas.filter { it.first in fromMs..untilMs }.map { it.first + it.second * 1000L }
        return (ends.max() - ends.min()).toDouble() / endMs
    }

    @Test
    fun parsesTheTemplateLine() {
        val l = YtdlpProgress.parse("[download] GRABBIT downloading|315|10266363|942927341|NA|104")!!
        assertEquals("downloading", l.status)
        assertEquals("315", l.formatId)
        assertEquals(10266363L, l.done)
        assertEquals(942927341L, l.total)
        // HLS: no total, only the estimate (a float in yt-dlp).
        assertEquals(5_000_000L, YtdlpProgress.parse("[download] GRABBIT downloading|96|100|NA|5000000.0|NA")!!.total)
        assertEquals(0L, YtdlpProgress.parse("[download] GRABBIT downloading|96|100|NA|NA|NA")!!.total)
        assertNull(YtdlpProgress.parse("[download] Destination: x.f137.mp4"))
        assertNull(YtdlpProgress.parse("[download]  12.2% of  158.26MiB at  113.63KiB/s ETA 20:53"))
        assertNull(YtdlpProgress.parse("[download] GRABBIT downloading|137|NA|NA"))
    }

    @Test
    fun expectedSizesOfAllRequestedFormats() {
        val s = YtdlpProgress.expectedSizes(resource("full-4k-max.formats"))
        assertEquals(mapOf("315" to 942927341L, "140" to 5079985L), s)
        // One format with sound: no requested_formats; filesize, else bitrate × duration.
        assertEquals(mapOf("18" to 1234L), YtdlpProgress.expectedSizes("18|60|1234|500|[]"))
        assertEquals(mapOf("18" to 3_750_000L), YtdlpProgress.expectedSizes("18|60|NA|500|NA"))
        assertEquals(mapOf("137" to 1_000L, "140" to 125_000L),
            YtdlpProgress.expectedSizes("137+140|10|NA|NA|[{\"format_id\": \"137\", \"filesize\": null, \"filesize_approx\": 1000, \"tbr\": 9}, {\"format_id\": \"140\", \"filesize\": null, \"filesize_approx\": null, \"tbr\": 100}]"))
        assertEquals(emptyMap<String, Long>(), YtdlpProgress.expectedSizes(""))
    }

    @Test
    fun totalCoversTheAudioFileFromTheStart() {
        val p = YtdlpProgress(mapOf("315" to 1000L, "140" to 100L))
        assertEquals(500L to 1100L, p.update(YtdlpProgress.Line("downloading", "315", 500, 1000)))
        p.update(YtdlpProgress.Line("finished", "315", 1000, 1000))
        // The audio starts: no restart at 0 %, the total stays.
        assertEquals(1010L to 1100L, p.update(YtdlpProgress.Line("downloading", "140", 10, 102)).let { it.first to it.second - 2 })
        // Unknown sizes: a format that only shows up in the progress is added.
        val q = YtdlpProgress(emptyMap())
        assertEquals(5L to 50L, q.update(YtdlpProgress.Line("downloading", "18", 5, 50)))
        assertEquals(60L to 60L, q.update(YtdlpProgress.Line("downloading", "18", 60, 0)))
    }

    @Test
    fun recorded4kDownloadIsMonotonicAndSteady() {
        val r = replay("full-4k-max")
        assertEquals(r.lastTotal, r.lastDone)
        assertEquals(942927341L + 5079985L, r.lastTotal)
        assertTrue(r.percents.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(r.percents.last() > 99.0)
        // yt-dlp's own ETA in the same run jumps several-fold at its chunk restarts …
        val rawWorst = worstJump(r.rawEtas, untilMs = 55_000)
        assertTrue("raw yt-dlp ETA jump $rawWorst", rawWorst > 2.0)
        // … the ETA over the bytes of both files doesn't.
        val worst = worstJump(r.etas, untilMs = 55_000)
        println("4k: worst raw jump ${"%.2f".format(rawWorst)}, smoothed ${"%.2f".format(worst)}")
        assertTrue("smoothed ETA jump $worst", worst < 0.25)
    }

    @Test
    fun recordedSlowDownloadIsMonotonicAndSteady() {
        val r = replay("full-1080-best-2mbs")
        assertEquals(r.lastTotal, r.lastDone)
        assertTrue(r.percents.zipWithNext().all { (a, b) -> b >= a })
        val rawWorst = worstJump(r.rawEtas, untilMs = 40_000)
        val worst = worstJump(r.etas, untilMs = 40_000)
        println("2 MB/s: worst raw jump ${"%.2f".format(rawWorst)}, smoothed ${"%.2f".format(worst)}")
        assertTrue("raw yt-dlp ETA jump $rawWorst", rawWorst > 0.3)
        assertTrue("smoothed ETA jump $worst", worst < 0.15)
        // The estimate counts down roughly in real time: 30 s after the start it says
        // about what was really left (the run ended at ~43 s), within 30 %.
        val at30 = r.etas.first { it.first >= 30_000 }
        val left = 43_234 - at30.first
        assertTrue("eta ${at30.second} s vs ${left / 1000} s", kotlin.math.abs(at30.second * 1000 - left) < 0.3 * left)
    }

    /**
     * Synthetic, like a phone where some of yt-dlp's 10 MB chunks come throttled: 600 MB,
     * three chunks at 3 MB/s then one at 0.4 MB/s, a progress line every 200 ms with
     * yt-dlp's ETA (what is left at the current chunk's speed). That ETA swings between
     * ~3 and ~20 minutes; the old smoothing (median of 5 + 5 s average) follows it, so
     * the predicted end moves by minutes; the byte-based estimate doesn't.
     */
    @Test
    fun throttledChunksDontSwingTheEta() {
        val total = 600L * 1_000_000
        val chunk = 10L * 1_000_000
        val p = YtdlpProgress(mapOf("137" to total))
        val eta = YtdlpProgress.etaEstimator()
        val old = EtaSmoother()
        val newEtas = mutableListOf<Pair<Long, Int>>()
        val oldEtas = mutableListOf<Pair<Long, Int>>()
        var done = 0L
        var t = 0L
        var n = 0
        while (done < total) {
            val speed = if (n % 4 == 3) 400_000.0 else 3_000_000.0 // bytes/s
            val chunkEnd = minOf(total, done + chunk)
            while (done < chunkEnd) {
                t += 200
                done = minOf(chunkEnd, done + (speed / 5).toLong())
                p.update(YtdlpProgress.Line("downloading", "137", done, total))
                eta.update(t, p.done, p.total).takeIf { it >= 0 }?.let { newEtas += t to it }
                val raw = ((total - done) / speed).toInt()
                old.update(t, raw).takeIf { it >= 0 }?.let { oldEtas += t to it }
            }
            n++
        }
        val oldSpread = finishSpread(oldEtas, t / 5, t * 9 / 10, t)
        val newSpread = finishSpread(newEtas, t / 5, t * 9 / 10, t)
        println("throttled chunks: predicted end wanders by old ${"%.2f".format(oldSpread)}, new ${"%.2f".format(newSpread)} of the duration")
        assertTrue("old $oldSpread", oldSpread > 0.5)
        assertTrue("new $newSpread", newSpread < 0.15)
        assertTrue(worstJump(newEtas, t * 9 / 10) < 0.15)
        // Halfway the estimate is near the real remaining time (within 25 %).
        val half = newEtas.first { it.first >= t / 2 }
        val left = (t - half.first) / 1000.0
        assertTrue("eta ${half.second} vs $left", kotlin.math.abs(half.second - left) < 0.25 * left)
    }
}
