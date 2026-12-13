package io.github.brandart1.grabbit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONTokener
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Instagram posts through a hidden WebView: Instagram refuses the phone's plain OkHttp
 * requests (2.0.0-alpha.7 phone test: "needs a login"; its TLS fingerprint isn't a
 * browser's), but answers a real Chromium that runs its JavaScript. No login and no
 * window: the WebView is created on the main looper with the application context
 * (works from the service), laid out off-screen at phone size, and loads
 * `https://www.instagram.com/p/<shortcode>/`. Every [POLL_MS] a page script
 * ([PAGE_SCRIPT]) reports the page's JSON `<script>` tags and the page's own XHR/fetch
 * answers (caught by [HOOK_SCRIPT], injected at document start) that mention the
 * post, plus the post's `<img>`/`<video>`; [Instagram.checkPage] finds the post in
 * them (same parser as the native path). The DOM pictures are only used when no JSON
 * turned up [DOM_AFTER_MS] after the page loaded.
 *
 * User agent: WebView's own, minus the WebView markers ("; wv", "Version/4.0",
 * "Build/…"), i.e. what Chrome on this phone sends ([Instagram.chromeUserAgent]); a
 * desktop UA would get the desktop page and wouldn't match the TLS/JS fingerprint.
 * The `X-Requested-With: <package>` header is switched off where WebView allows it.
 *
 * Privacy: one page at a time; afterwards the WebView is destroyed and the app's
 * WebView cookies, web storage and cache are cleared (Grabbit has no other WebView),
 * so nothing from Instagram stays on the phone and every grab looks like a first
 * visit (like yt-dlp, which also starts without cookies). Images are not loaded.
 * Log lines (tag GrabbitInstagram) name steps and counts only, never links.
 */
object InstagramWebView {
    private const val TAG = "GrabbitInstagram"
    const val TIMEOUT_MS = 20_000L
    private const val POLL_MS = 700L
    private const val DOM_AFTER_MS = 5_000L
    /** Polls start this long after the load began even if the page never says "finished". */
    private const val POLL_WITHOUT_FINISH_MS = 4_000L
    private const val WIDTH = 1080
    private const val HEIGHT = 2280

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    /** No usable WebView on this phone (missing or disabled WebView package). */
    class Unavailable(message: String, cause: Throwable?) : IOException(message, cause)

    /** Catches the page's own XHR/fetch answers that may hold the post (document start). */
    const val HOOK_SCRIPT = """(function(){
  if (window.__grabbitCaptured) return;
  var store = window.__grabbitCaptured = [];
  var re = /xdt_api__v1__media__shortcode__web_info|xig_polaris_media|shortcode_media|carousel_media|image_versions2|video_versions/;
  function keep(t) {
    try {
      if (typeof t === 'string' && t.length < 8000000 && re.test(t)) {
        store.push(t);
        if (store.length > 30) store.shift();
      }
    } catch (e) {}
  }
  try {
    var send = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.send = function () {
      var x = this;
      try {
        x.addEventListener('load', function () {
          try { if (!x.responseType || x.responseType === 'text') keep(x.responseText); } catch (e) {}
        });
      } catch (e) {}
      return send.apply(this, arguments);
    };
  } catch (e) {}
  try {
    if (window.fetch) {
      var f = window.fetch;
      window.fetch = function () {
        var p = f.apply(this, arguments);
        try {
          p.then(function (r) { try { r.clone().text().then(keep, function () {}); } catch (e) {} }, function () {});
        } catch (e) {}
        return p;
      };
    }
  } catch (e) {}
})();"""

    /** Reports the page as JSON (see [Instagram.checkPage]); `%CODE%` = the shortcode as a JS string. */
    private const val PAGE_SCRIPT = """(function (code) {
  var keys = ['xdt_api__v1__media__shortcode__web_info', 'xig_polaris_media', 'shortcode_media',
              'carousel_media', 'image_versions2', 'video_versions'];
  function rel(t) {
    if (!t || t.indexOf(code) < 0) return false;
    for (var i = 0; i < keys.length; i++) if (t.indexOf(keys[i]) >= 0) return true;
    return false;
  }
  var out = { path: location.pathname, loginForm: !!document.querySelector('input[name="username"]'),
              notFound: false, scripts: [], captured: [], dom: [] };
  var ss = document.querySelectorAll('script[type="application/json"]');
  for (var i = 0; i < ss.length; i++) { var t = ss[i].textContent; if (rel(t)) out.scripts.push(t); }
  var g = window.__grabbitCaptured || [];
  for (var j = 0; j < g.length; j++) if (rel(g[j])) out.captured.push(g[j]);
  try {
    var text = document.body ? (document.body.innerText || '').slice(0, 4000) : '';
    out.notFound = /page isn.t available|page not found/i.test(text);
  } catch (e) {}
  var root = document.querySelector('article') || document.querySelector('main');
  if (root) {
    var imgs = root.querySelectorAll('img');
    for (var k = 0; k < imgs.length; k++) {
      var im = imgs[k];
      out.dom.push({ type: 'image', src: im.getAttribute('src') || '', srcset: im.getAttribute('srcset') || '',
        width: parseInt(im.getAttribute('width')) || im.naturalWidth || 0,
        height: parseInt(im.getAttribute('height')) || im.naturalHeight || 0, alt: im.getAttribute('alt') || '' });
    }
    var vs = root.querySelectorAll('video');
    for (var m = 0; m < vs.length; m++) {
      var v = vs[m];
      out.dom.push({ type: 'video', src: v.currentSrc || v.getAttribute('src') || '', width: v.videoWidth || 0,
        height: v.videoHeight || 0 });
    }
  }
  return JSON.stringify(out);
})(%CODE%)"""

    /** Mutable state of one page load, written on the main thread. */
    private class Page {
        @Volatile var startedAt = 0L
        @Volatile var finishedAt = 0L
        /** Network error of the main document (e.g. offline). */
        @Volatile var mainError: String? = null
        @Volatile var mainHttp = 0
        @Volatile var webView: WebView? = null
    }

    /**
     * Blocking, not on the main thread. The post [shortcode] as the page shows it.
     * Throws [Instagram.InstagramException] (login_required, unavailable), [Unavailable]
     * (no WebView), IOException (network, timeout), InterruptedException ([cancelled]).
     */
    fun read(context: Context, shortcode: String, cancelled: () -> Boolean, timeoutMs: Long = TIMEOUT_MS): Instagram.Post {
        check(Looper.myLooper() != Looper.getMainLooper()) { "InstagramWebView.read on the main thread" }
        require(shortcode.matches(Regex("[A-Za-z0-9_-]+"))) { "bad shortcode" }
        synchronized(lock) {
            val app = context.applicationContext
            val page = Page()
            val t = Timing.now()
            try {
                create(app, page, "${Instagram.BASE}/p/$shortcode/")
                Log.i(TAG, "webview: loading the post page")
                return poll(page, shortcode, cancelled, timeoutMs)
            } finally {
                destroy(page)
                Timing.log("instagram-webview", t)
            }
        }
    }

    private fun onMain(timeoutMs: Long = 5_000, block: () -> Unit) {
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        main.post {
            try { block() } catch (e: Throwable) { failure.set(e) } finally { done.countDown() }
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw IOException("main thread busy")
        failure.get()?.let { throw it }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(app: Context, page: Page, url: String) {
        try {
            onMain(10_000) {
                val wv = WebView(app)
                page.webView = wv
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    // The picture links are in the page; the pictures themselves aren't needed.
                    blockNetworkImage = true
                    loadsImagesAutomatically = false
                    mediaPlaybackRequiresUserGesture = true
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    allowFileAccess = false
                    allowContentAccess = false
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    userAgentString = Instagram.chromeUserAgent(WebSettings.getDefaultUserAgent(app))
                }
                if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(wv.settings, emptySet())
                }
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(wv, false)
                }
                val hooked = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                if (hooked) {
                    WebViewCompat.addDocumentStartJavaScript(wv, HOOK_SCRIPT, setOf(Instagram.BASE))
                }
                Log.i(TAG, "webview: created (document-start hook ${if (hooked) "on" else "off, late inject"})")
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        !Instagram.isWebViewAllowed(request.url.scheme, request.url.host)

                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        if (!hooked) view.evaluateJavascript(HOOK_SCRIPT, null)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        if (page.finishedAt == 0L) {
                            page.finishedAt = SystemClock.elapsedRealtime()
                            Log.i(TAG, "webview: page finished (${Instagram.pathKind(url?.let { Uri.parse(it).path })})")
                        }
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) {
                            page.mainError = "${error.errorCode}"
                            Log.w(TAG, "webview: page failed to load (error ${error.errorCode})")
                        }
                    }

                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                        if (request.isForMainFrame) {
                            page.mainHttp = response.statusCode
                            Log.w(TAG, "webview: page answered HTTP ${response.statusCode}")
                        }
                    }
                }
                // Phone size, so the page lays out (and lazy parts load) as on a screen.
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, WIDTH, HEIGHT)
                wv.onResume()
                wv.resumeTimers()
                page.startedAt = SystemClock.elapsedRealtime()
                wv.loadUrl(url, mapOf("Accept-Language" to "en-US,en;q=0.9"))
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            // e.g. AndroidRuntimeException "MissingWebViewPackageException".
            Log.w(TAG, "webview: not available (${e.javaClass.simpleName})")
            throw Unavailable("No WebView on this phone", e)
        }
    }

    private fun evaluate(page: Page, script: String): String? {
        val result = AtomicReference<String?>()
        val done = CountDownLatch(1)
        main.post {
            val wv = page.webView
            if (wv == null) done.countDown() else wv.evaluateJavascript(script) { r ->
                result.set(r)
                done.countDown()
            }
        }
        if (!done.await(5, TimeUnit.SECONDS)) return null
        // evaluateJavascript hands back a JSON value; the script returns a string.
        return result.get()?.let { runCatching { JSONTokener(it).nextValue() as? String }.getOrNull() }
    }

    private fun poll(page: Page, shortcode: String, cancelled: () -> Boolean, timeoutMs: Long): Instagram.Post {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val script = PAGE_SCRIPT.replace("%CODE%", "'$shortcode'")
        var last: Instagram.PageCheck? = null
        var polls = 0
        while (true) {
            if (cancelled()) throw InterruptedException("cancelled")
            val now = SystemClock.elapsedRealtime()
            if (now > deadline) break
            page.mainError?.let { throw IOException("Instagram's page didn't load (error $it)") }
            when (page.mainHttp) {
                404, 410 -> throw Instagram.InstagramException("unavailable", "Instagram: HTTP ${page.mainHttp}")
                401, 403, 429 -> throw Instagram.InstagramException(
                    "login_required", "Instagram refused the page without a login (HTTP ${page.mainHttp})",
                )
            }
            val loaded = page.finishedAt > 0 || now - page.startedAt > POLL_WITHOUT_FINISH_MS
            if (loaded) {
                val report = evaluate(page, script)
                if (report != null) {
                    polls++
                    val since = if (page.finishedAt > 0) now - page.finishedAt else now - page.startedAt
                    val c = Instagram.checkPage(report, shortcode, allowDom = since > DOM_AFTER_MS)
                    if (last == null || c.scripts != last.scripts || c.captured != last.captured || c.domItems != last.domItems) {
                        Log.i(TAG, "webview: poll $polls scripts=${c.scripts} xhr=${c.captured} dom=${c.domItems} loginHint=${c.loginHint}")
                    }
                    last = c
                    c.post?.let { post ->
                        Log.i(TAG, "webview: found the post via ${c.via} items=${post.items.size} images=${post.imageCount}")
                        return post
                    }
                    if (c.loginWall) {
                        Log.i(TAG, "webview: login page")
                        throw Instagram.InstagramException("login_required", Instagram.LOGIN_PAGE_MESSAGE)
                    }
                    if (c.gone) {
                        Log.i(TAG, "webview: post not available")
                        throw Instagram.InstagramException("unavailable", "Instagram says this post isn't available")
                    }
                }
            }
            Thread.sleep(POLL_MS)
        }
        Log.i(TAG, "webview: timeout after $polls polls (loaded=${page.finishedAt > 0}, loginHint=${last?.loginHint})")
        if (page.finishedAt == 0L && last == null) throw IOException("Instagram's page didn't load in time")
        throw Instagram.InstagramException(
            "login_required",
            if (last?.loginHint == true) "Instagram shows this post only to logged-in users"
            else "Instagram's page showed no post data (the post may be private, or Instagram is limiting requests)",
        )
    }

    private fun destroy(page: Page) {
        runCatching {
            onMain {
                page.webView?.apply {
                    stopLoading()
                    clearCache(true)
                    clearHistory()
                    destroy()
                }
                page.webView = null
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                WebStorage.getInstance().deleteAllData()
            }
            Log.i(TAG, "webview: destroyed, cookies/storage/cache cleared")
        }.onFailure { Log.w(TAG, "webview: cleanup failed (${it.javaClass.simpleName})") }
    }
}
