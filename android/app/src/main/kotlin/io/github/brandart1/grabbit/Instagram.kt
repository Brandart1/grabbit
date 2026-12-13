package io.github.brandart1.grabbit

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.text.Normalizer

/**
 * Instagram posts (`/p/<shortcode>`) on the phone, without login or stored cookies:
 * pure logic here (JVM-tested), the network part is [InstagramClient].
 *
 * The request shape is ported from yt-dlp's `yt_dlp/extractor/instagram.py`
 * (InstagramIE, logged-out path, yt-dlp 2026.12.12; yt-dlp is released under the
 * Unlicense, https://github.com/yt-dlp/yt-dlp). No yt-dlp code was copied; the
 * constants (app id, ASBD id, GraphQL doc_id and query name) and the order of the
 * requests are the same:
 *  1. GET https://www.instagram.com/ → the LSD token (`<script id="__eqmc">` JSON key "l",
 *     else `["LSD",[],{"token":"…"}`) and the first cookies;
 *  2. GET /api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=<media id>
 *     with [apiHeaders] → `csrftoken` cookie; a non-"ok" status carries the reason;
 *  3. POST https://www.instagram.com/api/graphql (form [graphqlForm], headers
 *     [graphqlHeaders]) → `data.xig_polaris_media.if_not_gated_logged_out`, the post in
 *     the shape of Instagram's v1 media API (`carousel_media`, `image_versions2`,
 *     `video_versions`);
 *  4. if that is empty: GET https://www.instagram.com/p/<shortcode>/ and look for the
 *     same object in its `<script data-sjs>` JSON (a redirect to /accounts/login means
 *     Instagram wants a login, usually its anonymous rate limit).
 * yt-dlp's media parsing does not keep pictures; [parse] does (largest candidate).
 */
object Instagram {
    const val APP_ID = "936619743392459"
    const val ASBD_ID = "359341"
    const val DOC_ID = "27130156389949648"
    const val QUERY_NAME = "PolarisLoggedOutDesktopWWWPostRootContentQuery"
    const val BASE = "https://www.instagram.com"

    /** A desktop browser: the GraphQL query is Instagram's logged-out desktop web one. */
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    /** Why a post could not be read; [code] is an error code of the contract. */
    class InstagramException(val code: String, message: String) : IOException(message)

    enum class Type { IMAGE, VIDEO }

    data class Item(
        val type: Type,
        /** The largest picture, or the largest video. */
        val url: String,
        val width: Int,
        val height: Int,
        /** A small picture of the item (a video's cover), for the Grab page. */
        val thumbnailUrl: String?,
    )

    data class Post(
        val shortcode: String,
        /** First line of the caption, if any. */
        val caption: String?,
        val username: String?,
        val items: List<Item>,
    ) {
        val imageCount get() = items.count { it.type == Type.IMAGE }
        val videoCount get() = items.count { it.type == Type.VIDEO }
        val hasImages get() = imageCount > 0

        /** Shown in the app and the history: the caption, else "Post by @user", else the shortcode. */
        val title: String get() = caption ?: username?.let { "Post by @$it" } ?: shortcode
    }

    // ---- links --------------------------------------------------------------------------

    /** The shortcode of a `/p/` link (an Instagram post), else null. */
    fun postShortcode(url: String): String? =
        LinkKind.instagramMedia(url)?.takeIf { it.first == "p" }?.second

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /**
     * The numeric media id of [shortcode] (base 64 with Instagram's alphabet; like
     * yt-dlp's `_id_to_pk`, a shortcode longer than 28 characters, a private post's,
     * loses its last 28). Null if it has other characters.
     */
    fun mediaId(shortcode: String): String? {
        val code = if (shortcode.length > 28) shortcode.dropLast(28) else shortcode
        if (code.isEmpty()) return null
        var n = BigInteger.ZERO
        val base = BigInteger.valueOf(64)
        for (c in code) {
            val digit = ALPHABET.indexOf(c)
            if (digit < 0) return null
            n = n.multiply(base).add(BigInteger.valueOf(digit.toLong()))
        }
        return n.toString()
    }

    /** Private posts have long shortcodes (yt-dlp: shortcode + 28 characters). */
    fun isPrivateShortcode(shortcode: String) = shortcode.length > 28

    // ---- requests -----------------------------------------------------------------------

    private val eqmc = Regex("<script\\b[^>]*\\bid=\"__eqmc\"[^>]*>(\\{.*?\\})</script>", RegexOption.DOT_MATCHES_ALL)
    private val lsdInline = Regex("\\[\"LSD\",\\[],\\{\"token\":\"([^\"]+)\"")

    /** The LSD token from Instagram's home page, or null. */
    fun lsdToken(html: String): String? {
        eqmc.find(html)?.let { m ->
            runCatching { JSONObject(m.groupValues[1]).optString("l") }.getOrNull()
                ?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return lsdInline.find(html)?.groupValues?.get(1)
    }

    fun apiHeaders(): Map<String, String> = linkedMapOf(
        "X-IG-App-ID" to APP_ID,
        "X-ASBD-ID" to ASBD_ID,
        "X-IG-WWW-Claim" to "0",
        "Origin" to BASE,
        "Accept" to "*/*",
    )

    fun rulingUrl(mediaId: String) =
        "$BASE/api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=$mediaId"

    /** [csrf] null: not sent (yt-dlp leaves it out when Instagram didn't grant one). */
    fun graphqlHeaders(csrf: String?, lsd: String, referer: String): Map<String, String> =
        apiHeaders() + linkedMapOf(
            "X-FB-Friendly-Name" to QUERY_NAME,
            "X-FB-LSD" to lsd,
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to referer,
        ) + (if (csrf != null) mapOf("X-CSRFToken" to csrf) else emptyMap())

    fun graphqlForm(lsd: String, mediaId: String): Map<String, String> = linkedMapOf(
        "lsd" to lsd,
        "fb_api_caller_class" to "RelayModern",
        "fb_api_req_friendly_name" to QUERY_NAME,
        "server_timestamps" to "true",
        "variables" to JSONObject().put("media_id", mediaId).toString(),
        "doc_id" to DOC_ID,
    )

    /**
     * The answer of get_ruling_for_content: null when the post may be shown, else the
     * error (yt-dlp: "Restricted Video" means a login is needed).
     */
    fun rulingError(json: String): InstagramException? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (o.optString("status") == "ok") return null
        val text = listOf(o.optString("title"), o.optString("description"))
            .filter { it.isNotBlank() }.joinToString(": ")
        if (text.isEmpty()) return null
        val code = when {
            text.contains("Restricted", ignoreCase = true) -> "login_required"
            else -> Errors.code(text).takeIf { it != "unknown" } ?: "unavailable"
        }
        return InstagramException(code, text)
    }

    /** True for the login page (Instagram's answer when it wants a login or rate-limits). */
    fun isLoginRedirect(path: String) = path.startsWith("/accounts/login") || path == "/" || path.isEmpty()

    // ---- responses ----------------------------------------------------------------------

    /** What Instagram's JSON holds about the post. */
    sealed class Found {
        data class Media(val media: JSONObject) : Found()
        /** `xig_polaris_media` without the logged-out part: only for logged-in users. */
        object Gated : Found()
        object Nothing : Found()
    }

    /**
     * Looks through any JSON value for the post: `xig_polaris_media.if_not_gated_logged_out`
     * (the logged-out web answer), `xdt_api__v1__media__shortcode__web_info.items[0]` (the
     * post page's own query, as gallery-dl reads it), else the older `xdt_shortcode_media` /
     * `shortcode_media`. With [shortcode], also any v1/GraphQL media object whose `code` /
     * `shortcode` is that post (the page holds other posts too, e.g. "more posts"), and
     * objects of the keys above that belong to another post are skipped.
     */
    fun find(json: Any?, shortcode: String? = null): Found {
        var gated = false
        var older: JSONObject? = null
        var matched: JSONObject? = null
        fun mine(o: JSONObject): Boolean {
            if (shortcode == null) return true
            val code = o.optString("code").ifEmpty { o.optString("shortcode") }
            return code.isEmpty() || code == shortcode
        }
        fun walk(v: Any?, depth: Int): JSONObject? {
            if (depth > 96) return null
            when (v) {
                is JSONObject -> {
                    v.optJSONObject("xig_polaris_media")?.let { m ->
                        m.optJSONObject("if_not_gated_logged_out")?.takeIf(::mine)?.let { return it }
                        if (m.optJSONObject("if_not_gated_logged_out") == null) gated = true
                    }
                    v.optJSONObject("xdt_api__v1__media__shortcode__web_info")?.optJSONArray("items")
                        ?.optJSONObject(0)?.takeIf(::mine)?.let { return it }
                    if (older == null) {
                        older = (v.optJSONObject("xdt_shortcode_media") ?: v.optJSONObject("shortcode_media"))
                            ?.takeIf(::mine)
                    }
                    if (matched == null && shortcode != null && isMediaOf(v, shortcode)) matched = v
                    for (key in v.keys()) walk(v.opt(key), depth + 1)?.let { return it }
                }
                is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i), depth + 1)?.let { return it }
            }
            return null
        }
        walk(json, 0)?.let { return Found.Media(it) }
        older?.let { return Found.Media(it) }
        matched?.let { return Found.Media(it) }
        return if (gated) Found.Gated else Found.Nothing
    }

    /** A media object (v1 or GraphQL shape) of the post [shortcode]. */
    private fun isMediaOf(o: JSONObject, shortcode: String): Boolean {
        val code = o.optString("code").ifEmpty { o.optString("shortcode") }
        if (code != shortcode) return false
        return listOf(
            "carousel_media", "image_versions2", "video_versions",
            "edge_sidecar_to_children", "display_resources", "display_url", "video_url",
        ).any { o.has(it) && !o.isNull(it) }
    }

    /** [find] on a response body that should be JSON (Instagram may answer with HTML). */
    fun findInJson(body: String, shortcode: String? = null): Found {
        val text = body.trimStart().removePrefix("for (;;);").trim()
        runCatching { JSONObject(text) }.getOrNull()?.let { return find(it, shortcode) }
        // Relay answers may be several JSON objects, one per line (streamed parts).
        var gated = false
        for (line in text.lineSequence()) {
            val json = runCatching { JSONObject(line.trim()) }.getOrNull() ?: continue
            when (val f = find(json, shortcode)) {
                is Found.Media -> return f
                Found.Gated -> gated = true
                Found.Nothing -> {}
            }
        }
        return if (gated) Found.Gated else Found.Nothing
    }

    private val sjs = Regex("<script\\b[^>]+\\bdata-sjs>(\\{.+?\\})</script>", RegexOption.DOT_MATCHES_ALL)

    /** [find] over the `<script data-sjs>` blocks of a post page. */
    fun findInPage(html: String): Found {
        var gated = false
        for (m in sjs.findAll(html)) {
            val json = runCatching { JSONObject(m.groupValues[1]) }.getOrNull() ?: continue
            when (val f = find(json)) {
                is Found.Media -> return f
                Found.Gated -> gated = true
                Found.Nothing -> {}
            }
        }
        return if (gated) Found.Gated else Found.Nothing
    }

    /**
     * The items of a post. Takes Instagram's v1 media shape (`carousel_media`,
     * `image_versions2.candidates`, `video_versions`) and the older GraphQL shape
     * (`edge_sidecar_to_children`, `display_resources`, `video_url`). Pictures: the
     * candidate with the most pixels; videos: the version with the most pixels (the
     * first of equals, which is Instagram's preferred one).
     */
    fun parse(media: JSONObject, shortcode: String): Post {
        val children = media.optJSONArray("carousel_media")?.objects()
            ?: media.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")?.objects()
                ?.mapNotNull { it.optJSONObject("node") }
        val items = (children?.takeIf { it.isNotEmpty() } ?: listOf(media)).mapNotNull(::item)
        val caption = media.optJSONObject("caption")?.optString("text")
            ?: media.optJSONObject("edge_media_to_caption")?.optJSONArray("edges")
                ?.optJSONObject(0)?.optJSONObject("node")?.optString("text")
        val username = (media.optJSONObject("user") ?: media.optJSONObject("owner"))
            ?.optString("username")?.takeIf { it.isNotBlank() }
        return Post(
            shortcode = media.optString("code").ifEmpty { media.optString("shortcode") }.ifEmpty { shortcode },
            caption = firstLine(caption),
            username = username,
            items = items,
        )
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

    private class Candidate(val url: String, val width: Int, val height: Int) {
        val pixels get() = width.toLong() * height
    }

    private fun httpsUrl(s: String?): String? = s?.takeIf { it.startsWith("https://") || it.startsWith("http://") }

    private fun pictures(o: JSONObject): List<Candidate> {
        val v1 = o.optJSONObject("image_versions2")?.optJSONArray("candidates")?.objects()
            ?.mapNotNull { c -> httpsUrl(c.optString("url"))?.let { Candidate(it, c.optInt("width"), c.optInt("height")) } }
        if (!v1.isNullOrEmpty()) return v1
        val gql = o.optJSONArray("display_resources")?.objects()
            ?.mapNotNull { c -> httpsUrl(c.optString("src"))?.let { Candidate(it, c.optInt("config_width"), c.optInt("config_height")) } }
        if (!gql.isNullOrEmpty()) return gql
        val dims = o.optJSONObject("dimensions")
        return listOfNotNull(httpsUrl(o.optString("display_url"))?.let {
            Candidate(it, dims?.optInt("width") ?: 0, dims?.optInt("height") ?: 0)
        })
    }

    private fun videos(o: JSONObject): List<Candidate> {
        val v1 = o.optJSONArray("video_versions")?.objects()
            ?.mapNotNull { c -> httpsUrl(c.optString("url"))?.let { Candidate(it, c.optInt("width"), c.optInt("height")) } }
        if (!v1.isNullOrEmpty()) return v1
        val dims = o.optJSONObject("dimensions")
        return listOfNotNull(httpsUrl(o.optString("video_url"))?.let {
            Candidate(it, dims?.optInt("width") ?: o.optInt("original_width"), dims?.optInt("height") ?: o.optInt("original_height"))
        })
    }

    private fun largest(list: List<Candidate>): Candidate? =
        list.fold(null as Candidate?) { best, c -> if (best == null || c.pixels > best.pixels) c else best }

    /** The smallest picture at least 320 wide (a light thumbnail), else the largest. */
    private fun thumbnail(list: List<Candidate>): String? =
        list.filter { it.width >= 320 }.minByOrNull { it.pixels }?.url ?: largest(list)?.url

    private fun item(o: JSONObject): Item? {
        val pics = pictures(o)
        val vids = videos(o)
        val video = largest(vids)
        if (video != null) return Item(Type.VIDEO, video.url, video.width, video.height, thumbnail(pics))
        val pic = largest(pics) ?: return null
        return Item(Type.IMAGE, pic.url, pic.width, pic.height, thumbnail(pics))
    }

    private fun firstLine(text: String?): String? =
        text?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }?.take(100)

    // ---- the post page in a WebView ([InstagramWebView]) -----------------------------------

    /**
     * What [InstagramWebView]'s page script reports (JSON, see `InstagramWebView.PAGE_SCRIPT`):
     * `path` (location.pathname), `loginForm` (a username field is on the page),
     * `notFound` ("this page isn't available"), `scripts` (texts of the page's JSON
     * `<script>` tags that mention the shortcode), `captured` (bodies of the page's own
     * XHR/fetch answers that mention it), `dom` (the post's `<img>`/`<video>`: `type`,
     * `src`, `srcset`, `width`, `height`, `alt`).
     */
    data class PageCheck(
        val post: Post?,
        /** Where the post came from: script | xhr | dom. */
        val via: String?,
        /** Instagram sent its login page instead of the post. */
        val loginWall: Boolean,
        val gone: Boolean,
        /** A login form or only the logged-in object: a login wall if nothing else turns up. */
        val loginHint: Boolean,
        val scripts: Int,
        val captured: Int,
        val domItems: Int,
    )

    /**
     * Chrome's user agent from WebView's default one: without "; wv" (WebView's marker),
     * "Version/4.0" and "Build/…" (Chrome on Android sends neither), e.g.
     * "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko)
     * Chrome/131.0.6778.39 Mobile Safari/537.36".
     */
    fun chromeUserAgent(webViewDefault: String): String =
        webViewDefault
            .replace("; wv)", ")")
            .replace("; wv", "")
            .replace(Regex(" Build/[^;)]*"), "")
            .replace(Regex("Version/\\d+(\\.\\d+)* "), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()

    /** Navigations the hidden WebView may follow: Instagram's own https pages only (no app links). */
    fun isWebViewAllowed(scheme: String?, host: String?): Boolean {
        if (scheme != "https" || host == null) return false
        val h = host.lowercase()
        return h == "instagram.com" || h.endsWith(".instagram.com")
    }

    /** For logs (never the link): what kind of page a path is. */
    fun pathKind(path: String?): String = when {
        path == null -> "none"
        path.startsWith("/p/") || path.startsWith("/reel/") -> "post"
        isLoginPath(path) -> "login"
        path == "/" || path.isEmpty() -> "home"
        else -> "other"
    }

    /** The error message when the WebView ended on Instagram's login page. */
    const val LOGIN_PAGE_MESSAGE = "Instagram showed its login page (too many posts opened without a login?)"

    /** Login, challenge and suspension pages: Instagram wants a login (or rate-limits). */
    fun isLoginPath(path: String) =
        listOf("/accounts/login", "/challenge", "/accounts/suspended", "/accounts/emailsignup").any { path.startsWith(it) }

    /**
     * Reads one page report. [allowDom]: also build the post from the page's pictures
     * (only when the JSON never showed up: it misses carousel items that aren't loaded
     * yet and the caption).
     */
    fun checkPage(report: String, shortcode: String, allowDom: Boolean): PageCheck {
        val o = runCatching { JSONObject(report) }.getOrNull()
            ?: return PageCheck(null, null, false, false, false, 0, 0, 0)
        val path = o.optString("path")
        val scripts = o.optJSONArray("scripts")?.strings().orEmpty()
        val captured = o.optJSONArray("captured")?.strings().orEmpty()
        val dom = o.optJSONArray("dom")?.objects().orEmpty().mapNotNull(::domItem).distinctBy { it.url.substringBefore('?') }
        fun result(post: Post?, via: String?, login: Boolean = false, gone: Boolean = false, hint: Boolean = false) =
            PageCheck(post, via, login, gone, hint, scripts.size, captured.size, dom.size)
        if (isLoginPath(path)) return result(null, null, login = true)
        var gated = false
        for ((via, texts) in listOf("script" to scripts, "xhr" to captured)) {
            for (text in texts) {
                when (val f = findInJson(text, shortcode)) {
                    is Found.Media -> {
                        val post = parse(f.media, shortcode)
                        if (post.items.isNotEmpty()) return result(post, via)
                    }
                    Found.Gated -> gated = true
                    Found.Nothing -> {}
                }
            }
        }
        if (o.optBoolean("notFound")) return result(null, null, gone = true)
        if (allowDom && dom.isNotEmpty()) {
            return result(Post(shortcode, null, null, dom), "dom")
        }
        return result(null, null, hint = gated || o.optBoolean("loginForm"))
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { optString(it, null) }

    /**
     * The largest candidate of an `<img srcset>` ("url 640w, url 1080w"); a URL may
     * contain commas, but never whitespace.
     */
    fun largestInSrcset(srcset: String): Pair<String, Int>? =
        Regex("(\\S+)\\s+(\\d+)w").findAll(srcset)
            .map { it.groupValues[1].trimStart(',') to it.groupValues[2].toInt() }
            .filter { it.first.isNotEmpty() }
            .maxByOrNull { it.second }

    private fun domItem(o: JSONObject): Item? {
        fun mediaUrl(s: String?): String? = s?.takeIf { it.startsWith("https://") }
            ?.takeIf { u -> runCatching { java.net.URI(u).host }.getOrNull()?.let(::isMediaHost) == true }
        val w = o.optInt("width")
        val h = o.optInt("height")
        return when (o.optString("type")) {
            "video" -> mediaUrl(o.optString("src"))?.let { Item(Type.VIDEO, it, w, h, null) }
            "image" -> {
                // Avatars ("…'s profile picture") and small thumbnails are not the post.
                if (o.optString("alt").contains("profile picture", ignoreCase = true)) return null
                val best = largestInSrcset(o.optString("srcset"))?.takeIf { mediaUrl(it.first) != null }
                val url = best?.first ?: mediaUrl(o.optString("src")) ?: return null
                val width = best?.second ?: w
                if (width < 320) return null
                val height = if (best != null && w > 0 && h > 0) (best.second.toLong() * h / w).toInt() else h
                Item(Type.IMAGE, url, width, height, url)
            }
            else -> null
        }
    }

    // ---- output ---------------------------------------------------------------------------

    /** Hosts the media URLs may point at (Instagram's and Facebook's CDNs). */
    fun isMediaHost(host: String): Boolean {
        val h = host.lowercase()
        return listOf("cdninstagram.com", "fbcdn.net", "instagram.com").any { h == it || h.endsWith(".$it") }
    }

    /**
     * File name of item [index] (0-based) of [count]: `<title-or-shortcode>_<n>.<ext>`,
     * ASCII only (title ≤ 60 bytes), n from 1, zero-padded to the width of [count] so
     * the files sort in order.
     */
    fun fileName(post: Post, index: Int, count: Int, ext: String): String {
        val ascii = Normalizer.normalize(post.caption ?: "", Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^A-Za-z0-9.\\-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_', '.', '-')
            .take(60)
            .trimEnd('_', '.', '-')
        val base = ascii.takeIf { it.length >= 3 }
            ?: post.shortcode.replace(Regex("[^A-Za-z0-9\\-_]+"), "").take(40).ifEmpty { "post" }
        val n = (index + 1).toString().padStart(count.toString().length, '0')
        return "${base}_$n.$ext"
    }

    /** The `getPostInfo` map (docs/channel-contract.md) for the Grab page. */
    fun infoMap(post: Post): Map<String, Any?> = mapOf(
        "title" to post.title,
        "durationMs" to null,
        "thumbnailUrl" to post.items.firstNotNullOfOrNull { it.thumbnailUrl },
        "previewUrl" to null,
        "previewHeaders" to emptyMap<String, String>(),
        "previewIsHls" to false,
        "isLive" to false,
        "sizes" to emptyMap<String, Long>(),
        "imageCount" to post.imageCount,
        "videoCount" to post.videoCount,
    )
}

/** A small time-limited cache (in memory only), e.g. a post between the Grab page and the download. */
class TimedCache<K, V>(private val ttlMs: Long, private val max: Int) {
    private val map = LinkedHashMap<K, Pair<Long, V>>()

    @Synchronized
    fun get(key: K, now: Long): V? {
        val (time, value) = map[key] ?: return null
        if (now - time > ttlMs || now < time) {
            map.remove(key)
            return null
        }
        return value
    }

    @Synchronized
    fun put(key: K, value: V, now: Long) {
        map.remove(key)
        map[key] = now to value
        while (map.size > max) map.remove(map.keys.first())
    }
}
