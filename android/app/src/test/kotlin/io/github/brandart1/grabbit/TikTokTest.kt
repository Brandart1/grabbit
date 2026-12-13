package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokTest {
    @Test
    fun detectsTikTokLinks() {
        assertTrue(TikTok.isTikTok("https://www.tiktok.com/@a/video/7000000000000000001"))
        assertTrue(TikTok.isTikTok("https://vm.tiktok.com/ZMabc123/"))
        assertTrue(TikTok.isTikTok("https://vt.tiktok.com/ZSabc123/"))
        assertTrue(TikTok.isTikTok("http://m.TikTok.com/v/7000000000000000001.html"))
        assertTrue(TikTok.isTikTok(" https://tiktok.com/t/ZTabc/ "))
        assertFalse(TikTok.isTikTok("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(TikTok.isTikTok("https://www.instagram.com/reel/Cxyz/"))
        assertFalse(TikTok.isTikTok("https://tiktok.com.evil.example/@a/video/1"))
        assertFalse(TikTok.isTikTok("https://nottiktok.com/@a/video/1"))
        assertFalse(TikTok.isTikTok("ftp://www.tiktok.com/x"))
        assertFalse(TikTok.isTikTok("not a url"))
    }

    @Test
    fun mediaHosts() {
        assertTrue(TikTok.isMediaHost("v16-webapp-prime.tiktok.com"))
        assertTrue(TikTok.isMediaHost("v19.tiktokcdn-eu.com"))
        assertFalse(TikTok.isMediaHost("example.com"))
        assertFalse(TikTok.isMediaHost("tiktok.com.example.com"))
    }

    @Test
    fun handledFormats() {
        assertTrue(TikTok.handles("mp4"))
        assertTrue(TikTok.handles("m4a"))
        assertFalse(TikTok.handles("mp3"))
        assertFalse(TikTok.handles("webm"))
    }

    private val answer = """
        {"platform":"tiktok","id":"7000000000000000001","title":"Example clip #test","duration":10,
         "thumbnail":"https://p16-sign.tiktokcdn.com/example/cover.jpeg","uploader":"example_user",
         "formats":[
          {"url":"https://v16.tiktok.com/c","fallbackUrls":["https://v19.tiktok.com/c","http://insecure/x"],
           "headers":{"User-Agent":"UA","Referer":"https://www.tiktok.com/","Cookie":"tt_chain_token=x"},
           "width":720,"height":1280,"codec":"h265","bitrate":1175403,"size":1542130,"ext":"mp4"},
          {"url":"https://v16.tiktok.com/a","fallbackUrls":[],"headers":{},"width":576,"height":1024,
           "codec":"h264","bitrate":2240963,"size":2953029,"ext":"mp4"},
          {"url":"https://v16.tiktok.com/b","headers":{},"width":576,"height":1024,
           "codec":"h264","bitrate":992286,"size":1307586,"ext":"mp4"},
          {"url":"https://v16.tiktok.com/e","headers":{},"width":576,"height":1024,
           "codec":"h265","bitrate":916841,"size":1202896,"ext":"mp4"},
          {"url":"not-https","headers":{},"width":1080,"height":1920,"codec":"h264"}
         ]}
    """.trimIndent()

    private fun f(url: String, w: Int, h: Int, codec: String, br: Long, size: Long = 0) =
        TikTok.Format(url, emptyList(), emptyMap(), w, h, codec, br, size)

    @Test
    fun parsesWorkerAnswer() {
        val v = TikTok.parse(answer)
        assertEquals("7000000000000000001", v.id)
        assertEquals("Example clip #test", v.title)
        assertEquals(10, v.durationSec)
        assertEquals("https://p16-sign.tiktokcdn.com/example/cover.jpeg", v.thumbnail)
        assertEquals("example_user", v.uploader)
        assertEquals(4, v.formats.size) // the non-https one is dropped
        val c = v.formats[0]
        assertEquals(listOf("https://v19.tiktok.com/c"), c.fallbackUrls)
        assertEquals("tt_chain_token=x", c.headers["Cookie"])
        assertEquals(720, c.shortSide)
        assertEquals(1542130L, c.size)
    }

    @Test
    fun parsesNullsAndRejectsGarbage() {
        val v = TikTok.parse(
            """{"platform":"tiktok","id":"1","title":null,"duration":null,"thumbnail":null,"uploader":null,
               "formats":[{"url":"https://v16.tiktok.com/a","headers":{},"codec":"h264"}]}"""
        )
        assertNull(v.title)
        assertNull(v.durationSec)
        assertNull(v.thumbnail)
        assertNull(v.uploader)
        assertThrows(Exception::class.java) { TikTok.parse("""{"error":"unsupported"}""") }
        assertThrows(Exception::class.java) { TikTok.parse("""{"platform":"tiktok","id":"1","formats":[]}""") }
        assertThrows(Exception::class.java) { TikTok.parse("<html>") }
    }

    @Test
    fun picksByQuality() {
        val formats = TikTok.parse(answer).formats
        fun pick(q: String, fmt: String = "mp4") = TikTok.pick(formats, fmt, q)!!.url
        assertEquals("https://v16.tiktok.com/a", pick("best")) // highest-res H.264, best bitrate
        assertEquals("https://v16.tiktok.com/c", pick("max")) // 720x1280 H.265
        assertEquals("https://v16.tiktok.com/a", pick("1080"))
        assertEquals("https://v16.tiktok.com/a", pick("720")) // H.264 preferred at or below 720
        assertEquals("https://v16.tiktok.com/e", pick("smallest")) // smallest file at the lowest res
        assertEquals("https://v16.tiktok.com/e", pick("best", "m4a"))
    }

    @Test
    fun pickEdgeCases() {
        assertNull(TikTok.pick(emptyList(), "mp4", "best"))
        // No H.264: best falls back to the highest resolution.
        val hevc = listOf(f("x", 576, 1024, "h265", 1), f("y", 1080, 1920, "h265", 1))
        assertEquals("y", TikTok.pick(hevc, "mp4", "best")!!.url)
        // 720 cap uses the short side: 1080x1920 is too big, 720x1280 fits.
        val sizes = listOf(f("big", 1080, 1920, "h264", 3), f("hd", 720, 1280, "h265", 2), f("sd", 576, 1024, "h264", 1))
        assertEquals("sd", TikTok.pick(sizes, "mp4", "720")!!.url) // H.264 first within the cap
        assertEquals("big", TikTok.pick(sizes, "mp4", "1080")!!.url)
        assertEquals("big", TikTok.pick(sizes, "mp4", "max")!!.url)
        // Nothing at or below the cap: the smallest there is.
        val huge = listOf(f("4k", 2160, 3840, "h264", 9), f("2k", 1440, 2560, "h264", 5))
        assertEquals("2k", TikTok.pick(huge, "mp4", "720")!!.url)
        // Unknown quality behaves like best.
        assertEquals("big", TikTok.pick(sizes, "mp4", "weird")!!.url)
    }

    @Test
    fun fileNames() {
        assertEquals("Example_clip_test_7000000000000000001.mp4",
            TikTok.fileName("Example clip #test ", "7000000000000000001", "mp4"))
        assertEquals("Cafe_creme_123.m4a", TikTok.fileName("Café crème 😍❤️", "123", "m4a"))
        assertEquals("123.mp4", TikTok.fileName("😍❤️", "123", "mp4"))
        assertEquals("123.mp4", TikTok.fileName(null, "123", "mp4"))
        val long = TikTok.fileName("a".repeat(100), "123", "mp4")
        assertEquals("a".repeat(60) + "_123.mp4", long)
        assertTrue(TikTok.fileName("x/../y", "1", "mp4").matches(Regex("[A-Za-z0-9._-]+")))
    }

    @Test
    fun infoMapForGrabPage() {
        val m = TikTok.infoMap(TikTok.parse(answer))
        assertEquals("Example clip #test", m["title"])
        assertEquals(10_000L, m["durationMs"])
        assertEquals("https://p16-sign.tiktokcdn.com/example/cover.jpeg", m["thumbnailUrl"])
        assertEquals("https://v16.tiktok.com/b", m["previewUrl"]) // smallest H.264
        assertEquals(false, m["previewIsHls"])
        assertEquals(false, m["isLive"])
    }
}
