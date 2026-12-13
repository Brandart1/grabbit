package io.github.brandart1.grabbit

import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import java.util.concurrent.TimeUnit

/**
 * Network side of the TikTok path: asks the `grabbit-api` Worker for the formats
 * and downloads the chosen files straight from TikTok's CDN (no bytes go through
 * the Worker). Every failure is an exception; the caller then falls back to yt-dlp.
 */
object WorkerClient {
    class WorkerException(message: String) : IOException(message)

    /** Base URL from BuildConfig (`--dart-define=GRABBIT_API=…` at build time; empty = off). */
    val baseUrl: String get() = BuildConfig.GRABBIT_API.trimEnd('/')
    val enabled: Boolean get() = baseUrl.startsWith("https://") || baseUrl.startsWith("http://")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    // The Worker answers in well under a second; anything slow should fall back quickly.
    private val apiClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
    }

    /** Blocking. [onCall] gets the running call so a cancel can abort it. */
    fun resolve(url: String, onCall: (Call?) -> Unit = {}): TikTok.Video {
        val endpoint = "$baseUrl/v1/resolve".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("url", url)
            // This app saves photo posts; without it the Worker calls them unsupported.
            ?.addQueryParameter("images", "1")?.build()
            ?: throw WorkerException("bad Worker URL")
        val call = apiClient.newCall(
            Request.Builder().url(endpoint)
                .header("X-Grabbit-Client", BuildConfig.VERSION_NAME.ifEmpty { "0" }.take(40)
                    .replace(Regex("[^\\w.+-]"), "_"))
                .header("Accept", "application/json")
                .build()
        )
        onCall(call)
        try {
            call.execute().use { r ->
                val body = r.body?.string() ?: ""
                if (!r.isSuccessful) throw WorkerException("Worker HTTP ${r.code}: ${body.take(200)}")
                return TikTok.parse(body)
            }
        } finally {
            onCall(null)
        }
    }

    /**
     * Blocking. Downloads each [jobs] item in parallel (a video-only gear and its sound),
     * each through a .part file and its fallback URLs. The running calls are kept in
     * [calls] so a cancel can abort them. [onBytes] gets (job index, bytes so far, total
     * bytes or 0) from the download threads. The first failure aborts the others and is
     * thrown; a cancel throws InterruptedException.
     */
    fun downloadAll(
        jobs: List<Pair<TikTok.Media, File>>,
        calls: MutableSet<Call>,
        cancelled: () -> Boolean,
        onBytes: (Int, Long, Long) -> Unit,
    ) {
        if (jobs.size == 1) {
            download(jobs[0].first, jobs[0].second, calls, cancelled) { d, t -> onBytes(0, d, t) }
            return
        }
        val failure = AtomicReference<Throwable?>(null)
        val stop = { cancelled() || failure.get() != null }
        val threads = jobs.mapIndexed { i, (media, dest) ->
            thread(name = "tiktok-download-$i") {
                try {
                    download(media, dest, calls, stop) { d, t -> onBytes(i, d, t) }
                } catch (e: Throwable) {
                    if (failure.compareAndSet(null, e)) calls.forEach { it.cancel() }
                }
            }
        }
        threads.forEach { it.join() }
        if (cancelled()) throw InterruptedException("cancelled")
        failure.get()?.let { throw it }
    }

    /** Blocking. One file, trying its fallback URLs in turn. */
    fun download(
        media: TikTok.Media,
        dest: File,
        calls: MutableSet<Call>,
        cancelled: () -> Boolean,
        onBytes: (Long, Long) -> Unit,
    ) {
        var last: Exception? = null
        for (url in listOf(media.url) + media.fallbackUrls) {
            if (cancelled()) throw InterruptedException("cancelled")
            try {
                downloadOne(url, media, dest, calls, cancelled, onBytes)
                return
            } catch (e: IOException) {
                if (cancelled()) throw InterruptedException("cancelled")
                last = e
            }
        }
        throw last ?: WorkerException("no URL")
    }

    private fun downloadOne(
        url: String,
        media: TikTok.Media,
        dest: File,
        calls: MutableSet<Call>,
        cancelled: () -> Boolean,
        onBytes: (Long, Long) -> Unit,
    ) {
        val parsed = url.toHttpUrlOrNull() ?: throw WorkerException("bad media URL")
        // Never send TikTok's cookies anywhere but TikTok's own hosts.
        if (!parsed.isHttps || !TikTok.isMediaHost(parsed.host)) throw WorkerException("unexpected media host")
        val request = Request.Builder().url(parsed).apply {
            media.headers.forEach { (k, v) -> if (k.isNotBlank()) header(k, v) }
        }.build()
        val part = File(dest.parentFile, dest.name + ".part")
        val call = client.newCall(request)
        calls.add(call)
        if (cancelled()) call.cancel()
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) throw WorkerException("media HTTP ${r.code}")
                val body = r.body ?: throw WorkerException("empty media response")
                val type = body.contentType()?.toString()?.lowercase() ?: ""
                if (type.startsWith("text/") || type.contains("json")) throw WorkerException("not a video ($type)")
                val total = body.contentLength().takeIf { it > 0 } ?: media.size.takeIf { it > 0 } ?: 0L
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
                if (done == 0L) throw WorkerException("empty video")
                if (body.contentLength() > 0 && done != body.contentLength()) {
                    throw WorkerException("incomplete download ($done of ${body.contentLength()})")
                }
            }
            dest.delete()
            if (!part.renameTo(dest)) throw WorkerException("could not move the download")
        } catch (e: Throwable) {
            part.delete()
            throw e
        } finally {
            calls.remove(call)
        }
    }
}
