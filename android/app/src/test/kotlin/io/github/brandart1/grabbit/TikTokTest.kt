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
        fun pick(q: String) = TikTok.pick(formats, q)!!.url
        assertEquals("https://v16.tiktok.com/a", pick("best")) // highest-res H.264, best bitrate
        assertEquals("https://v16.tiktok.com/c", pick("max")) // 720x1280 H.265
        assertEquals("https://v16.tiktok.com/a", pick("1080"))
        assertEquals("https://v16.tiktok.com/a", pick("720")) // H.264 preferred at or below 720
        assertEquals("https://v16.tiktok.com/e", pick("smallest")) // smallest file at the lowest res
        // No separate sound: M4A comes from the smallest file.
        val m4a = TikTok.choose(TikTok.parse(answer), "m4a", "best")!!
        assertEquals("https://v16.tiktok.com/e", m4a.video!!.url)
        assertNull(m4a.audio)
    }

    @Test
    fun pickEdgeCases() {
        assertNull(TikTok.pick(emptyList(), "best"))
        // No H.264: best falls back to the highest resolution.
        val hevc = listOf(f("x", 576, 1024, "h265", 1), f("y", 1080, 1920, "h265", 1))
        assertEquals("y", TikTok.pick(hevc, "best")!!.url)
        // 720 cap uses the short side: 1080x1920 is too big, 720x1280 fits.
        val sizes = listOf(f("big", 1080, 1920, "h264", 3), f("hd", 720, 1280, "h265", 2), f("sd", 576, 1024, "h264", 1))
        assertEquals("sd", TikTok.pick(sizes, "720")!!.url) // H.264 first within the cap
        assertEquals("big", TikTok.pick(sizes, "1080")!!.url)
        assertEquals("big", TikTok.pick(sizes, "max")!!.url)
        // Nothing at or below the cap: the smallest there is.
        val huge = listOf(f("4k", 2160, 3840, "h264", 9), f("2k", 1440, 2560, "h264", 5))
        assertEquals("2k", TikTok.pick(huge, "720")!!.url)
        // Unknown quality behaves like best.
        assertEquals("big", TikTok.pick(sizes, "weird")!!.url)
    }

    // Like a longer TikTok: one H.264 720p with sound, H.265 DASH gears without, two sound files.
    private val dashAnswer = """
        {"platform":"tiktok","id":"7000000000000000003","title":"Longer clip","duration":163,
         "thumbnail":null,"uploader":"example_news",
         "formats":[
          {"url":"https://v16.tiktok.com/m","headers":{"Cookie":"tt_chain_token=x"},"width":720,"height":1280,
           "codec":"h264","bitrate":1049510,"size":21429683,"ext":"mp4"}],
         "videoOnly":[
          {"url":"https://v16.tiktok.com/d1080","fallbackUrls":["https://v19.tiktok.com/d1080"],"headers":{},
           "width":1080,"height":1920,"codec":"h265","bitrate":1525629,"size":22304078,"ext":"mp4","audioId":"hi"},
          {"url":"https://v16.tiktok.com/d720","headers":{},"width":720,"height":1280,"codec":"h265",
           "bitrate":550771,"size":9223517,"ext":"mp4","audioId":"hi"},
          {"url":"https://v16.tiktok.com/d540","headers":{},"width":576,"height":1024,"codec":"h265",
           "bitrate":471769,"size":7933318,"ext":"mp4","audioId":null}],
         "audio":[
          {"id":"hi","url":"https://v16.tiktok.com/ahi","fallbackUrls":["https://v19.tiktok.com/ahi"],
           "headers":{"Cookie":"tt_chain_token=x"},"bitrate":64869,"size":1326677,"ext":"m4a"},
          {"id":"lo","url":"https://v16.tiktok.com/alo","headers":{},"bitrate":48992,"size":999647,"ext":"m4a"}]}
    """.trimIndent()

    @Test
    fun parsesVideoOnlyAndAudio() {
        val v = TikTok.parse(dashAnswer)
        assertEquals(1, v.formats.size)
        assertTrue(v.formats[0].hasAudio)
        assertEquals(3, v.videoOnly.size)
        assertTrue(v.videoOnly.none { it.hasAudio })
        assertEquals("hi", v.videoOnly[0].audioId)
        assertNull(v.videoOnly[2].audioId)
        assertEquals(listOf("https://v19.tiktok.com/d1080"), v.videoOnly[0].fallbackUrls)
        assertEquals(2, v.audio.size)
        val a = v.audio[0]
        assertEquals("hi", a.id)
        assertEquals(64869L, a.bitrate)
        assertEquals(1326677L, a.size)
        assertEquals(listOf("https://v19.tiktok.com/ahi"), a.fallbackUrls)
        assertEquals("tt_chain_token=x", a.headers["Cookie"])
        assertEquals(4, v.allVideo.size)
    }

    @Test
    fun videoOnlyIgnoredWithoutAudio() {
        val noAudio = org.json.JSONObject(dashAnswer).apply { remove("audio") }.toString()
        val v = TikTok.parse(noAudio)
        assertTrue(v.audio.isEmpty())
        assertTrue(v.videoOnly.isEmpty())
        // Only video-only gears (formats empty) still parses when there is sound.
        val onlyDash = dashAnswer.replace(Regex(""""formats":\[[^\]]*]"""), "\"formats\":[]")
        val d = TikTok.parse(onlyDash)
        assertTrue(d.formats.isEmpty())
        assertEquals(3, d.videoOnly.size)
        // An old Worker answer has neither list.
        assertTrue(TikTok.parse(answer).videoOnly.isEmpty())
    }

    @Test
    fun choosesAcrossFormatsAndVideoOnly() {
        val v = TikTok.parse(dashAnswer)
        fun c(q: String, fmt: String = "mp4") = TikTok.choose(v, fmt, q)!!
        // best: the H.264 with sound, no mux.
        c("best").let { assertEquals("https://v16.tiktok.com/m", it.video!!.url); assertNull(it.audio) }
        // max: the 1080p H.265 gear plus the sound it names.
        c("max").let {
            assertEquals("https://v16.tiktok.com/d1080", it.video!!.url)
            assertEquals("hi", it.audio!!.id)
        }
        // 1080 / 720: H.264 preferred within the cap.
        assertEquals("https://v16.tiktok.com/m", c("1080").video!!.url)
        assertEquals("https://v16.tiktok.com/m", c("720").video!!.url)
        // smallest: the 540p gear; it names no sound, so the best sound.
        c("smallest").let {
            assertEquals("https://v16.tiktok.com/d540", it.video!!.url)
            assertEquals("hi", it.audio!!.id)
        }
        // M4A: the sound file alone.
        c("best", "m4a").let { assertNull(it.video); assertEquals("hi", it.audio!!.id) }
        c("smallest", "m4a").let { assertNull(it.video); assertEquals("lo", it.audio!!.id) }
    }

    @Test
    fun equalResolutionPrefersSound() {
        val withSound = f("s", 720, 1280, "h265", 1)
        val silent = withSound.copy(url = "v", bitrate = 9, hasAudio = false)
        assertEquals("s", TikTok.pick(listOf(silent, withSound), "max")!!.url)
        assertEquals("s", TikTok.pick(listOf(silent, withSound), "best")!!.url)
    }

    @Test
    fun audioForFallsBackToBest() {
        val v = TikTok.parse(dashAnswer)
        assertEquals("hi", TikTok.audioFor(v, v.videoOnly[0].copy(audioId = "unknown"))!!.id)
        assertEquals("hi", TikTok.audioFor(v, v.videoOnly[2])!!.id)
        val lo = v.videoOnly[0].copy(audioId = "lo")
        assertEquals("lo", TikTok.audioFor(v, lo)!!.id)
    }

    @Test
    fun progressOverParts() {
        val p = TikTok.Progress(listOf(900L, 100L), 0)
        assertEquals(0.0, p.update(0, 0, 0, 0).first, 0.0)
        val (pct, eta) = p.update(0, 450, 900, 2_000_000_000)
        assertEquals(45.0, pct, 1e-9)
        assertEquals(2, eta) // 450 bytes in 2 s, 550 left
        assertEquals(55.0, p.update(1, 100, 100, 2_000_000_000).first, 1e-9)
        assertEquals(100.0, p.update(0, 900, 900, 3_000_000_000).first, 1e-9)
        // An unknown size makes the whole progress unknown until it is known.
        val u = TikTok.Progress(listOf(0L, 100L), 0)
        assertEquals(-1.0, u.update(1, 50, 100, 1).first, 0.0)
        assertEquals(50.0, u.update(0, 50, 100, 1).first, 1e-9)
    }

    @Test
    fun previewMayBeVideoOnly() {
        assertEquals("https://v16.tiktok.com/m", TikTok.infoMap(TikTok.parse(dashAnswer))["previewUrl"])
        val onlyDash = TikTok.parse(dashAnswer.replace(Regex(""""formats":\[[^\]]*]"""), "\"formats\":[]"))
        assertEquals("https://v16.tiktok.com/d540", TikTok.infoMap(onlyDash)["previewUrl"])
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

    // Same shape as server/test/fixtures/photo.html through the Worker (made-up data).
    private val photoAnswer = """
        {"platform":"tiktok","kind":"images","id":"7000000000000000002","title":null,"duration":16,
         "thumbnail":"https://p16-sign.tiktokcdn-eu.com/cover.jpeg","uploader":"someone",
         "formats":[],"videoOnly":[],"audio":[],
         "images":[
          {"url":"https://p16-sign.tiktokcdn-eu.com/a.jpeg","fallbackUrls":["https://p19-sign.tiktokcdn-eu.com/a.jpeg","http://x/a"],
           "headers":{"User-Agent":"UA","Referer":"https://www.tiktok.com/"},"width":1290,"height":824},
          {"url":"http://insecure.example/b.jpeg","headers":{}},
          {"url":"https://p16-sign.tiktokcdn-eu.com/c.jpeg","fallbackUrls":[],"headers":{},"width":1440,"height":2470}
         ],
         "music":{"url":"https://v45.tiktokcdn-eu.com/m","headers":{},"duration":16,"title":"original sound","ext":"mp3"}}
    """.trimIndent()

    @Test
    fun parsesPhotoPosts() {
        val v = TikTok.parse(photoAnswer)
        assertTrue(v.isPhotoPost)
        assertEquals(listOf("https://p16-sign.tiktokcdn-eu.com/a.jpeg", "https://p16-sign.tiktokcdn-eu.com/c.jpeg"),
            v.pictures.map { it.url })
        assertEquals(listOf("https://p19-sign.tiktokcdn-eu.com/a.jpeg"), v.pictures[0].fallbackUrls)
        assertEquals("UA", v.pictures[0].headers["User-Agent"])
        assertEquals(1440, v.pictures[1].width)
        assertTrue(v.allVideo.isEmpty())
        assertNull(TikTok.choose(v, "mp4", "best"))
        assertEquals("Photos by @someone", v.displayTitle)
        val info = TikTok.infoMap(v)
        assertEquals(2, info["imageCount"])
        assertEquals(0, info["videoCount"])
        assertNull(info["previewUrl"])
        assertNull(info["durationMs"])
        assertEquals("Photos by @someone", info["title"])
        assertEquals("https://p16-sign.tiktokcdn-eu.com/cover.jpeg", info["thumbnailUrl"])
        // A photo post without usable pictures is an error (→ yt-dlp).
        assertThrows(Exception::class.java) {
            TikTok.parse("""{"platform":"tiktok","kind":"images","id":"1","formats":[],"images":[{"url":"http://x"}]}""")
        }
        // A video answer with the new kind field still parses as before.
        assertFalse(TikTok.parse(photoAnswer.replace("\"kind\":\"images\"", "\"kind\":\"video\"")
            .replace("\"formats\":[]", "\"formats\":[{\"url\":\"https://v16.tiktok.com/v\",\"codec\":\"h264\",\"width\":720,\"height\":1280}]"))
            .isPhotoPost)
    }

    @Test
    fun pictureFileNames() {
        assertEquals("Cafe_7000000000000000002_1.jpg", TikTok.pictureFileName("Café", "7000000000000000002", 0, 3, "jpg"))
        assertEquals("123_07.webp", TikTok.pictureFileName(null, "123", 6, 16, "webp"))
        assertEquals("someone_123_16.png", TikTok.pictureFileName("someone", "123", 15, 16, "png"))
    }
}
