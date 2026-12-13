package io.github.brandart1.grabbit

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The hidden-WebView path ([InstagramWebView]): what its page script reports, read by
 * [Instagram.checkPage]. Made-up fixtures shaped like Instagram's post page (the
 * `RelayPrefetchedStreamCache` / `xdt_api__v1__media__shortcode__web_info` shapes that
 * yt-dlp's and gallery-dl's Instagram extractors read); no real posts or accounts.
 */
class InstagramWebPageTest {
    private fun text(name: String) = javaClass.classLoader!!.getResource("instagram/$name")!!.readText()

    private fun report(
        path: String = "/p/DExAmPlE03c/",
        scripts: List<String> = emptyList(),
        captured: List<String> = emptyList(),
        dom: List<JSONObject> = emptyList(),
        loginForm: Boolean = false,
        notFound: Boolean = false,
    ) = JSONObject()
        .put("path", path).put("loginForm", loginForm).put("notFound", notFound)
        .put("scripts", JSONArray(scripts)).put("captured", JSONArray(captured)).put("dom", JSONArray(dom))
        .toString()

    @Test
    fun webInfoInAPageScriptSkippingOtherPosts() {
        val c = Instagram.checkPage(report(scripts = listOf(text("page_web_info.json"))), "DExAmPlE03c", allowDom = false)
        val post = c.post!!
        assertEquals("script", c.via)
        assertEquals("DExAmPlE03c", post.shortcode)
        assertEquals("Three things", post.title)
        assertEquals(listOf(Instagram.Type.IMAGE, Instagram.Type.VIDEO, Instagram.Type.IMAGE), post.items.map { it.type })
        assertTrue(post.items[0].url.contains("c1_1440"))
        assertTrue(post.items[1].url.contains("c2_720.mp4"))
        assertTrue(post.items[1].thumbnailUrl!!.contains("c2_cover"))
        assertEquals(1, c.scripts)
    }

    @Test
    fun findWithShortcodeIgnoresAnotherPostsMedia() {
        val other = Instagram.findInJson(text("xhr_other_post.json"), "DExAmPlE04d")
        assertTrue(other is Instagram.Found.Nothing)
        // Without a shortcode (the native GraphQL answer is about one post only) it is taken.
        assertTrue(Instagram.findInJson(text("xhr_other_post.json")) is Instagram.Found.Media)
    }

    @Test
    fun capturedXhrWithPrefixAndSeveralJsonLines() {
        val c = Instagram.checkPage(
            report(path = "/p/DExAmPlE04d/", captured = listOf(text("xhr_other_post.json"), text("xhr_graphql_stream.txt"))),
            "DExAmPlE04d", allowDom = false,
        )
        assertEquals("xhr", c.via)
        assertEquals(1, c.post!!.imageCount)
        assertEquals("Post by @example.user", c.post!!.title)
    }

    @Test
    fun thePostPageFixtureOfTheNativePathWorksToo() {
        // The data-sjs JSON of a logged-out post page, as the page script hands it over.
        val html = text("post_page.html")
        val json = Regex("<script[^>]*data-sjs>(\\{.+?\\})</script>").findAll(html).map { it.groupValues[1] }.toList()
        val c = Instagram.checkPage(report(path = "/p/DExAmPlE02b/", scripts = json), "DExAmPlE02b", allowDom = false)
        assertEquals(1, c.post!!.imageCount)
    }

    private fun img(srcset: String, alt: String = "Photo by Example", src: String = "") =
        JSONObject().put("type", "image").put("srcset", srcset).put("src", src).put("width", 0).put("height", 0).put("alt", alt)

    @Test
    fun domFallbackOnlyWhenAllowed() {
        val cdn = "https://scontent-xx1-1.cdninstagram.com/v/t51.0-15"
        val dom = listOf(
            img("$cdn/avatar_150.jpg?x=1 150w", alt = "example.user's profile picture"),
            img("$cdn/d1_640.jpg?a=1,2 640w,$cdn/d1_1080.jpg?a=1,2 1080w, $cdn/d1_750.jpg 750w"),
            img("$cdn/d1_640.jpg?b=1 640w,$cdn/d1_1080.jpg?b=2 1080w"), // the same picture again (a cloned slide)
            img("$cdn/tiny_150.jpg 150w"),
            img("https://evil.example.com/x.jpg 1080w"),
            JSONObject().put("type", "video").put("src", "blob:https://www.instagram.com/123"),
            JSONObject().put("type", "video").put("src", "https://scontent-xx1-1.cdninstagram.com/o1/v/v.mp4").put("width", 720).put("height", 1280),
        )
        val waiting = Instagram.checkPage(report(dom = dom), "DExAmPlE03c", allowDom = false)
        assertNull(waiting.post)
        val c = Instagram.checkPage(report(dom = dom), "DExAmPlE03c", allowDom = true)
        assertEquals("dom", c.via)
        val items = c.post!!.items
        assertEquals(2, items.size)
        assertEquals("$cdn/d1_1080.jpg?a=1,2", items[0].url)
        assertEquals(1080, items[0].width)
        assertEquals(Instagram.Type.VIDEO, items[1].type)
        assertEquals("DExAmPlE03c", c.post!!.title)
    }

    @Test
    fun srcset() {
        assertEquals("https://a/b.jpg?x=1,2" to 1080, Instagram.largestInSrcset("https://a/s.jpg 320w, https://a/b.jpg?x=1,2 1080w"))
        assertNull(Instagram.largestInSrcset(""))
    }

    @Test
    fun loginWallGoneAndHints() {
        assertTrue(Instagram.checkPage(report(path = "/accounts/login/"), "x", allowDom = true).loginWall)
        assertTrue(Instagram.checkPage(report(path = "/challenge/abc/"), "x", allowDom = true).loginWall)
        assertTrue(Instagram.checkPage(report(notFound = true), "x", allowDom = true).gone)
        val hint = Instagram.checkPage(report(loginForm = true), "x", allowDom = true)
        assertTrue(hint.loginHint)
        assertFalse(hint.loginWall)
        val gated = Instagram.checkPage(report(scripts = listOf(text("graphql_gated.json"))), "x", allowDom = false)
        assertTrue(gated.loginHint)
        // A login form on a page that has the post (Instagram's "log in" pop-up) doesn't matter.
        val withPopup = Instagram.checkPage(
            report(scripts = listOf(text("page_web_info.json")), loginForm = true), "DExAmPlE03c", allowDom = false,
        )
        assertNotNull(withPopup.post)
        // Garbage from the page script.
        assertNull(Instagram.checkPage("not json", "x", allowDom = true).post)
    }

    @Test
    fun userAgentLooksLikeChrome() {
        val wv = "Mozilla/5.0 (Linux; Android 14; Pixel 7 Build/UQ1A.240205.004; wv) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.39 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.6778.39 Mobile Safari/537.36",
            Instagram.chromeUserAgent(wv),
        )
        val noBuild = "Mozilla/5.0 (Linux; Android 10; K; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.0.0 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
            Instagram.chromeUserAgent(noBuild),
        )
    }

    @Test
    fun navigationAndLogs() {
        assertTrue(Instagram.isWebViewAllowed("https", "www.instagram.com"))
        assertFalse(Instagram.isWebViewAllowed("intent", "www.instagram.com"))
        assertFalse(Instagram.isWebViewAllowed("https", "instagram.com.evil.example"))
        assertFalse(Instagram.isWebViewAllowed("http", "www.instagram.com"))
        assertEquals("post", Instagram.pathKind("/p/abc/"))
        assertEquals("login", Instagram.pathKind("/accounts/login/"))
    }
}
