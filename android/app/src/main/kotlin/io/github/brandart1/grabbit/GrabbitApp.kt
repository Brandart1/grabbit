package io.github.brandart1.grabbit

import android.app.Application
import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
        val app = context.applicationContext
        YoutubeDL.getInstance().init(app)
        FFmpeg.getInstance().init(app)
        ready = true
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

    fun metaDir(context: Context): File =
        File(context.cacheDir, "task-meta").apply { mkdirs() }

    /** True if [file] lives inside the downloads directory (the only place we share from). */
    fun isInDownloads(context: Context, file: File): Boolean {
        val root = downloadsDir(context).canonicalPath + File.separator
        return file.canonicalPath.startsWith(root)
    }

    fun deleteOldDownloads(context: Context) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        downloadsDir(context).listFiles()?.forEach { entry ->
            if (DownloadService.isActive(entry.name)) return@forEach
            val newest = entry.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L
            if (newest < cutoff) entry.deleteRecursively()
        }
        metaDir(context).listFiles()?.forEach { entry ->
            if (!DownloadService.isActive(entry.name)) entry.deleteRecursively()
        }
    }
}
