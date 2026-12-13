package io.github.brandart1.grabbit

import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Own section downloader for HLS (YouTube): yt-dlp only picks the formats (from the
 * cached info, [InfoCache]); this fetches the media playlists, takes the segments
 * that overlap the window and downloads them [WORKERS] at a time, then
 * [HlsAssembler] writes the finished section (copy cut, exact through the MP4 edit
 * list) straight from the segments. Video may be MPEG-TS H.264 or fragmented MP4
 * (YouTube's VP9 up to 2160p for "max"); audio is packed ADTS.
 *
 * Why: yt-dlp's `--download-sections` hands HLS to ffmpeg, which fetches the
 * segments one after another; each costs a round trip plus a redirect, which on a
 * phone dominates. Measured on the homelab for 4 min of a 1080p video (47 video + 47
 * audio segments, 64.8 MB): one at a time 8.7 s + 6.4 s, 4 in parallel 3.9 s + 2.2 s,
 * 6 in parallel 3.4 s + 1.7 s.
 *
 * Every failure is an exception; the caller then uses the yt-dlp section download.
 */
object HlsSection {
    const val WORKERS = 6
    private const val ATTEMPTS = 3

    class Track(
        val formatId: String,
        val playlistUrl: String,
        val headers: Map<String, String>,
        val video: Boolean,
        /** Bitrate in kbit/s from the info, for the size estimate before the first segment; 0 if unknown. */
        val kbps: Double,
    )

    class Plan(val video: Track?, val audio: Track?, val title: String?, val id: String) {
        val formatIds: String get() = listOfNotNull(video?.formatId, audio?.formatId).joinToString("+")
    }

    class Outcome(
        /** The finished section (already cut). */
        val file: File,
        val result: HlsAssembler.Result,
        val bytes: Long,
        val segments: Int,
    )

    /** Video codecs (yt-dlp's vcodec prefixes) the section can be copied with. */
    private val copyableVideo = listOf("avc1", "h264", "vp09", "vp9", "av01", "hev1", "hvc1", "h265")

    /**
     * The tracks for [formatIds] (yt-dlp's choice, e.g. "270+234-20") in the info
     * [json]. Throws [Hls.Unsupported] unless they are an HLS video (H.264, H.265, VP9
     * or AV1; TS or fMP4, checked when the playlist arrives) + an HLS audio (or, with
     * [audioOnly], one HLS audio).
     */
    fun plan(json: String, formatIds: String, audioOnly: Boolean): Plan {
        val info = JSONObject(json)
        val formats = info.optJSONArray("formats") ?: throw Hls.Unsupported("no formats")
        val byId = (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }
            .associateBy { it.optString("format_id") }
        val parts = formatIds.trim().split('+').filter { it.isNotEmpty() }.map {
            byId[it] ?: throw Hls.Unsupported("format $it not in the info")
        }
        fun track(f: JSONObject): Track {
            if (!f.optString("protocol").startsWith("m3u8")) throw Hls.Unsupported("not HLS: ${f.optString("format_id")}")
            val url = f.optString("url")
            if (!url.startsWith("https://")) throw Hls.Unsupported("no https playlist")
            val headers = mutableMapOf<String, String>()
            f.optJSONObject("http_headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
            val vcodec = f.optString("vcodec", "none")
            val isVideo = vcodec != "none" && vcodec.isNotEmpty() && vcodec != "null"
            if (isVideo && copyableVideo.none { vcodec.startsWith(it) }) {
                throw Hls.Unsupported("video codec $vcodec")
            }
            if (isVideo && f.optString("acodec", "none").let { it != "none" && it != "null" && it.isNotEmpty() }) {
                throw Hls.Unsupported("video with sound in one stream")
            }
            return Track(f.optString("format_id"), url, headers, isVideo, f.optDouble("tbr", 0.0).takeIf { !it.isNaN() } ?: 0.0)
        }
        val tracks = parts.map(::track)
        val video = tracks.filter { it.video }
        val audio = tracks.filter { !it.video }
        if (audio.size != 1) throw Hls.Unsupported("needs one audio track")
        if (audioOnly && video.isNotEmpty()) throw Hls.Unsupported("audio only expected")
        if (!audioOnly && video.size != 1) throw Hls.Unsupported("needs one video track")
        val title = info.optString("title").takeIf { it.isNotEmpty() && it != "null" }
        return Plan(video.firstOrNull(), audio.single(), title, info.optString("id").ifEmpty { "video" })
    }

    /** Whether the info [json] has any HLS format at all (else yt-dlp needn't be asked). */
    fun hasHls(json: String): Boolean = runCatching {
        val formats = JSONObject(json).optJSONArray("formats") ?: return false
        (0 until formats.length()).any { formats.optJSONObject(it)?.optString("protocol")?.startsWith("m3u8") == true }
    }.getOrDefault(false)

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** [segment] null = the track's init segment (fMP4). */
    private class Job(val track: Int, val segment: Hls.Segment?, val uri: String, val file: File) {
        val startUs get() = segment?.startUs ?: Long.MIN_VALUE
    }

    /**
     * Blocking. Downloads [window] (video time, margins included) for the section
     * [range] into [dir] and writes the section as `<title>_<id>.mp4` (`.m4a` for audio
     * only). [onPhase] gets "cut" when the download is done; [onCutProgress] 0..100.
     * [onBytes] gets (bytes so far, estimated total) from the download threads; the
     * running calls are kept in [calls] so a cancel can abort them. Throws
     * InterruptedException when [cancelled], [Hls.Unsupported] / IOException otherwise.
     */
    fun download(
        plan: Plan,
        range: ClipRange,
        window: ClipRange,
        dir: File,
        calls: MutableSet<Call>,
        cancelled: () -> Boolean,
        http: OkHttpClient = client,
        workers: Int = WORKERS,
        onPhase: (String) -> Unit = {},
        onCutProgress: (Int) -> Unit = {},
        onBytes: (Long, Long) -> Unit,
    ): Outcome {
        val tracks = listOfNotNull(plan.video, plan.audio)
        var t = Timing.now()
        val pool = Executors.newFixedThreadPool(maxOf(workers, 1))
        try {
            val playlists = tracks.map { tr -> pool.submit(Callable { fetchPlaylist(http, tr, calls, cancelled) }) }
                .map { unwrap(it, cancelled) }
            Timing.log("hls-playlists", t, "tracks=${tracks.size}")

            val startUs = window.startMs * 1000
            val endUs = window.endMs * 1000
            val selected = playlists.map { Hls.select(it, startUs, endUs) }
            if (selected.any { it.isEmpty() }) throw Hls.Unsupported("window outside the playlist")
            val reachesEnd = playlists.zip(selected).all { (p, s) -> s.last().index == p.segments.last().index }
            playlists.forEachIndexed { k, p ->
                if (p.initUri != null && !tracks[k].video) throw Hls.Unsupported("fMP4 audio")
            }

            val segDir = File(dir, "hls").apply { mkdirs() }
            fun ext(k: Int) = when {
                !tracks[k].video -> "aac"
                playlists[k].initUri != null -> "m4s"
                else -> "ts"
            }
            // Time order across both tracks, so the parts the cut needs first arrive first;
            // an init segment before everything.
            val jobs = (selected.flatMapIndexed { k, segs ->
                segs.map { s -> Job(k, s, s.uri, File(segDir, "%d-%05d.%s".format(k, s.index, ext(k)))) }
            } + playlists.mapIndexedNotNull { k, p ->
                p.initUri?.let { Job(k, null, it, File(segDir, "%d-init.mp4".format(k))) }
            }).sortedWith(compareBy({ it.startUs }, { it.track }))
            val estimate = SizeEstimate(
                LongArray(jobs.size) { i ->
                    val j = jobs[i]
                    val seg = j.segment
                    when {
                        seg == null -> 1_000L // init segments are below 1 KB (their slices hint is not their size)
                        else -> Hls.sizeHint(seg.uri).takeIf { it > 0 }
                            ?: (tracks[j.track].kbps * 125 * seg.durationUs / 1_000_000).toLong()
                    }
                },
                // Init segments in a group of their own, so their size doesn't skew the others.
                IntArray(jobs.size) { if (jobs[it].segment == null) tracks.size else jobs[it].track },
            )
            val report = {
                val (d, tot) = synchronized(estimate) { estimate.done to estimate.total }
                onBytes(d, tot)
            }
            report()
            t = Timing.now()
            val failure = AtomicReference<Throwable?>(null)
            val stop = { cancelled() || failure.get() != null }
            val futures = jobs.mapIndexed { i, job ->
                pool.submit(Runnable {
                    if (stop()) return@Runnable
                    try {
                        fetchSegment(http, tracks[job.track], job.uri, job.file, calls, stop) { bytes, final ->
                            synchronized(estimate) {
                                if (bytes < 0) estimate.restart(i) else if (final) estimate.finished(i, bytes) else estimate.progress(i, bytes)
                            }
                            report()
                        }
                    } catch (e: Throwable) {
                        if (failure.compareAndSet(null, e)) calls.forEach { it.cancel() }
                    }
                })
            }
            futures.forEach { runCatching { it.get() } }
            if (cancelled()) throw InterruptedException("cancelled")
            failure.get()?.let { throw it }
            val bytes = synchronized(estimate) { estimate.done }
            Timing.log("hls-download", t, "segments=${jobs.size} bytes=$bytes workers=$workers formats=${plan.formatIds}")

            onPhase("cut")
            t = Timing.now()
            val ext = if (plan.video == null) "m4a" else "mp4"
            val out = File(dir, TikTok.fileName(plan.title, plan.id, ext))
            fun filesOf(k: Int) = jobs.filter { it.track == k && it.segment != null }.sortedBy { it.segment!!.index }.map { it.file }
            val video = if (plan.video == null) null else {
                val init = jobs.firstOrNull { it.track == 0 && it.segment == null }?.file
                if (init != null) HlsAssembler.Video.Fmp4(init, filesOf(0)) else HlsAssembler.Video.Ts(filesOf(0))
            }
            val audioFiles = filesOf(if (plan.video != null) 1 else 0)
            val result = HlsAssembler.assembleSection(video, audioFiles, out, range, cancelled, onCutProgress)
            segDir.deleteRecursively()
            Timing.log("hls-cut", t, "path=copy codec=${result.videoCodec ?: "none"} videoFrames=${result.videoFrames} " +
                "audioFrames=${result.audioFrames} bytes=${out.length()}")

            if (!result.report.covers(range.startMs * 1000, reachesEnd, CopyCutter.START_SLACK_US)) {
                out.delete()
                throw Hls.Unsupported("the segments don't cover the section")
            }
            return Outcome(out, result, bytes, jobs.size)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun <T> unwrap(f: Future<T>, cancelled: () -> Boolean): T = try {
        f.get()
    } catch (e: ExecutionException) {
        if (cancelled()) throw InterruptedException("cancelled")
        throw e.cause ?: e
    }

    private fun request(track: Track, url: String): Request {
        val parsed = url.toHttpUrlOrNull() ?: throw Hls.Unsupported("bad URL")
        if (!parsed.isHttps) throw Hls.Unsupported("not https")
        return Request.Builder().url(parsed).apply {
            track.headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotEmpty()) header(k, v) }
        }.build()
    }

    /** HTTP errors that a retry won't fix (expired or refused URLs). */
    class HttpError(val code: Int) : IOException("HTTP $code")

    private fun <T> withRetries(stop: () -> Boolean, block: (attempt: Int) -> T): T {
        var last: IOException? = null
        for (attempt in 1..ATTEMPTS) {
            if (stop()) throw InterruptedException("cancelled")
            try {
                return block(attempt)
            } catch (e: HttpError) {
                if (e.code in 400..499 && e.code != 408 && e.code != 429) throw e
                last = e
            } catch (e: IOException) {
                if (stop()) throw InterruptedException("cancelled")
                last = e
            }
            if (attempt < ATTEMPTS) Thread.sleep(500L * attempt)
        }
        throw last ?: IOException("failed")
    }

    private fun fetchPlaylist(http: OkHttpClient, track: Track, calls: MutableSet<Call>, cancelled: () -> Boolean): Hls.Playlist =
        withRetries(cancelled) {
            val call = http.newCall(request(track, track.playlistUrl))
            calls.add(call)
            if (cancelled()) call.cancel()
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) throw HttpError(r.code)
                    Hls.parsePlaylist(r.body?.string() ?: "", r.request.url.toString())
                }
            } finally {
                calls.remove(call)
            }
        }

    /** [onBytes]: (bytes, finished), or (-1, false) when a retry starts over. */
    private fun fetchSegment(
        http: OkHttpClient,
        track: Track,
        url: String,
        dest: File,
        calls: MutableSet<Call>,
        stop: () -> Boolean,
        onBytes: (Long, Boolean) -> Unit,
    ) = withRetries(stop) { attempt ->
        if (attempt > 1) onBytes(-1, false)
        val part = File(dest.parentFile, dest.name + ".part")
        val call = http.newCall(request(track, url))
        calls.add(call)
        if (stop()) call.cancel()
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) throw HttpError(r.code)
                val body = r.body ?: throw IOException("empty response")
                var done = 0L
                body.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            if (stop()) throw InterruptedException("cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            onBytes(done, false)
                        }
                    }
                }
                val expected = body.contentLength()
                if (done == 0L || expected > 0 && done != expected) throw IOException("incomplete segment")
                if (!part.renameTo(dest)) throw IOException("could not move the segment")
                onBytes(done, true)
            }
        } catch (e: Throwable) {
            part.delete()
            throw e
        } finally {
            calls.remove(call)
        }
    }
}
