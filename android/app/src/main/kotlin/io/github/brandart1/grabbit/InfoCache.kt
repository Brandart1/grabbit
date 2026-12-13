package io.github.brandart1.grabbit

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * yt-dlp's `-J` output from `getInfo`, kept for a short time so the download that
 * follows ("Grab") doesn't extract the video again: full downloads pass it with
 * `--load-info-json`, sections read the stream URLs from it ([HlsSection]).
 * One file per link: `<dir>/<sha-256 of the link>.json`. The JSON holds signed
 * stream URLs that expire after a few hours, so the cache lives [TTL_MS] only, and
 * a download that fails with it runs again without it.
 */
object InfoCache {
    const val TTL_MS = 30L * 60 * 1000

    /** File name for [url] (the link as the user gave it, trimmed). No link in the name. */
    fun key(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun file(dir: File, url: String) = File(dir, key(url) + ".json")

    fun isFresh(modifiedMs: Long, nowMs: Long): Boolean = nowMs - modifiedMs in 0..TTL_MS

    /** The cached info of [url] if it is fresh, else null. */
    fun fresh(dir: File, url: String, nowMs: Long = System.currentTimeMillis()): File? =
        file(dir, url).takeIf { it.isFile && it.length() > 0 && isFresh(it.lastModified(), nowMs) }

    /**
     * Only a single video is cached: a playlist JSON (`_type` playlist, several videos
     * in one post) would make `--load-info-json` download differently than the link.
     */
    fun isSingleVideo(json: String): Boolean = runCatching {
        val o = JSONObject(json)
        val type = o.optString("_type", "video")
        (type.isEmpty() || type == "video") && o.optJSONArray("formats")?.length()?.let { it > 0 } == true
    }.getOrDefault(false)

    /** Writes [json] for [url] (atomically) if it is a single video; also removes stale files. */
    fun store(dir: File, url: String, json: String, nowMs: Long = System.currentTimeMillis()) {
        cleanup(dir, nowMs)
        if (!isSingleVideo(json)) return
        dir.mkdirs()
        val target = file(dir, url)
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(target)) {
            tmp.delete()
        }
    }

    /** Drops the cached info of [url] (e.g. its stream URLs were refused). */
    fun invalidate(dir: File, url: String) {
        file(dir, url).delete()
    }

    fun cleanup(dir: File, nowMs: Long = System.currentTimeMillis()) {
        dir.listFiles()?.forEach { f ->
            if (!isFresh(f.lastModified(), nowMs) || f.name.endsWith(".tmp") && nowMs - f.lastModified() > 60_000) {
                f.delete()
            }
        }
    }

    // ---- running getInfo calls --------------------------------------------------------------

    private val pending = ConcurrentHashMap<String, CountDownLatch>()

    /** `getInfo` for [url] started; a download of the same link waits for it ([await]). */
    fun begin(url: String): CountDownLatch =
        CountDownLatch(1).also { pending[key(url)] = it }

    fun end(url: String, latch: CountDownLatch) {
        latch.countDown()
        pending.remove(key(url), latch)
    }

    /**
     * Waits (at most [maxMs]) while a `getInfo` for [url] is still running, so a Grab
     * right after pasting reuses its result instead of starting yt-dlp a second time.
     * Returns early when [cancelled].
     */
    fun await(url: String, cancelled: () -> Boolean, maxMs: Long = 90_000) {
        val latch = pending[key(url)] ?: return
        val end = System.currentTimeMillis() + maxMs
        while (!cancelled() && System.currentTimeMillis() < end) {
            if (latch.await(200, TimeUnit.MILLISECONDS)) return
        }
    }
}
