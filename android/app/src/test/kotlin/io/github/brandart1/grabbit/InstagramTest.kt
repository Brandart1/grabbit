package io.github.brandart1.grabbit

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Instagram post parsing against made-up fixtures shaped like Instagram's answers
 * (src/test/resources/instagram/: no real posts, accounts or URLs).
 */
class InstagramTest {
    private fun text(name: String) = javaClass.classLoader!!.getResource("instagram/$name")!!.readText()

    private fun media(name: String): JSONObject =
        (Instagram.findInJson(text(name)) as Instagram.Found.Media).media

    @Test
    fun links() {
        assertEquals("DExAmPlE01a", Instagram.postShortcode("https://www.instagram.com/p/DExAmPlE01a/?img_index=1"))
        assertEquals("DExAmPlE01a", Instagram.postShortcode("https://instagram.com/example.user/p/DExAmPlE01a"))
        assertNull(Instagram.postShortcode("https://www.instagram.com/reel/DExAmPlE01a/"))
        assertNull(Instagram.postShortcode("https://www.instagram.com/tv/DExAmPlE01a/"))
        assertNull(Instagram.postShortcode("https://example.com/p/DExAmPlE01a/"))
    }

    @Test
    fun mediaIdLikeYtDlp() {
        // yt-dlp's _id_to_pk on its own test post shortcode.
        assertEquals("482584233761418119", Instagram.mediaId("aye83DjauH"))
        assertEquals("0", Instagram.mediaId("A"))
        assertEquals("63", Instagram.mediaId("_"))
        assertEquals("64", Instagram.mediaId("BA"))
        // Private posts: shortcode + 28 characters; those are dropped.
        val long = "aye83DjauH" + "x".repeat(28)
        assertEquals("482584233761418119", Instagram.mediaId(long))
        assertTrue(Instagram.isPrivateShortcode(long))
        assertFalse(Instagram.isPrivateShortcode("aye83DjauH"))
        assertNull(Instagram.mediaId("abc!"))
        // 11-character shortcodes go past 64 bits' worth of base-64 digits.
        assertEquals("73786976294838206463", Instagram.mediaId("___________"))
    }

    @Test
    fun lsdToken() {
        assertEquals("AdTestLsdToken123", Instagram.lsdToken(text("home.html")))
        assertEquals("AdInlineToken456", Instagram.lsdToken(text("home_inline.html")))
        assertNull(Instagram.lsdToken("<html></html>"))
    }

    @Test
    fun requestShape() {
        val form = Instagram.graphqlForm("LSD1", "123")
        assertEquals("27130156389949648", form["doc_id"])
        assertEquals("{\"media_id\":\"123\"}", form["variables"])
        assertEquals("PolarisLoggedOutDesktopWWWPostRootContentQuery", form["fb_api_req_friendly_name"])
        assertEquals("RelayModern", form["fb_api_caller_class"])
        assertEquals("LSD1", form["lsd"])
        assertEquals("true", form["server_timestamps"])
        val headers = Instagram.graphqlHeaders("tok", "LSD1", "https://www.instagram.com/p/x/")
        assertEquals("936619743392459", headers["X-IG-App-ID"])
        assertEquals("359341", headers["X-ASBD-ID"])
        assertEquals("0", headers["X-IG-WWW-Claim"])
        assertEquals("tok", headers["X-CSRFToken"])
        assertEquals("LSD1", headers["X-FB-LSD"])
        assertEquals("XMLHttpRequest", headers["X-Requested-With"])
        assertEquals("https://www.instagram.com/p/x/", headers["Referer"])
        assertFalse(Instagram.graphqlHeaders(null, "L", "r").containsKey("X-CSRFToken"))
        assertEquals(
            "https://www.instagram.com/api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=42",
            Instagram.rulingUrl("42"),
        )
    }

    @Test
    fun ruling() {
        assertNull(Instagram.rulingError("""{"title":"","description":"","status":"ok"}"""))
        assertNull(Instagram.rulingError("not json"))
        assertEquals("login_required",
            Instagram.rulingError("""{"title":"Restricted Video","description":"You must be 18","status":"fail"}""")?.code)
        assertEquals("unavailable",
            Instagram.rulingError("""{"title":"Post isn't available","description":"","status":"fail"}""")?.code)
        assertEquals("private",
            Instagram.rulingError("""{"title":"This account is private","description":"","status":"fail"}""")?.code)
    }

    @Test
    fun carouselOfPicturesAndAVideo() {
        val post = Instagram.parse(media("graphql_carousel.json"), "fallback")
        assertEquals("DExAmPlE01a", post.shortcode)
        assertEquals("Sunny day at the lake ☀️", post.caption)
        assertEquals("example.user", post.username)
        assertEquals(listOf(Instagram.Type.IMAGE, Instagram.Type.VIDEO, Instagram.Type.IMAGE), post.items.map { it.type })
        assertEquals(2, post.imageCount)
        assertEquals(1, post.videoCount)
        assertTrue(post.hasImages)
        // Largest candidate, wherever it is in the list.
        val first = post.items[0]
        assertTrue(first.url, first.url.contains("a1_1080.jpg"))
        assertEquals(1080, first.width)
        assertEquals(1350, first.height)
        // The smallest picture at least 320 wide as thumbnail.
        assertTrue(first.thumbnailUrl!!.contains("a1_320.jpg"))
        // Video: most pixels, the first of equals.
        val video = post.items[1]
        assertTrue(video.url, video.url.endsWith("a2_720.mp4?efg=x"))
        assertEquals(720, video.width)
        assertTrue(video.thumbnailUrl!!.contains("a2_360.jpg"))
    }

    @Test
    fun singlePictureAndSingleVideo() {
        val image = Instagram.parse(media("graphql_image.json"), "x")
        assertEquals(1, image.items.size)
        assertEquals(Instagram.Type.IMAGE, image.items[0].type)
        assertNull(image.caption)
        assertEquals("Post by @example.user", image.title)

        val video = Instagram.parse(media("graphql_video.json"), "x")
        assertEquals(listOf(Instagram.Type.VIDEO), video.items.map { it.type })
        assertFalse(video.hasImages)
        assertEquals("Just a clip", video.caption)
        assertEquals("Just a clip", video.title)
    }

    @Test
    fun olderGraphqlShape() {
        val post = Instagram.parse(media("graphql_legacy_sidecar.json"), "x")
        assertEquals("DExAmPlE04d", post.shortcode)
        assertEquals("Old shape", post.caption)
        assertEquals("example.user", post.username)
        assertEquals(listOf(Instagram.Type.IMAGE, Instagram.Type.VIDEO), post.items.map { it.type })
        assertTrue(post.items[0].url.endsWith("l1_1080.jpg"))
        assertTrue(post.items[1].url.endsWith("l2.mp4"))
        assertEquals(640, post.items[1].width)
    }

    @Test
    fun gatedAndEmptyAnswers() {
        assertEquals(Instagram.Found.Gated, Instagram.findInJson(text("graphql_gated.json")))
        assertEquals(Instagram.Found.Nothing, Instagram.findInJson("<!DOCTYPE html><html></html>"))
        assertEquals(Instagram.Found.Nothing, Instagram.findInJson("""{"data":{}}"""))
        assertEquals(Instagram.Found.Gated, Instagram.findInPage(text("post_page_gated.html")))
        assertEquals(Instagram.Found.Nothing, Instagram.findInPage(text("post_page_empty.html")))
        // Facebook-style JSON prefix.
        assertTrue(Instagram.findInJson("for (;;);" + text("graphql_image.json")) is Instagram.Found.Media)
    }

    @Test
    fun postPageFallback() {
        val found = Instagram.findInPage(text("post_page.html"))
        assertTrue(found is Instagram.Found.Media)
        val post = Instagram.parse((found as Instagram.Found.Media).media, "x")
        assertEquals("DExAmPlE02b", post.shortcode)
        assertEquals(1, post.imageCount)
    }

    @Test
    fun loginRedirect() {
        assertTrue(Instagram.isLoginRedirect("/accounts/login/"))
        assertTrue(Instagram.isLoginRedirect("/"))
        assertFalse(Instagram.isLoginRedirect("/p/DExAmPlE01a/"))
    }

    @Test
    fun mediaHosts() {
        assertTrue(Instagram.isMediaHost("scontent-xx1-1.cdninstagram.com"))
        assertTrue(Instagram.isMediaHost("instagram.fxyz1-1.fna.fbcdn.net"))
        assertFalse(Instagram.isMediaHost("cdninstagram.com.example.org"))
        assertFalse(Instagram.isMediaHost("example.com"))
    }

    @Test
    fun fileNames() {
        val post = Instagram.parse(media("graphql_carousel.json"), "x")
        assertEquals("Sunny_day_at_the_lake_1.jpg", Instagram.fileName(post, 0, 3, "jpg"))
        assertEquals("Sunny_day_at_the_lake_3.mp4", Instagram.fileName(post, 2, 3, "mp4"))
        // Padded so the files sort in order.
        assertEquals("Sunny_day_at_the_lake_01.png", Instagram.fileName(post, 0, 12, "png"))
        assertEquals("Sunny_day_at_the_lake_12.png", Instagram.fileName(post, 11, 12, "png"))
        // No caption (or nothing ASCII in it): the shortcode.
        val noCaption = post.copy(caption = null)
        assertEquals("DExAmPlE01a_2.webp", Instagram.fileName(noCaption, 1, 3, "webp"))
        assertEquals("DExAmPlE01a_1.jpg", Instagram.fileName(post.copy(caption = "☀️☀"), 0, 1, "jpg"))
        assertEquals("Cafe_creme_1.jpg", Instagram.fileName(post.copy(caption = "Café crème"), 0, 1, "jpg"))
        assertTrue(Instagram.fileName(post.copy(caption = "x".repeat(200)), 0, 1, "jpg").length <= 60 + 6)
    }

    @Test
    fun infoMap() {
        val post = Instagram.parse(media("graphql_carousel.json"), "x")
        val info = Instagram.infoMap(post)
        assertEquals("Sunny day at the lake ☀️", info["title"])
        assertNull(info["durationMs"])
        assertEquals(2, info["imageCount"])
        assertEquals(1, info["videoCount"])
        assertNotNull(info["thumbnailUrl"])
        assertEquals(false, info["isLive"])
    }

    @Test
    fun timedCache() {
        val cache = TimedCache<String, Int>(1000, 2)
        cache.put("a", 1, 0)
        assertEquals(1, cache.get("a", 1000))
        assertNull(cache.get("a", 1001))
        cache.put("a", 1, 0)
        cache.put("b", 2, 0)
        cache.put("c", 3, 0)
        assertNull("oldest dropped", cache.get("a", 1))
        assertEquals(3, cache.get("c", 1))
        assertNull("clock went back", cache.get("c", -5))
    }

    // ---- images ----

    private fun bytes(vararg b: Int) = ByteArray(16).also { a -> b.forEachIndexed { i, v -> a[i] = v.toByte() } }
    private fun ascii(s: String) = ByteArray(16).also { a -> s.forEachIndexed { i, c -> a[i] = c.code.toByte() } }

    @Test
    fun sniffPictures() {
        assertEquals(ImageFiles.Kind.JPEG, ImageFiles.sniff(bytes(0xff, 0xd8, 0xff, 0xe0)))
        assertEquals(ImageFiles.Kind.PNG, ImageFiles.sniff(bytes(0x89, 'P'.code, 'N'.code, 'G'.code)))
        assertEquals(ImageFiles.Kind.WEBP, ImageFiles.sniff(ascii("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ")))
        assertEquals(ImageFiles.Kind.HEIF, ImageFiles.sniff(ascii("\u0000\u0000\u0000\u0018ftypheic")))
        assertEquals(ImageFiles.Kind.GIF, ImageFiles.sniff(ascii("GIF89a")))
        assertEquals(ImageFiles.Kind.UNKNOWN, ImageFiles.sniff(ByteArray(2)))
    }

    @Test
    fun keepOrConvert() {
        assertTrue(ImageFiles.keepsOriginal(ImageFiles.Kind.JPEG, "jpg"))
        assertFalse(ImageFiles.keepsOriginal(ImageFiles.Kind.WEBP, "jpg"))
        assertFalse(ImageFiles.keepsOriginal(ImageFiles.Kind.JPEG, "png"))
        assertTrue(ImageFiles.keepsOriginal(ImageFiles.Kind.PNG, "png"))
        assertFalse(ImageFiles.keepsOriginal(ImageFiles.Kind.JPEG, "webp"))
        assertTrue(ImageFiles.keepsOriginal(ImageFiles.Kind.WEBP, "webp"))
        assertEquals("jpg", ImageFiles.extension("jpg"))
        assertEquals("png", ImageFiles.extension("png"))
        assertEquals("webp", ImageFiles.extension("webp"))
    }

    /** Applies [o] the way ImageConverter does: mirror left-right first, then rotate clockwise. */
    private fun apply(grid: List<List<Int>>, o: ImageFiles.Orientation): List<List<Int>> {
        var g = if (o.mirror) grid.map { it.reversed() } else grid
        repeat(o.degrees / 90) { g = rotateCw(g) }
        return g
    }

    private fun rotateCw(g: List<List<Int>>) = g[0].indices.map { c -> g.indices.reversed().map { r -> g[r][c] } }
    private fun transpose(g: List<List<Int>>) = g[0].indices.map { c -> g.indices.map { r -> g[r][c] } }

    @Test
    fun exifOrientationsTurnUpright() {
        // Stored 2×3 picture; what the EXIF value says it looks like upright (EXIF 2.3, table of Orientation).
        val stored = listOf(listOf(1, 2, 3), listOf(4, 5, 6))
        val expected = mapOf(
            1 to stored,
            2 to stored.map { it.reversed() },
            3 to stored.reversed().map { it.reversed() },
            4 to stored.reversed(),
            5 to transpose(stored),
            6 to rotateCw(stored),
            7 to rotateCw(rotateCw(transpose(stored))),
            8 to rotateCw(rotateCw(rotateCw(stored))),
        )
        for ((exif, upright) in expected) {
            assertEquals("EXIF $exif", upright, apply(stored, ImageFiles.orientation(exif)))
        }
        assertEquals(ImageFiles.Orientation(0, false), ImageFiles.orientation(0))
    }

    @Test
    fun mimes() {
        assertEquals("image/jpeg", Formats.mimeFor(File("a_1.jpg")))
        assertEquals("image/png", Formats.mimeFor(File("a_1.PNG")))
        assertEquals("image/webp", Formats.mimeFor(File("a_1.webp")))
        assertEquals("image/jpeg", Formats.commonMime(listOf("image/jpeg", "image/jpeg")))
        assertEquals("image/*", Formats.commonMime(listOf("image/jpeg", "image/png")))
        assertEquals("*/*", Formats.commonMime(listOf("image/jpeg", "video/mp4")))
        assertEquals("video/mp4", Formats.commonMime(listOf("video/mp4")))
    }
}
