package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class HlsSectionTest {
    private fun fmt(id: String, protocol: String, vcodec: String, acodec: String = "none", tbr: Double? = null) =
        """{"format_id":"$id","protocol":"$protocol","url":"https://m.example.com/$id/index.m3u8","vcodec":"$vcodec","acodec":"$acodec"""" +
            (tbr?.let { ""","tbr":$it""" } ?: "") + ""","http_headers":{"User-Agent":"UA"}}"""

    private val info = """{"id":"abc","title":"A title","formats":[""" + listOf(
        fmt("234-20", "m3u8_native", "none", "null"),
        fmt("140", "https", "none", "mp4a.40.2"),
        fmt("270", "m3u8_native", "avc1.640028", tbr = 6560.4),
        fmt("614", "m3u8_native", "vp09.00.40.08"),
        fmt("628", "m3u8_native", "vp09.00.51.08", tbr = 28033.7),
        fmt("616", "m3u8_native", "theora"),
        fmt("137", "https", "avc1.640028"),
        fmt("96", "m3u8_native", "avc1.640028", "mp4a.40.2"),
    ).joinToString(",") + "]}"

    @Test
    fun plansHlsVideoAndAudio() {
        val p = HlsSection.plan(info, "270+234-20", audioOnly = false)
        assertEquals("270", p.video!!.formatId)
        assertEquals("234-20", p.audio!!.formatId)
        assertEquals(6560.4, p.video!!.kbps, 1e-9)
        assertEquals(mapOf("User-Agent" to "UA"), p.video!!.headers)
        assertEquals("A title", p.title)
        assertEquals("abc", p.id)
        assertEquals("270+234-20", p.formatIds)
        // Order of yt-dlp's ids doesn't matter.
        assertEquals("270", HlsSection.plan(info, "234-20+270", false).video!!.formatId)
    }

    @Test
    fun plansVp9HlsForMax() {
        // fMP4 variants (VP9 1080p–2160p) are copied too.
        assertEquals("628", HlsSection.plan(info, "628+234-20", false).video!!.formatId)
        assertEquals("614", HlsSection.plan(info, "614+234-20", false).video!!.formatId)
    }

    @Test
    fun hasHls() {
        assertTrue(HlsSection.hasHls(info))
        assertTrue(!HlsSection.hasHls("""{"formats":[{"protocol":"https"}]}"""))
        assertTrue(!HlsSection.hasHls("{"))
    }

    @Test
    fun plansAudioOnly() {
        val p = HlsSection.plan(info, "234-20", audioOnly = true)
        assertNull(p.video)
        assertEquals("234-20", p.audio!!.formatId)
    }

    @Test
    fun refusesOtherChoices() {
        for ((ids, audioOnly) in listOf(
            "137+140" to false, // DASH
            "270+140" to false, // DASH audio
            "616+234-20" to false, // a codec MP4 can't hold here
            "96" to false, // video and sound in one TS
            "270" to false, // no audio
            "999+234-20" to false, // unknown id
            "270+234-20" to true, // video for M4A
        )) {
            try {
                HlsSection.plan(info, ids, audioOnly)
                fail("accepted $ids")
            } catch (e: Hls.Unsupported) {
            }
        }
    }

    /**
     * Manual, against YouTube (not run in CI): GRABBIT_HLS_INFO = a `yt-dlp -J` file,
     * GRABBIT_HLS_FORMATS = e.g. "270+234-20", GRABBIT_HLS_RANGE = "1800000-2040000" (ms),
     * GRABBIT_HLS_DIR = output folder.
     */
    @Test
    fun liveDownload() {
        val infoFile = System.getenv("GRABBIT_HLS_INFO")?.let(::File)
        assumeTrue(infoFile != null && infoFile.isFile)
        infoFile!!
        val (a, b) = System.getenv("GRABBIT_HLS_RANGE")!!.split('-').map { it.toLong() }
        val range = ClipRange(a, b)
        val dir = File(System.getenv("GRABBIT_HLS_DIR")!!).apply { mkdirs() }
        val plan = HlsSection.plan(infoFile.readText(), System.getenv("GRABBIT_HLS_FORMATS")!!, false)
        val calls = ConcurrentHashMap.newKeySet<okhttp3.Call>()
        val eta = EtaEstimator()
        val pct = MonotonicPercent()
        val t0 = System.nanoTime()
        var lastPrint = 0L
        val out = HlsSection.download(plan, range, Sections.window(range), dir, calls, { false },
            workers = System.getenv("GRABBIT_HLS_WORKERS")?.toInt() ?: HlsSection.WORKERS) { done, total ->
            val now = (System.nanoTime() - t0) / 1_000_000
            synchronized(this) {
                val p = pct.update(done, total)
                val e = eta.update(now, done, total)
                if (now - lastPrint >= 500) {
                    lastPrint = now
                    println("PROGRESS t=${now}ms ${"%.1f".format(p)}% eta=$e total=$total")
                }
            }
        }
        println("LIVE workers=${System.getenv("GRABBIT_HLS_WORKERS")} ${(System.nanoTime() - t0) / 1_000_000} ms bytes=${out.bytes} segments=${out.segments} codec=${out.result.videoCodec} frames=${out.result.videoFrames}/${out.result.audioFrames} file=${out.file.name} size=${out.file.length()}")
        assertTrue(out.file.isFile)
    }
}

class SectionSelectionTest {
    @Test
    fun selectionIsTheFormatPartOfTheSectionArgs() {
        val w = ClipRange(297_000, 2_043_000)
        for (format in listOf("mp4", "webm", "m4a", "mp3")) for (quality in listOf("best", "max", "1080", "720", "smallest")) {
            val sel = Formats.sectionSelection(format, quality, w)
            val all = Formats.sectionArgs(format, quality, w)
            assertEquals(all[all.indexOf("-f") + 1], sel[sel.indexOf("-f") + 1])
            assertTrue(sel.size % 2 == 0)
            assertTrue(sel.filterIndexed { i, _ -> i % 2 == 0 }.all { it == "-f" || it == "-S" })
            assertTrue("--download-sections" !in sel)
        }
        // HLS first for best video.
        assertTrue(Formats.sectionSelection("mp4", "best", w)[1].startsWith("bv*[protocol^=m3u8]"))
        // Max: HLS first too, sorted by resolution before codec (YouTube's 1440p/2160p HLS is VP9).
        val max = Formats.sectionSelection("mp4", "max", w)
        assertTrue(max[1].startsWith("bv*[protocol^=m3u8]"))
        assertTrue(max[3].startsWith("res,"))
        assertTrue(Formats.sectionSelection("mp4", "best", w)[3].startsWith("vcodec:h264,res"))
    }
}
