package io.github.brandart1.grabbit

import android.util.Log
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Network side of Instagram posts (requests described in [Instagram]). No login: the
 * cookies Instagram hands out (csrftoken etc.) live in memory for one extraction only
 * and are never stored. A post that was read is kept in memory for 30 minutes
 * ([TimedCache]), so the Grab page's info and the download that follows ask Instagram
 * only once (it rate-limits anonymous requests).
 */
object InstagramClient {
    private const val TAG = "GrabbitInstagram"
    private const val CACHE_MS = 30L * 60 * 1000
    private val cache = TimedCache<String, Instagram.Post>(CACHE_MS, 16)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** Cookies of one extraction (in memory, thrown away afterwards). */
    private class MemoryCookies : CookieJar {
        private val cookies = mutableListOf<Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) {
                this.cookies.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                this.cookies += c
            }
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            return cookies.filter { it.expiresAt > now && it.matches(url) }
        }

        @Synchronized
        fun value(name: String): String? = cookies.lastOrNull { it.name == name }?.value
    }

    /**
     * Blocking. The post behind [url] (a `/p/` link). Throws [Instagram.InstagramException]
     * (login_required, private, unavailable, unsupported) or IOException (network).
     * [onCall] gets each running call (null when it is over), so a cancel can abort it.
     *
     * Order: the hidden WebView ([InstagramWebView], with [context]) first, because the
     * phone's plain requests got only "login required" in the 2.0.0-alpha.7 test (no
     * browser TLS fingerprint, which yt-dlp itself needs curl-cffi for); then the
     * native requests ([fetch]) when the WebView is missing, timed out or found nothing,
     * but not after it saw Instagram's login page (they would see it too). Posts are
     * read one at a time, so the Grab page's info and the download that follows share
     * one page load through the cache.
     */
    fun post(
        url: String,
        onCall: (Call?) -> Unit = {},
        context: android.content.Context? = null,
        cancelled: () -> Boolean = { false },
    ): Instagram.Post {
        val shortcode = Instagram.postShortcode(url)
            ?: throw Instagram.InstagramException("unsupported", "Not an Instagram post link")
        cache.get(shortcode, System.currentTimeMillis())?.let { return it }
        synchronized(this) {
            cache.get(shortcode, System.currentTimeMillis())?.let {
                Log.i(TAG, "post: read meanwhile, from the cache")
                return it
            }
            val t = Timing.now()
            var webError: Throwable? = null
            if (context != null) {
                try {
                    val post = InstagramWebView.read(context, shortcode, cancelled)
                    if (post.items.isEmpty()) throw Instagram.InstagramException("unsupported", "No pictures or videos in this post")
                    Timing.log("instagram-post", t, "via=webview items=${post.items.size} images=${post.imageCount}")
                    cache.put(shortcode, post, System.currentTimeMillis())
                    return post
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Throwable) {
                    if (cancelled()) throw InterruptedException("cancelled")
                    webError = e
                    val code = (e as? Instagram.InstagramException)?.code
                    Log.i(TAG, "post: webview gave up (${code ?: e.javaClass.simpleName})")
                    if (code == "login_required" && e.message == Instagram.LOGIN_PAGE_MESSAGE) throw e
                    if (code == "unavailable") throw e
                }
            }
            Log.i(TAG, "post: native requests")
            val post = try {
                fetch(shortcode, onCall)
            } catch (e: Throwable) {
                if (e is InterruptedException || cancelled()) throw e
                Log.i(TAG, "post: native requests gave up (${(e as? Instagram.InstagramException)?.code ?: e.javaClass.simpleName})")
                // The WebView's reason is the more telling one, unless it had none.
                val w = webError
                if (w is Instagram.InstagramException) throw w
                throw e
            }
            Timing.log("instagram-post", t, "via=native items=${post.items.size} images=${post.imageCount}")
            cache.put(shortcode, post, System.currentTimeMillis())
            return post
        }
    }

    private fun fetch(shortcode: String, onCall: (Call?) -> Unit): Instagram.Post {
        val mediaId = Instagram.mediaId(shortcode)
            ?: throw Instagram.InstagramException("unsupported", "Not an Instagram post link")
        val jar = MemoryCookies()
        val http = client.newBuilder().cookieJar(jar).build()
        val postUrl = "${Instagram.BASE}/p/$shortcode/"

        // 1. Home page: the LSD token and the first cookies.
        val lsd = run(http, page("${Instagram.BASE}/"), onCall) { r -> Instagram.lsdToken(r.body?.string() ?: "") }

        // 2. May the post be shown without a login? Also sets csrftoken.
        val rulingRequest = Request.Builder().url(Instagram.rulingUrl(mediaId)).headers(Instagram.apiHeaders()).build()
        val ruling = runCatching {
            run(http, rulingRequest, onCall) { r -> r.body?.string() ?: "" }
        }.getOrElse { if (it is InterruptedException) throw it else "" } // not fatal, as in yt-dlp
        val rulingError = Instagram.rulingError(ruling)
        // yt-dlp goes on without a granted csrftoken; only a stated reason stops here
        // after the other two ways found nothing (see below).
        val csrf = jar.value("csrftoken").takeIf { rulingError == null }

        var gated = false
        // 3. The GraphQL query of Instagram's logged-out web page.
        if (lsd != null) {
            val form = FormBody.Builder().apply {
                Instagram.graphqlForm(lsd, mediaId).forEach { (k, v) -> add(k, v) }
            }.build()
            val request = Request.Builder().url("${Instagram.BASE}/api/graphql")
                .headers(Instagram.graphqlHeaders(csrf, lsd, postUrl))
                .post(form).build()
            val found = runCatching {
                run(http, request, onCall) { r -> Instagram.findInJson(r.body?.string() ?: "") }
            }.getOrElse { e ->
                if (e is InterruptedException) throw e
                Log.w(TAG, "graphql failed: ${e.javaClass.simpleName}")
                Instagram.Found.Nothing
            }
            when (found) {
                is Instagram.Found.Media -> return parsed(found.media, shortcode)
                Instagram.Found.Gated -> gated = true
                Instagram.Found.Nothing -> {}
            }
        }

        rulingError?.let { throw it }
        if (Instagram.isPrivateShortcode(shortcode)) {
            throw Instagram.InstagramException("private", "This post is only visible to its account's followers")
        }

        // 4. The post page; its embedded JSON may hold the same object.
        val found = run(http, page(postUrl), onCall) { r ->
            if (Instagram.isLoginRedirect(r.request.url.encodedPath)) {
                throw Instagram.InstagramException(
                    "login_required",
                    "Instagram redirected to its login page (too many posts opened without a login)",
                )
            }
            Instagram.findInPage(r.body?.string() ?: "")
        }
        when (found) {
            is Instagram.Found.Media -> return parsed(found.media, shortcode)
            Instagram.Found.Gated -> gated = true
            Instagram.Found.Nothing -> {}
        }
        throw Instagram.InstagramException(
            "login_required",
            if (gated) "Instagram shows this post only to logged-in users"
            else "Instagram sent no post data without a login (the post may be private, or Instagram is limiting requests)",
        )
    }

    private fun parsed(media: org.json.JSONObject, shortcode: String): Instagram.Post {
        val post = Instagram.parse(media, shortcode)
        if (post.items.isEmpty()) throw Instagram.InstagramException("unsupported", "No pictures or videos in this post")
        return post
    }

    private fun page(url: String) = Request.Builder().url(url)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .build()

    private fun Request.Builder.headers(map: Map<String, String>) = apply {
        map.forEach { (k, v) -> header(k, v) }
    }

    /** One request with the browser User-Agent; HTTP errors become error codes. */
    private fun <T> run(http: OkHttpClient, request: Request, onCall: (Call?) -> Unit, read: (Response) -> T): T {
        val call = http.newCall(request.newBuilder().header("User-Agent", Instagram.USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9").build())
        onCall(call)
        try {
            call.execute().use { r ->
                when (r.code) {
                    in 200..299 -> return read(r)
                    401, 403, 429 -> throw Instagram.InstagramException(
                        "login_required", "Instagram refused the request without a login (HTTP ${r.code})",
                    )
                    404, 410 -> throw Instagram.InstagramException("unavailable", "Instagram: HTTP ${r.code}")
                    else -> throw IOException("Instagram: HTTP ${r.code}")
                }
            }
        } finally {
            onCall(null)
        }
    }

    /**
     * Blocking. Downloads one item of a post to [dest] (through a .part file). Only
     * Instagram's media hosts over https; [onBytes] gets (bytes so far, total or 0).
     */
    fun download(
        url: String, dest: File, calls: MutableSet<Call>, cancelled: () -> Boolean, onBytes: (Long, Long) -> Unit,
    ) {
        val parsed = url.toHttpUrlOrNull() ?: throw IOException("bad media URL")
        if (!parsed.isHttps || !Instagram.isMediaHost(parsed.host)) throw IOException("unexpected media host")
        val call = client.newCall(
            Request.Builder().url(parsed)
                .header("User-Agent", Instagram.USER_AGENT)
                .header("Referer", "${Instagram.BASE}/")
                .build()
        )
        calls.add(call)
        if (cancelled()) call.cancel()
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            call.execute().use { r ->
                if (r.code == 403 || r.code == 410) {
                    throw Instagram.InstagramException("unavailable", "Instagram's media link expired (HTTP ${r.code})")
                }
                if (!r.isSuccessful) throw IOException("media HTTP ${r.code}")
                val body = r.body ?: throw IOException("empty media response")
                val total = body.contentLength().coerceAtLeast(0)
                var done = 0L
                onBytes(0, total)
                body.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            if (cancelled()) throw InterruptedException("cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            onBytes(done, total)
                        }
                    }
                }
                if (done == 0L) throw IOException("empty media file")
                if (total > 0 && done != total) throw IOException("incomplete download ($done of $total)")
            }
            dest.delete()
            if (!part.renameTo(dest)) throw IOException("could not move the download")
        } catch (e: Throwable) {
            part.delete()
            throw e
        } finally {
            calls.remove(call)
        }
    }
}
