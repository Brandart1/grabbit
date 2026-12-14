package io.github.brandart1.grabbit

import android.app.Application
import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

class GrabbitApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Warm up off the main thread: the first init unpacks Python and ffmpeg (a few seconds).
        Ytdl.io.execute {
            runCatching { Ytdl.ensureInit(this) }
                .onFailure { Log.e("Grabbit", "yt-dlp init failed", it) }
            runCatching { Storage.deleteOldDownloads(this) }
        }
    }
}

/** One-time initialisation of youtubedl-android and a shared background executor. */
object Ytdl {
    val io: ExecutorService = Executors.newCachedThreadPool()

    @Volatile
    private var ready = false

    /** Blocks until yt-dlp and ffmpeg are unpacked. Call from a background thread. */
    @Synchronized
    fun ensureInit(context: Context) {
        if (ready) return
        val t = Timing.now()
        val app = context.applicationContext
        YoutubeDL.getInstance().init(app)
        FFmpeg.getInstance().init(app)
        ready = true
        Timing.log("ytdlp-init", t)
    }
}

/**
 * Updates yt-dlp (stable channel). An update never runs while a yt-dlp process is
 * active: downloads hold the read side of [lock] while yt-dlp runs, an update needs
 * the write side and gives up when it cannot get it.
 */
object YtdlpUpdate {
    enum class Mode {
        /** The "Update yt-dlp" button: always checks. */
        MANUAL,

        /** Once a day, after a download or when the app opens. */
        AUTO,

        /** A download failed in a way a newer yt-dlp might fix. */
        AFTER_FAILURE,
    }

    enum class Result { UPDATED, UP_TO_DATE, SKIPPED, BUSY }

    private val lock = ReentrantReadWriteLock()

    /**
     * Blocks while an update is being installed. Returns false if [cancelled]
     * turned true first; otherwise the caller must call [downloadFinished].
     */
    fun downloadStarting(cancelled: () -> Boolean): Boolean {
        val t = Timing.now()
        var waited = false
        while (!cancelled()) {
            if (lock.readLock().tryLock(250, TimeUnit.MILLISECONDS)) {
                // A yt-dlp run that had to wait for an update: shows up in the timing log.
                if (waited || Timing.ms(t) >= 250) Timing.log("ytdlp-update-wait", t)
                return true
            }
            waited = true
        }
        return false
    }

    fun downloadFinished() = lock.readLock().unlock()

    /** Blocking; call from a background thread. Throws when the update itself fails. */
    fun run(context: Context, mode: Mode): Result {
        val app = context.applicationContext
        val due = when (mode) {
            Mode.MANUAL -> true
            Mode.AUTO -> UpdateClock.isDue(app)
            Mode.AFTER_FAILURE -> UpdateClock.isDueAfterFailure(app)
        }
        if (!due) return Result.SKIPPED
        if (!lock.writeLock().tryLock()) return Result.BUSY
        try {
            // Another caller may have updated while this one waited for init.
            if (mode == Mode.AUTO && !UpdateClock.isDue(app)) return Result.SKIPPED
            UpdateClock.markAttempt(app)
            Ytdl.ensureInit(app)
            val status = YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
            UpdateClock.markSuccess(app)
            return if (status == YoutubeDL.UpdateStatus.DONE) Result.UPDATED else Result.UP_TO_DATE
        } finally {
            lock.writeLock().unlock()
        }
    }
}

object Storage {
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** filesDir/downloads/<taskId>/<file>; exposed through the FileProvider. */
    fun downloadsDir(context: Context): File =
        File(context.filesDir, "downloads").apply { mkdirs() }

    /** yt-dlp's own cache (player JS, solved challenges); kept between downloads. */
    fun ytdlpCacheDir(context: Context): File =
        File(context.cacheDir, "yt-dlp").apply { mkdirs() }

    /** `getInfo`'s yt-dlp JSON, reused by the download that follows ([InfoCache]). */
    fun infoCacheDir(context: Context): File =
        File(context.cacheDir, "info").apply { mkdirs() }

    fun metaDir(context: Context): File =
        File(context.cacheDir, "task-meta").apply { mkdirs() }

    /** True if [file] lives inside the downloads directory (the only place we share from). */
    fun isInDownloads(context: Context, file: File): Boolean {
        val root = downloadsDir(context).canonicalPath + File.separator
        return file.canonicalPath.startsWith(root)
    }

    /**
     * Files of the removed "Share a smaller copy" feature (alpha.7/alpha.8): the cached
     * `<name>_small.mp4`, its `.part.mp4`, and the `small-<id>` working folders. Deleted
     * by [deleteOldDownloads] so they don't linger.
     */
    fun deleteLegacySmallCopies(downloads: File) {
        downloads.listFiles()?.forEach { entry ->
            if (entry.isDirectory && entry.name.startsWith("small-")) {
                entry.deleteRecursively()
            } else if (entry.isDirectory) {
                entry.listFiles()?.forEach { f ->
                    if (f.isFile && (f.name.endsWith("_small.mp4") || f.name.endsWith("_small.part.mp4"))) f.delete()
                }
            }
        }
    }

    /**
     * Deletes the files of a History entry and their task folder once it is empty.
     * Only touches files inside [downloads]; a copy in the gallery / Music stays.
     */
    fun deleteFiles(downloads: File, paths: List<String>) {
        val root = downloads.canonicalFile
        for (path in paths) {
            val file = runCatching { File(path).canonicalFile }.getOrNull() ?: continue
            if (!file.path.startsWith(root.path + File.separator)) continue
            file.delete()
            val dir = file.parentFile ?: continue
            if (dir != root && dir.list()?.isEmpty() == true) dir.delete()
        }
    }

    /** Deletes every finished download; folders for which [isActive] is true stay. */
    fun deleteAll(downloads: File, isActive: (String) -> Boolean) {
        downloads.listFiles()?.forEach { if (!isActive(it.name)) it.deleteRecursively() }
    }

    /** Bytes of all files under [downloads]. */
    fun usedBytes(downloads: File): Long =
        downloads.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun deleteOldDownloads(context: Context) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        deleteLegacySmallCopies(downloadsDir(context))
        downloadsDir(context).listFiles()?.forEach { entry ->
            if (DownloadService.isActive(entry.name)) return@forEach
            val newest = entry.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L
            if (newest < cutoff) entry.deleteRecursively()
        }
        metaDir(context).listFiles()?.forEach { entry ->
            if (!DownloadService.isActive(entry.name)) entry.deleteRecursively()
        }
        InfoCache.cleanup(infoCacheDir(context))
    }
}
