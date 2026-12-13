package io.github.brandart1.grabbit

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Foreground service (type dataSync) that runs the yt-dlp downloads, shows a
 * progress notification with a cancel action and reports to [ProgressBus].
 *
 * The service owns the result of every download: it writes the History entry and,
 * when the UI that started the download cannot present it (pop-up left with Home,
 * a newer share took the pop-up over, activity destroyed), posts a "Download
 * finished" notification with a Share action. After the last download it updates
 * yt-dlp when that is due ([YtdlpUpdate]).
 *
 * Usage of youtubedl-android follows its README and Seal
 * (github.com/JunkFood02/Seal, GPLv3) as reference; no code was copied.
 */
class DownloadService : Service() {

    private class Task(
        val id: String,
        val url: String,
        val format: String,
        val quality: String,
        val keepCopy: Boolean,
        owner: GrabbitActivity?,
        /** Section to cut from the download; null = the full video. */
        val clip: ClipRange?,
        /** Pictures of an Instagram post: jpg | png | webp. */
        val imageFormat: String = "jpg",
        /** A "smaller copy" job instead of a download: the finished video to re-encode. */
        val export: File? = null,
        /** Target size of the smaller copy in bytes. */
        val exportTarget: Long = SmallCopy.DEFAULT_TARGET_BYTES,
    ) {
        /** The activity whose Flutter UI started this download, while it exists. */
        val owner = WeakReference(owner)

        @Volatile var cancelled = false
        @Volatile var state = "queued"
        @Volatile var progress = -1.0
        @Volatile var eta = -1
        @Volatile var title: String? = null
        /** The running HTTP calls of the TikTok (Worker) and HLS paths, so cancel can abort them. */
        val calls: MutableSet<okhttp3.Call> = ConcurrentHashMap.newKeySet()
        var lastEmit = 0L
        /** Steadies yt-dlp's ETA ([EtaSmoother]); for its section downloads (ffmpeg). */
        val etaSmoother = EtaSmoother()
        /**
         * A full yt-dlp download: progress over all its files ([YtdlpProgress]), set up
         * from [sizesFile] at its first progress line; reset for every yt-dlp run.
         */
        var full: YtdlpProgress? = null
        var sizesFile: File? = null
        var fullEta = YtdlpProgress.etaEstimator()
        var fullPercent = MonotonicPercent()
        /** Which download path delivered the file, for the timing log. */
        @Volatile var path = "none"
        /**
         * Why the Instagram post extractor could not read the post (it then hands over to
         * yt-dlp); reported instead of yt-dlp's error when yt-dlp fails too.
         */
        @Volatile var instagramError: Instagram.InstagramException? = null
        /** Smaller copy fetched again: nothing fits the target, the copy will be about [expectedBytes]. */
        @Volatile var overTarget = false
        @Volatile var expectedBytes = 0L

    }

    companion object {
        private const val TAG = "GrabbitDownload"
        private const val CHANNEL_ID = "downloads"
        private const val RESULT_CHANNEL_ID = "results"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_RUN = "io.github.brandart1.grabbit.RUN"
        private const val ACTION_CANCEL = "io.github.brandart1.grabbit.CANCEL"
        private const val ACTION_CANCEL_ALL = "io.github.brandart1.grabbit.CANCEL_ALL"
        private const val EXTRA_TASK_ID = "taskId"

        private val tasks = ConcurrentHashMap<String, Task>()
        private val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        // At most MAX_PARALLEL run; the rest wait in the pool's queue in state "queued".
        private val workers = Executors.newFixedThreadPool(DownloadQueue.MAX_PARALLEL)

        /** For persisting the queue from static code (set on the first start). */
        @Volatile private var appContext: Context? = null
        private val restored = java.util.concurrent.atomic.AtomicBoolean(false)
        private val main = Handler(Looper.getMainLooper())

        fun isActive(taskId: String) = tasks.containsKey(taskId)

        /** Main thread. Registers the task, emits "queued" and starts the service. */
        fun start(
            context: Context,
            url: String,
            format: String,
            quality: String,
            keepCopy: Boolean,
            owner: GrabbitActivity? = null,
            clip: ClipRange? = null,
            imageFormat: String = "jpg",
        ): String {
            val task = Task(
                UUID.randomUUID().toString(), url, format, quality, keepCopy, owner, clip,
                DownloadSettings.imageFormatOf(imageFormat),
            )
            return register(context, task)
        }

        /**
         * Main thread. "Share a smaller copy" of the finished video [source] (see [SmallCopy]):
         * runs like a download (events, cancel, owner/notified), but writes no history.
         */
        fun startSmallCopy(
            context: Context,
            source: File,
            title: String?,
            targetBytes: Long = SmallCopy.DEFAULT_TARGET_BYTES,
            owner: GrabbitActivity? = null,
        ): String {
            val task = Task(
                UUID.randomUUID().toString(), "", "mp4", "best", false, owner, null,
                export = source, exportTarget = targetBytes,
            )
            task.title = title
            return register(context, task)
        }

        private fun register(context: Context, task: Task): String {
            appContext = context.applicationContext
            tasks[task.id] = task
            order.add(task.id)
            persist()
            emit(task, force = true)
            val intent = Intent(context, DownloadService::class.java)
                .setAction(ACTION_RUN)
                .putExtra(EXTRA_TASK_ID, task.id)
            try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (e: Exception) {
                // e.g. ForegroundServiceStartNotAllowedException when not in the foreground.
                finishTask(task)
                emit(task, force = true, state = "error", errorCode = "unknown",
                    errorMessage = "Could not start the download service: ${e.message}")
            }
            return task.id
        }

        /**
         * Main thread. Once per process: downloads that were waiting or running when the
         * process was killed (persisted in [QueueStore]) are queued again, in their order,
         * from the start (their partial files are gone with the task folder). Called when
         * an activity starts, which may start the service. They have no owner, so their
         * results go to History and a notification.
         */
        fun restorePersisted(context: Context) {
            if (!restored.compareAndSet(false, true)) return
            appContext = context.applicationContext
            val entries = runCatching { QueueStore.load(context) }.getOrDefault(emptyList())
            for (e in entries) {
                if (tasks.containsKey(e.id)) continue
                Log.i(TAG, "restoring a queued download")
                File(Storage.downloadsDir(context), e.id).deleteRecursively()
                register(context, Task(e.id, e.url, e.format, e.quality, e.keepCopy, null, e.clip, e.imageFormat))
            }
            if (entries.isEmpty()) persist()
        }

        /** Writes the waiting and running downloads (not smaller copies) to [QueueStore]. */
        private fun persist() {
            val context = appContext ?: return
            val entries = synchronized(order) { order.toList() }.mapNotNull { tasks[it] }
                .filter { it.export == null }
                .map { DownloadQueue.Entry(it.id, it.url, it.format, it.quality, it.keepCopy, it.imageFormat, it.clip) }
            runCatching { QueueStore.save(context, entries) }.onFailure { Log.w(TAG, "could not save the queue", it) }
        }

        /** Every task, e.g. from the grouped notification's "Cancel all". */
        fun cancelAll() = tasks.keys.toList().forEach(::cancel)

        fun cancel(taskId: String) {
            val task = tasks[taskId] ?: return
            // Still waiting for a slot: it ends right here; its run() then does nothing.
            val wasQueued = synchronized(task) {
                task.cancelled = true
                if (task.state == "queued") {
                    task.state = "cancelled"
                    true
                } else false
            }
            if (wasQueued) {
                finishTask(task)
                emit(task, force = true, errorCode = "cancelled")
                return
            }
            task.calls.forEach { it.cancel() }
            // Kills the yt-dlp process if it is running; execute() then throws CanceledException.
            Ytdl.io.execute { runCatching { YoutubeDL.getInstance().destroyProcessById(taskId) } }
        }

        private fun finishTask(task: Task) {
            val removed = tasks.remove(task.id) != null
            order.remove(task.id)
            if (removed) persist()
        }

        private fun emit(
            task: Task,
            force: Boolean = false,
            state: String = task.state,
            filePath: String? = null,
            mimeType: String? = null,
            files: List<File>? = null,
            mimeTypes: List<String>? = null,
            savedUri: String? = null,
            copyError: String? = null,
            notified: Boolean = false,
            errorCode: String? = null,
            errorMessage: String? = null,
        ) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - task.lastEmit < 250) return
            task.lastEmit = now
            ProgressBus.emit(
                mapOf(
                    "taskId" to task.id,
                    "job" to if (task.export != null) "smallCopy" else "download",
                    "url" to task.url.ifEmpty { null },
                    "state" to state,
                    // Queued behind MAX_PARALLEL earlier tasks (the pool is FIFO), so it
                    // really waits; a queued task with a free slot starts in a moment.
                    "waiting" to (state == "queued" && order.indexOf(task.id) >= DownloadQueue.MAX_PARALLEL),
                    "progress" to task.progress,
                    "etaSeconds" to task.eta,
                    "title" to task.title,
                    "filePath" to filePath,
                    "mimeType" to mimeType,
                    "filePaths" to files?.map { it.absolutePath },
                    "mimeTypes" to mimeTypes,
                    "savedUri" to savedUri,
                    "copyError" to copyError,
                    "notified" to notified,
                    "errorCode" to errorCode,
                    "errorMessage" to errorMessage,
                    "overTarget" to task.overTarget,
                    "expectedBytes" to task.expectedBytes,
                )
            )
        }
    }

    private val notificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }
    private var lastNotification = 0L

    /** Written on the main thread. True while the yt-dlp update after the last download runs. */
    @Volatile
    private var updating = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) }
            )
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    RESULT_CHANNEL_ID, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT,
                )
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                intent.getStringExtra(EXTRA_TASK_ID)?.let(::cancel)
                stopIfIdle()
            }
            ACTION_CANCEL_ALL -> {
                cancelAll()
                stopIfIdle()
            }
            ACTION_RUN -> {
                // Must be called within a few seconds of startForegroundService().
                val foreground = runCatching {
                    ServiceCompat.startForeground(
                        this, NOTIFICATION_ID, buildNotification(),
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
                    )
                }
                val task = intent.getStringExtra(EXTRA_TASK_ID)?.let { tasks[it] }
                if (foreground.isFailure) {
                    Log.e(TAG, "startForeground failed", foreground.exceptionOrNull())
                }
                if (task != null) workers.execute { run(task) } else stopIfIdle()
            }
            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    /** Android 15+: dataSync services are limited to 6 hours per day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        tasks.keys.toList().forEach(::cancel)
        stopNow()
    }

    private fun stopIfIdle() {
        if (tasks.isEmpty() && !updating) stopNow()
    }

    /**
     * Main thread, after a download ended. With nothing left to do the service
     * stops, unless yt-dlp is due for its daily update: then it stays in the
     * foreground for that first, so share-only users get updates too. The result of
     * the download was already delivered, so this never delays the share sheet.
     */
    private fun onTaskEnded() {
        if (tasks.isNotEmpty()) return updateNotification(force = true)
        if (updating) return
        if (!UpdateClock.isDue(this)) return stopNow()
        updating = true
        runCatching { notificationManager.notify(NOTIFICATION_ID, buildNotification()) }
        Ytdl.io.execute {
            runCatching { YtdlpUpdate.run(this, YtdlpUpdate.Mode.AUTO) }
                .onFailure { Log.w(TAG, "yt-dlp update failed", it) }
            main.post {
                updating = false
                if (tasks.isEmpty()) stopNow() else updateNotification(force = true)
            }
        }
    }

    private fun stopNow() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- download -------------------------------------------------------------------------

    private fun run(task: Task) {
        // Cancelled while it waited for a slot: already reported.
        val skip = synchronized(task) {
            if (task.state == "cancelled") true else {
                // Leaves "queued" now, so a cancel from here on stops the running job.
                task.state = "fetching"
                false
            }
        }
        if (skip) {
            main.post { onTaskEnded() }
            return
        }
        if (task.export != null) return runSmallCopy(task, task.export)
        val started = Timing.now()
        val dir = File(Storage.downloadsDir(this), task.id)
        val meta = File(Storage.metaDir(this), task.id)
        val titleFile = File(meta, "title.txt")
        val pathFile = File(meta, "path.txt")
        var keepDir = false
        try {
            if (task.cancelled) throw YoutubeDL.CanceledException()
            // "fetching" until yt-dlp prints its first [download] line (or the TikTok
            // download starts).
            task.state = "fetching"
            emit(task, force = true)
            updateNotification(force = true)

            dir.mkdirs()
            meta.mkdirs()

            // Instagram posts with pictures: our own extractor (yt-dlp saves no pictures).
            // A post with videos only, or one it couldn't read, goes on to yt-dlp below.
            val postFiles = if (task.clip == null && LinkKind.of(task.url) == LinkKind.INSTAGRAM_POST) {
                downloadInstagramPost(task, dir)
            } else null
            if (postFiles != null) task.path = "instagram"

            // TikTok: our Worker + a direct download, much faster than starting yt-dlp.
            // Photo posts come as pictures (any format). Asked for every full grab (so a
            // photo post is found whatever the format) and for mp4/m4a sections; any
            // failure on the video path falls back to yt-dlp below.
            val worker = if (postFiles == null && WorkerClient.enabled && TikTok.isTikTok(task.url) &&
                (TikTok.handles(task.format) || task.clip == null)
            ) downloadViaWorker(task, dir) else null
            if (worker != null) task.path = if (worker.pictures) "worker-pictures" else "worker"
            val pictureFiles = postFiles ?: worker?.files?.takeIf { worker.pictures }
            val viaWorker = worker?.files?.takeIf { !worker.pictures }?.single()
            if (task.cancelled) throw YoutubeDL.CanceledException()
            // A section from yt-dlp: only that part is downloaded when possible; its
            // range then starts near 0 in the file. TikTok files are small and complete.
            var cut = task.clip
            val section = if (viaWorker == null && pictureFiles == null) {
                task.clip?.let { downloadSection(task, dir, titleFile, pathFile, it) }
            } else null
            if (section != null) cut = section.second
            val files: List<File> = pictureFiles ?: kotlin.run {
                var file: File = viaWorker ?: section?.first ?: ytdlpAfterInstagram(task) {
                    downloadWithYtdlp(task, dir, titleFile, pathFile)
                }
                // Own HLS sections come out cut already (cut == null).
                if (section == null || cut != null) task.clip?.let { clip ->
                    val t = Timing.now()
                    val (cutFile, how) = cutSection(task, file, cut ?: clip, clip)
                    file = cutFile
                    Timing.log("cut", t, "path=${how.label} sectionMs=${clip.endMs - clip.startMs} bytes=${file.length()}")
                }
                listOf(file)
            }
            val mimes = files.map(Formats::mimeFor)
            val mime = Formats.commonMime(mimes)

            task.state = "processing"
            var savedUri: String? = null
            var copyError: String? = null
            if (task.keepCopy) {
                emit(task, force = true)
                for ((file, type) in files.zip(mimes)) {
                    try {
                        val uri = copyToGallery(file, type)
                        if (uri == null) copyError = copyError ?: "permission_denied"
                        savedUri = savedUri ?: uri
                    } catch (e: Exception) {
                        Log.e(TAG, "gallery copy failed", e)
                        copyError = "failed"
                    }
                }
                // savedUri is set exactly when every copy worked.
                if (copyError != null) savedUri = null
            }

            keepDir = true
            // History first: a UI that reloads it on "done" must already find the entry.
            runCatching {
                HistoryStore.add(
                    this, task.title ?: Urls.host(task.url), task.url, files[0].absolutePath, mime,
                    when {
                        pictureFiles != null -> task.imageFormat
                        task.clip != null -> Clips.outputFormat(task.format)
                        else -> task.format
                    },
                    task.clip,
                    files = if (pictureFiles != null) files.map { it.absolutePath }.zip(mimes) else null,
                    thumbnail = if (pictureFiles != null) files.zip(mimes)
                        .firstOrNull { it.second.startsWith("image/") }?.first?.absolutePath else null,
                    facts = if (pictureFiles == null) MediaFacts.probe(files[0]) else null,
                    // The quality setting only means something for video.
                    quality = task.quality.takeIf { pictureFiles == null && !Formats.isAudio(task.format) },
                )
            }.onFailure { Log.e(TAG, "history write failed", it) }

            task.state = "done"
            task.progress = 100.0
            task.eta = 0
            finishTask(task)
            val presented = task.owner.get()?.canPresent(task.id) == true
            emit(task, force = true, filePath = files[0].absolutePath, mimeType = mimes[0],
                files = files, mimeTypes = mimes,
                savedUri = savedUri, copyError = copyError, notified = !presented)
            if (!presented) {
                notifyDone(task, files, mimes, copyError != null)
                tellOwner(task)
            }
        } catch (e: YoutubeDL.CanceledException) {
            reportCancelled(task)
        } catch (e: InterruptedException) {
            reportCancelled(task)
        } catch (e: Clipper.ClipException) {
            Log.e(TAG, "cutting the section failed", e)
            task.state = "error"
            finishTask(task)
            val presented = task.owner.get()?.canPresent(task.id) == true
            emit(task, force = true, notified = !presented, errorCode = "clip_failed",
                errorMessage = e.message)
            if (!presented) {
                notifyFailed(task)
                tellOwner(task)
            }
        } catch (e: Throwable) {
            if (task.cancelled) {
                reportCancelled(task)
            } else {
                Log.e(TAG, "download failed", e)
                val raw = e.message ?: e.javaClass.simpleName
                task.state = "error"
                finishTask(task)
                val presented = task.owner.get()?.canPresent(task.id) == true
                val code = if (e is Instagram.InstagramException) e.code else errorCode(raw)
                emit(task, force = true, notified = !presented, errorCode = code,
                    errorMessage = Errors.details(raw))
                if (!presented) {
                    notifyFailed(task)
                    tellOwner(task)
                }
            }
        } finally {
            Timing.log("task", started, "state=${task.state} path=${task.path} format=${task.format} quality=${task.quality} section=${task.clip != null}")
            finishTask(task)
            meta.deleteRecursively()
            if (!keepDir) dir.deleteRecursively()
            // On the main thread, like start(): no new task can slip in between the
            // emptiness check and stopSelf().
            main.post { onTaskEnded() }
        }
    }

    /**
     * A "smaller copy" job: [source] re-encoded by [SmallCopyMaker] after [SmallCopy.plan]
     * into `<name>_small.mp4` next to it (kept; made again only when missing or older
     * than the source). A source that already fits is handed back as is. State
     * `converting` with progress 0..100; result like a download's `done` (no history,
     * no gallery copy); error code `export_failed` or `file_missing`.
     */
    private fun runSmallCopy(task: Task, source: File) {
        val started = Timing.now()
        var how = "none"
        val out = SmallCopy.outputFor(source)
        val part = File(source.parentFile, "${out.nameWithoutExtension}.part.mp4")
        try {
            if (task.cancelled) throw SmallCopyMaker.CancelledException()
            if (!source.isFile || !Storage.isInDownloads(this, source)) {
                throw java.io.FileNotFoundException("The video is no longer on this phone")
            }
            task.state = "converting"
            task.progress = -1.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
            val result = if (SmallCopy.isCached(source, out)) {
                how = "cached"
                out
            } else {
                val probe = SmallCopy.probe(source)
                val plan = SmallCopy.plan(probe, task.exportTarget)
                // The link of the original (History), to fetch a version that fits instead.
                val entry = runCatching { HistoryStore.find(this, source.absolutePath) }.getOrNull()
                val link = entry?.optString("url")?.takeIf { SmallCopy.canRedownload(it) }
                val fetched = if (plan.reencode && link != null) {
                    redownloadSmall(task, link, entry?.let(HistoryJson::clipOf), probe.durationMs, probe.shortSide, part)
                } else null
                if (!plan.reencode) {
                    how = "original"
                    source
                } else if (fetched != null) {
                    how = "redownload $fetched"
                    out.delete()
                    if (!part.renameTo(out)) throw SmallCopyMaker.FailedException("Couldn't move the copy")
                    out
                } else {
                    how = "transformer short=${plan.shortSide} videoBps=${plan.videoBps}"
                    task.state = "converting"
                    task.progress = 0.0
                    emit(task, force = true)
                    SmallCopyMaker.make(this, source, part, plan, { task.cancelled }) { p ->
                        synchronized(task) {
                            task.progress = p.toDouble()
                            emit(task)
                            updateNotification()
                        }
                    }
                    if (task.cancelled) throw SmallCopyMaker.CancelledException()
                    out.delete()
                    if (!part.renameTo(out)) throw SmallCopyMaker.FailedException("Couldn't move the copy")
                    out
                }
            }
            task.state = "done"
            task.progress = 100.0
            task.eta = 0
            finishTask(task)
            val mimes = listOf("video/mp4")
            val presented = task.owner.get()?.canPresent(task.id) == true
            emit(task, force = true, filePath = result.absolutePath, mimeType = mimes[0],
                files = listOf(result), mimeTypes = mimes, notified = !presented)
            if (!presented) {
                notifyDone(task, listOf(result), mimes, false, finishedText = "Smaller copy ready")
                tellOwner(task)
            }
        } catch (e: Throwable) {
            part.delete()
            if (task.cancelled || e is SmallCopyMaker.CancelledException) {
                reportCancelled(task)
            } else {
                Log.e(TAG, "smaller copy failed", e)
                task.state = "error"
                finishTask(task)
                val presented = task.owner.get()?.canPresent(task.id) == true
                val code = if (e is java.io.FileNotFoundException) "file_missing" else "export_failed"
                emit(task, force = true, notified = !presented, errorCode = code,
                    errorMessage = e.message ?: e.javaClass.simpleName)
                if (!presented) {
                    notifyFailed(task, "Couldn't make a smaller copy")
                    tellOwner(task)
                }
            }
        } finally {
            Timing.log("small-copy", started, "state=${task.state} how=$how bytes=${out.takeIf { it.isFile }?.length() ?: 0}")
            finishTask(task)
            main.post { onTaskEnded() }
        }
    }

    /**
     * A smaller copy fetched again from [url] instead of re-encoding the original: the
     * best H.264/AAC version that fits the target ([SmallCopy.pickFormats] from yt-dlp's
     * info, [SmallCopy.pickTikTok] from the Worker), for a section ([clip]) only that
     * part (own HLS section path, else yt-dlp's section download + copy cut, TikTok: the
     * file + copy cut), cut at the same range as the original. Writes [part] and returns
     * a label for the timing log; null after cleaning up on any failure (the caller then
     * re-encodes). Throws [SmallCopyMaker.CancelledException] on cancel.
     */
    private fun redownloadSmall(task: Task, url: String, clip: ClipRange?, sourceMs: Long, sourceSide: Int, part: File): String? {
        val dir = File(Storage.downloadsDir(this), "small-${task.id}")
        val meta = File(Storage.metaDir(this), task.id)
        val t = Timing.now()
        try {
            dir.mkdirs()
            meta.mkdirs()
            task.state = "fetching"
            task.progress = -1.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
            val (file, label) = if (TikTok.isTikTok(url)) smallFromTikTok(task, url, clip, sourceMs, sourceSide, dir)
            else smallFromYtdlp(task, url, clip, sourceMs, sourceSide, dir, meta)
            if (task.cancelled) throw SmallCopyMaker.CancelledException()
            part.delete()
            if (!file.renameTo(part)) {
                file.copyTo(part, overwrite = true)
                file.delete()
            }
            Timing.log("small-copy-redownload", t, "$label fits=${!task.overTarget} bytes=${part.length()}")
            return label
        } catch (e: Throwable) {
            if (task.cancelled || e is YoutubeDL.CanceledException || e is InterruptedException ||
                e is SmallCopyMaker.CancelledException || e is Clipper.CancelledException
            ) throw SmallCopyMaker.CancelledException()
            // Only the type: messages may hold a link.
            Log.w(TAG, "smaller copy: fetching a smaller version failed (${e.javaClass.simpleName}), re-encoding")
            Timing.log("small-copy-redownload-failed", t, "reason=${e.javaClass.simpleName}")
            part.delete()
            task.overTarget = false
            task.expectedBytes = 0
            return null
        } finally {
            task.calls.clear()
            dir.deleteRecursively()
            meta.deleteRecursively()
        }
    }

    /** Tells the UI when even the chosen (smallest sensible) version is bigger than the target. */
    private fun announceSmall(task: Task, fits: Boolean, bytes: Long) {
        task.overTarget = !fits
        task.expectedBytes = bytes.coerceAtLeast(0)
        emit(task, force = true)
    }

    private fun smallFromYtdlp(
        task: Task, url: String, clip: ClipRange?, sourceMs: Long, sourceSide: Int, dir: File, meta: File,
    ): Pair<File, String> {
        Ytdl.ensureInit(this)
        if (task.cancelled) throw SmallCopyMaker.CancelledException()
        var info: File? = InfoCache.fresh(Storage.infoCacheDir(this), url) ?: fetchInfo(task, url)
            ?: throw IOException("no video info")
        val json = info!!.readText()
        val (formats, duration) = SmallCopy.formatsOf(json)
        val whole = if (duration > 0) duration else sourceMs / 1000.0
        val seconds = clip?.let { it.durationMs / 1000.0 } ?: whole
        val hlsPick = if (clip != null && HlsSection.hasHls(json)) {
            SmallCopy.pickFormats(formats, seconds, whole, task.exportTarget, hlsOnly = true, maxShortSide = sourceSide)
        } else null
        val pick = hlsPick ?: SmallCopy.pickFormats(formats, seconds, whole, task.exportTarget, hlsOnly = false, maxShortSide = sourceSide)
            ?: throw Hls.Unsupported("no H.264/AAC version")
        announceSmall(task, pick.fits, pick.estimatedBytes)
        val label = "formats=${pick.formatIds.replace(Regex("[^\\w+.-]"), "")} short=${pick.shortSide}"

        if (clip != null && hlsPick != null) {
            // Only the section, through the own HLS path; it comes out cut.
            val plan = HlsSection.plan(json, pick.formatIds, audioOnly = false)
            task.state = "running"
            task.progress = 0.0
            emit(task, force = true)
            val percent = MonotonicPercent()
            val eta = EtaEstimator()
            val outcome = HlsSection.download(
                plan, clip, Sections.window(clip), dir, task.calls, { task.cancelled },
                onPhase = { setClipping(task) },
                onCutProgress = { pct -> synchronized(task) { task.progress = pct.toDouble(); emit(task); updateNotification() } },
            ) { done, total ->
                synchronized(task) {
                    if (task.state != "running") return@synchronized
                    task.progress = percent.update(done, total)
                    task.eta = eta.update(SystemClock.elapsedRealtime(), done, total)
                    emit(task)
                    updateNotification()
                }
            }
            return outcome.file to "$label hls"
        }

        val titleFile = File(meta, "title.txt")
        val pathFile = File(meta, "path.txt")
        val window = clip?.let { Sections.window(it) }
        val select = listOf("-f", pick.formatIds, "--merge-output-format", "mp4") +
            if (window == null) listOf("--remux-video", "mp4") else emptyList()
        var attempt = 0
        while (true) {
            try {
                download(task, dir, titleFile, pathFile, mkvFallback = false, window = window, info = info,
                    url = url, formatOverride = select)
                break
            } catch (e: Throwable) {
                if (task.cancelled || e is YoutubeDL.CanceledException || e is InterruptedException) throw e
                // Stale stream links in the cached info: once more, extracting the link again.
                if (attempt++ > 0 || info == null) throw e
                InfoCache.invalidate(Storage.infoCacheDir(this), url)
                info = null
                dir.listFiles()?.forEach { it.deleteRecursively() }
                pathFile.delete()
            }
        }
        if (task.cancelled) throw SmallCopyMaker.CancelledException()
        val file = resolveOutput(dir, pathFile) ?: throw IOException("yt-dlp finished without an output file")
        if (clip == null) return file to "$label full"
        if (!Sections.isExact(file.extension, false)) throw IOException("section came as .${file.extension}")
        val (cut, _) = cutSection(task, file, Sections.shift(clip, window!!), clip)
        return cut to "$label ytdlp-section"
    }

    private fun smallFromTikTok(task: Task, url: String, clip: ClipRange?, sourceMs: Long, sourceSide: Int, dir: File): Pair<File, String> {
        if (!WorkerClient.enabled) throw IOException("Worker off")
        val track: (okhttp3.Call?) -> Unit = { c ->
            if (c != null) {
                task.calls.add(c)
                if (task.cancelled) c.cancel()
            } else task.calls.clear()
        }
        val video = WorkerClient.resolve(url, track)
        if (video.isPhotoPost) throw IOException("photo post")
        val whole = video.durationSec?.takeIf { it > 0 }?.toDouble() ?: (sourceMs / 1000.0)
        val seconds = clip?.let { it.durationMs / 1000.0 } ?: whole
        val (f, fits) = SmallCopy.pickTikTok(video.formats, seconds, whole, task.exportTarget, sourceSide)
            ?: throw IOException("no MP4 with sound")
        val ratio = if (whole > 0) (seconds / whole).coerceAtMost(1.0) else 1.0
        announceSmall(task, fits, (f.size * ratio).toLong())
        val mp4 = File(dir, TikTok.fileName(video.title, video.id, "mp4"))
        task.state = "running"
        task.progress = 0.0
        emit(task, force = true)
        updateNotification(force = true)
        val progress = TikTok.Progress(listOf(f.size), System.nanoTime())
        WorkerClient.downloadAll(listOf(f to mp4), task.calls, { task.cancelled }) { i, done, total ->
            val (pct, eta) = progress.update(i, done, total, System.nanoTime())
            synchronized(task) {
                task.progress = pct
                task.eta = eta
                emit(task)
                updateNotification()
            }
        }
        if (task.cancelled) throw SmallCopyMaker.CancelledException()
        val label = "tiktok short=${f.shortSide}"
        if (clip == null) return mp4 to label
        return cutSection(task, mp4, clip, clip).first to "$label cut"
    }

    /** The yt-dlp path (with the mkv and update retries). Returns the downloaded file. */
    private fun downloadWithYtdlp(task: Task, dir: File, titleFile: File, pathFile: File): File {
        Ytdl.ensureInit(this)
        if (task.cancelled) throw YoutubeDL.CanceledException()
        var mkvFallback = false
        var triedUpdate = false
        // getInfo's JSON, so yt-dlp doesn't extract the video a second time.
        var info = cachedInfo(task)
        while (true) {
            val t = Timing.now()
            try {
                download(task, dir, titleFile, pathFile, mkvFallback, info = info)
                Timing.log("ytdlp-download", t, "cachedInfo=${info != null}")
                task.path = if (info != null) "full-cached" else "full"
                break
            } catch (e: Throwable) {
                if (task.cancelled || e is YoutubeDL.CanceledException ||
                    e is InterruptedException
                ) throw e
                val raw = e.message ?: ""
                Timing.log("ytdlp-download-failed", t, "cachedInfo=${info != null} code=${Errors.code(raw)}")
                val retry = when {
                    // "Max" asked for an MP4 that ffmpeg could not write: keep the
                    // quality and settle for mkv (the streams are already on disk).
                    !mkvFallback && Formats.canFallBackToMkv(task.format, task.quality) &&
                        Errors.isPostprocessing(raw) -> {
                        mkvFallback = true
                        true
                    }
                    // The cached info may be stale (expired or refused stream URLs):
                    // extract the link again, like before the cache existed.
                    info != null -> {
                        Log.w(TAG, "download with the cached info failed, extracting again")
                        InfoCache.invalidate(Storage.infoCacheDir(this), task.url)
                        info = null
                        true
                    }
                    // Sites change; an outdated yt-dlp is the usual reason for these
                    // two. Try again once if a newer version could be installed.
                    !triedUpdate && errorCode(raw).let { it == "unknown" || it == "unsupported" } -> {
                        triedUpdate = true
                        Log.w(TAG, "download failed, checking for a newer yt-dlp", e)
                        runCatching { YtdlpUpdate.run(this, YtdlpUpdate.Mode.AFTER_FAILURE) }
                            .getOrNull() == YtdlpUpdate.Result.UPDATED
                    }
                    else -> false
                }
                if (!retry) throw e
                if (task.cancelled) throw YoutubeDL.CanceledException()
                task.state = "fetching"
                task.progress = -1.0
                task.eta = -1
                emit(task, force = true)
                updateNotification(force = true)
            }
        }
        if (task.cancelled) throw YoutubeDL.CanceledException()
        readTitle(task, titleFile)
        return resolveOutput(dir, pathFile)
            ?: throw IllegalStateException("yt-dlp finished without an output file")
    }

    /**
     * Downloads only [range] plus margins with yt-dlp's --download-sections (see
     * [Sections]). Returns the file and [range] relative to it (null: the file is the
     * finished section, see [downloadSectionHls]), or null after cleaning up when that
     * failed in a way the full download might not (then the caller downloads the whole
     * video). Errors that the full download would hit as well
     * (private, gone, login, offline, full disk) and cancel are thrown.
     */
    private fun downloadSection(
        task: Task, dir: File, titleFile: File, pathFile: File, range: ClipRange,
    ): Pair<File, ClipRange?>? {
        Ytdl.ensureInit(this)
        if (task.cancelled) throw YoutubeDL.CanceledException()
        val window = Sections.window(range)
        // Own parallel HLS download first; any failure there comes back as null.
        downloadSectionHls(task, dir, range, window)?.let { return it }
        val t = Timing.now()
        try {
            val info = cachedInfo(task)
            download(task, dir, titleFile, pathFile, mkvFallback = false, window = window, info = info)
            Timing.log("ytdlp-section", t, "cachedInfo=${info != null}")
            task.path = "ytdlp-section"
            if (task.cancelled) throw YoutubeDL.CanceledException()
            readTitle(task, titleFile)
            val file = resolveOutput(dir, pathFile)
                ?: throw IllegalStateException("yt-dlp finished without an output file")
            if (!Sections.isExact(file.extension, Formats.isAudio(task.format))) {
                throw IllegalStateException("section came as .${file.extension}; its start would not be exact")
            }
            return file to Sections.shift(range, window)
        } catch (e: Throwable) {
            if (task.cancelled || e is YoutubeDL.CanceledException || e is InterruptedException) throw e
            val raw = e.message ?: e.javaClass.simpleName
            if (errorCode(raw) in setOf("private", "unavailable", "login_required", "network", "storage")) {
                throw e
            }
            Log.w(TAG, "section download failed, downloading the whole video", e)
            Timing.log("ytdlp-section-failed", t, "code=${errorCode(raw)}")
            dir.listFiles()?.forEach { it.deleteRecursively() }
            pathFile.delete()
            task.state = "fetching"
            task.progress = -1.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
            return null
        }
    }

    /**
     * The info JSON from `getInfo` for this link if it is fresh (waits while that
     * `getInfo` is still running), else null.
     */
    private fun cachedInfo(task: Task): File? {
        val t = Timing.now()
        InfoCache.await(task.url, { task.cancelled })
        val file = InfoCache.fresh(Storage.infoCacheDir(this), task.url)
        Timing.log("info-cache", t, if (file != null) "hit" else "miss")
        return file
    }

    /** `yt-dlp -J` for a section when there is no cached info; stored like getInfo's. Null on failure. */
    private fun fetchInfo(task: Task, url: String = task.url): File? {
        val t = Timing.now()
        if (!YtdlpUpdate.downloadStarting { task.cancelled }) throw YoutubeDL.CanceledException()
        val json = try {
            val request = YoutubeDLRequest(url).apply {
                addCommands(listOf(
                    "--no-playlist", "-J", "--no-warnings", "--socket-timeout", "30",
                    "--cache-dir", Storage.ytdlpCacheDir(this@DownloadService).absolutePath,
                ))
            }
            YoutubeDL.getInstance().execute(request, task.id).out
        } catch (e: YoutubeDL.CanceledException) {
            throw e
        } catch (e: Throwable) {
            if (task.cancelled) throw YoutubeDL.CanceledException()
            Timing.log("info-failed", t)
            return null
        } finally {
            YtdlpUpdate.downloadFinished()
        }
        Timing.log("info", t, "bytes=${json.length}")
        val dir = Storage.infoCacheDir(this)
        InfoCache.store(dir, url, json)
        return InfoCache.fresh(dir, url)
    }

    /**
     * yt-dlp's choice for a section ([Formats.sectionSelection]) from the cached
     * [info], without downloading: e.g. "270+234-20".
     */
    private fun selectFormats(task: Task, info: File, window: ClipRange): String {
        if (!YtdlpUpdate.downloadStarting { task.cancelled }) throw YoutubeDL.CanceledException()
        try {
            val request = YoutubeDLRequest(task.url).apply {
                addCommands(listOf(
                    "--load-info-json", info.absolutePath,
                    "--simulate", "--no-warnings", "--no-playlist",
                    "--print", "%(format_id)s",
                ) + Formats.sectionSelection(task.format, task.quality, window))
            }
            val out = YoutubeDL.getInstance().execute(request, task.id).out
            return out.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }
                ?: throw Hls.Unsupported("yt-dlp chose no format")
        } finally {
            YtdlpUpdate.downloadFinished()
        }
    }

    /**
     * A section through [HlsSection]: yt-dlp only picks the formats from the cached
     * info, the segments of the window come in parallel and are muxed into one MP4
     * (M4A) whose time 0 is known exactly. Returns the file and the section's range in
     * it, or null after cleaning up on any failure (the caller then uses yt-dlp's
     * section download). Throws only when the task was cancelled.
     */
    private fun downloadSectionHls(task: Task, dir: File, range: ClipRange, window: ClipRange): Pair<File, ClipRange?>? {
        if (task.format !in setOf("mp4", "webm", "m4a")) return null
        val started = Timing.now()
        try {
            val info = cachedInfo(task) ?: fetchInfo(task) ?: return null
            if (task.cancelled) throw YoutubeDL.CanceledException()
            val json = info.readText()
            if (!HlsSection.hasHls(json)) throw Hls.Unsupported("no HLS formats")
            var t = Timing.now()
            val ids = selectFormats(task, info, window)
            Timing.log("select", t, "formats=${ids.replace(Regex("[^\\w+.-]"), "")}")
            val plan = HlsSection.plan(json, ids, audioOnly = task.format == "m4a")
            if (task.title == null) task.title = plan.title
            task.state = "running"
            task.progress = 0.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
            val percent = MonotonicPercent()
            val eta = EtaEstimator()
            t = Timing.now()
            val out = HlsSection.download(
                plan, range, window, dir, task.calls, { task.cancelled },
                // The section is cut while the segments are put together.
                onPhase = { setClipping(task) },
                onCutProgress = { pct ->
                    synchronized(task) {
                        task.progress = pct.toDouble()
                        emit(task)
                        updateNotification()
                    }
                },
            ) { done, total ->
                synchronized(task) {
                    if (task.state != "running") return@synchronized
                    task.progress = percent.update(done, total)
                    task.eta = eta.update(SystemClock.elapsedRealtime(), done, total)
                    emit(task)
                    updateNotification()
                }
            }
            Timing.log("hls-section", started, "segments=${out.segments} bytes=${out.bytes}")
            task.path = "hls"
            val named = File(dir, Clips.fileName(out.file.name, range, Clips.outputExtension(task.format)))
            if (named.name != out.file.name && !out.file.renameTo(named)) throw IOException("could not rename the section")
            return named to null
        } catch (e: Throwable) {
            if (task.cancelled || e is YoutubeDL.CanceledException || e is InterruptedException) {
                throw YoutubeDL.CanceledException()
            }
            // Only our own messages: others (OkHttp, files) may hold a link or a title.
            val reason = when (e) {
                is Hls.Unsupported, is HlsSection.HttpError -> "${e.javaClass.simpleName}: ${e.message}"
                else -> e.javaClass.simpleName
            }
            Log.w(TAG, "own HLS section download failed ($reason), using yt-dlp")
            Timing.log("hls-section-failed", started, "reason=$reason")
            if (e is HlsSection.HttpError && e.code in 401..410) {
                InfoCache.invalidate(Storage.infoCacheDir(this), task.url)
            }
            dir.listFiles()?.forEach { it.deleteRecursively() }
            task.calls.clear()
            task.state = "fetching"
            task.progress = -1.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
            return null
        }
    }

    /** What the TikTok path delivered: [files], and whether they are a photo post's pictures. */
    private class WorkerResult(val files: List<File>, val pictures: Boolean)

    /**
     * The TikTok path: the `grabbit-api` Worker resolves the link, the files come
     * straight from TikTok's CDN. A photo post → its pictures ([downloadTikTokPictures],
     * any format; a failure there is reported, yt-dlp can't save pictures). A video →
     * [downloadTikTokVideo] for mp4/m4a. Null when the Worker failed, or the video needs
     * yt-dlp (webm/mp3, or any failure on the video path), so the caller uses yt-dlp.
     */
    private fun downloadViaWorker(task: Task, dir: File): WorkerResult? {
        val track: (okhttp3.Call?) -> Unit = { c ->
            if (c != null) {
                task.calls.add(c)
                if (task.cancelled) c.cancel()
            } else {
                task.calls.clear()
            }
        }
        val video = try {
            WorkerClient.resolve(task.url, track)
        } catch (e: Throwable) {
            if (task.cancelled || e is InterruptedException) throw YoutubeDL.CanceledException()
            Log.w(TAG, "TikTok Worker failed, using yt-dlp: ${e.javaClass.simpleName}")
            return null
        } finally {
            task.calls.clear()
        }
        if (task.cancelled) throw YoutubeDL.CanceledException()
        if (video.isPhotoPost) return WorkerResult(downloadTikTokPictures(task, dir, video), pictures = true)
        if (!TikTok.handles(task.format)) return null
        return downloadTikTokVideo(task, dir, video)?.let { WorkerResult(listOf(it), pictures = false) }
    }

    /** A photo post's pictures, in order, in the task's image format (like an Instagram post's). */
    private fun downloadTikTokPictures(task: Task, dir: File, video: TikTok.Video): List<File> {
        task.title = video.displayTitle
        val t = Timing.now()
        val n = video.pictures.size
        val ext = ImageFiles.extension(task.imageFormat)
        val files = downloadPostItems(
            task, n,
            dest = { i -> File(dir, TikTok.pictureFileName(video.title ?: video.uploader, video.id, i, n, ext)) },
            isVideo = { false },
        ) { i, raw, onBytes ->
            WorkerClient.download(video.pictures[i], raw, task.calls, { task.cancelled }, onBytes)
        }
        Timing.log("tiktok-pictures", t, "items=$n format=${task.imageFormat}")
        return files
    }

    /**
     * Downloads the [n] items of a post into the files [dest] in order (pictures through
     * a raw file and [ImageConverter] in the task's image format, videos as they come),
     * with state `running` and progress = items done + the current item's bytes.
     * [fetch] downloads item i into a file, reporting (bytes, total or 0).
     */
    private fun downloadPostItems(
        task: Task,
        n: Int,
        dest: (Int) -> File,
        isVideo: (Int) -> Boolean,
        fetch: (Int, File, (Long, Long) -> Unit) -> Unit,
    ): List<File> {
        task.state = "running"
        task.progress = 0.0
        task.eta = -1
        emit(task, force = true)
        updateNotification(force = true)
        val files = mutableListOf<File>()
        try {
            for (i in 0 until n) {
                if (task.cancelled) throw YoutubeDL.CanceledException()
                val out = dest(i)
                val video = isVideo(i)
                val raw = if (video) out else File(out.parentFile, "item_${i + 1}.download")
                fetch(i, raw) { done, total ->
                    synchronized(task) {
                        val part = if (total > 0) done.toDouble() / total else 0.0
                        task.progress = (i + part.coerceIn(0.0, 1.0)) * 100.0 / n
                        emit(task)
                        updateNotification()
                    }
                }
                if (!video) ImageConverter.save(raw, out, task.imageFormat)
                files += out
            }
        } catch (e: Throwable) {
            if (task.cancelled || e is InterruptedException) throw YoutubeDL.CanceledException()
            throw e
        }
        return files
    }

    /**
     * A TikTok video from the Worker's answer. A video-only gear and its sound are
     * downloaded in parallel and muxed ([Muxer]); M4A from a separate sound file is
     * remuxed. Returns null on any failure (after cleaning up), so the caller uses yt-dlp
     * instead; throws only when the task was cancelled.
     */
    private fun downloadTikTokVideo(task: Task, dir: File, video: TikTok.Video): File? {
        try {
            val choice = TikTok.choose(video, task.format, task.quality) ?: return null
            if (task.title == null) task.title = video.title
            val mp4 = File(dir, TikTok.fileName(video.title, video.id, "mp4"))
            val m4a = File(dir, TikTok.fileName(video.title, video.id, "m4a"))
            val jobs = mutableListOf<Pair<TikTok.Media, File>>()
            // Raw DASH parts get their own names; only the muxed result is kept.
            val videoFile = choice.video?.let { if (choice.audio == null) mp4 else File(dir, "video.part.mp4") }
            val audioFile = choice.audio?.let { File(dir, "audio.part.mp4") }
            choice.video?.let { jobs += it to videoFile!! }
            choice.audio?.let { jobs += it to audioFile!! }
            task.state = "running"
            task.progress = 0.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
            val progress = TikTok.Progress(jobs.map { it.first.size }, System.nanoTime())
            WorkerClient.downloadAll(jobs, task.calls, { task.cancelled }) { i, done, total ->
                val (pct, eta) = progress.update(i, done, total, System.nanoTime())
                synchronized(task) {
                    task.progress = pct
                    task.eta = eta
                    emit(task)
                    updateNotification()
                }
            }
            if (task.cancelled) throw YoutubeDL.CanceledException()

            if (videoFile != null && audioFile != null) {
                setProcessing(task)
                Muxer.mux(listOf(videoFile to Muxer.VIDEO, audioFile to Muxer.AUDIO), mp4) { task.cancelled }
                videoFile.delete()
                audioFile.delete()
            }
            if (audioFile != null && videoFile == null) {
                // M4A: the sound file is a fragmented MP4; make it a normal M4A.
                setProcessing(task)
                Muxer.mux(listOf(audioFile to Muxer.AUDIO), m4a) { task.cancelled }
                audioFile.delete()
                return m4a
            }
            // M4A sections are cut from the MP4 by cutSection (audio only).
            if (task.format != "m4a" || task.clip != null) return mp4
            setProcessing(task)
            Clipper.extractAudio(this, mp4, m4a, { task.cancelled }) {}
            mp4.delete()
            return m4a
        } catch (e: Throwable) {
            if (task.cancelled || e is YoutubeDL.CanceledException || e is InterruptedException ||
                e is Clipper.CancelledException
            ) throw YoutubeDL.CanceledException()
            Log.w(TAG, "TikTok via Worker failed, using yt-dlp: ${e.javaClass.simpleName}")
            dir.listFiles()?.forEach { it.deleteRecursively() }
            task.state = "fetching"
            task.progress = -1.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
            return null
        } finally {
            task.calls.clear()
        }
    }

    /**
     * The Instagram post path: [InstagramClient] reads the post; if it has pictures,
     * every item is downloaded into [dir] (pictures in the task's image format, videos as
     * the MP4 Instagram serves) and the files are returned in the post's order. Null
     * when the post has only videos (yt-dlp downloads those with all its format options)
     * or could not be read (the reason is kept in [Task.instagramError] and yt-dlp tries;
     * see [ytdlpAfterInstagram]). Throws when downloading the items fails (yt-dlp can't
     * save pictures) or on cancel.
     */
    private fun downloadInstagramPost(task: Task, dir: File): List<File>? {
        val track: (okhttp3.Call?) -> Unit = { c ->
            if (c != null) {
                task.calls.add(c)
                if (task.cancelled) c.cancel()
            } else {
                task.calls.clear()
            }
        }
        val post = try {
            InstagramClient.post(task.url, track, this) { task.cancelled }
        } catch (e: Throwable) {
            if (task.cancelled || e is InterruptedException) throw YoutubeDL.CanceledException()
            Log.w(TAG, "Instagram post extractor failed, trying yt-dlp: ${e.javaClass.simpleName}")
            task.instagramError = e as? Instagram.InstagramException
                ?: Instagram.InstagramException(if (isOnline()) "unknown" else "network", e.message ?: "")
            return null
        } finally {
            task.calls.clear()
        }
        if (!post.hasImages) return null
        task.title = post.title
        val t = Timing.now()
        val n = post.items.size
        val isVideo = { i: Int -> post.items[i].type == Instagram.Type.VIDEO }
        val files = downloadPostItems(
            task, n,
            dest = { i ->
                File(dir, Instagram.fileName(post, i, n, if (isVideo(i)) "mp4" else ImageFiles.extension(task.imageFormat)))
            },
            isVideo = isVideo,
        ) { i, raw, onBytes ->
            InstagramClient.download(post.items[i].url, raw, task.calls, { task.cancelled }, onBytes)
        }
        Timing.log("instagram-download", t, "items=$n images=${post.imageCount} format=${task.imageFormat}")
        return files
    }

    /**
     * yt-dlp after the Instagram extractor gave up: if yt-dlp fails as well in a way
     * that says nothing better (no video in the post, unknown, login), the extractor's
     * reason is reported (e.g. Instagram wants a login, the post is gone).
     */
    private fun ytdlpAfterInstagram(task: Task, download: () -> File): File {
        val reason = task.instagramError ?: return download()
        try {
            return download()
        } catch (e: Throwable) {
            if (task.cancelled || e is YoutubeDL.CanceledException || e is InterruptedException) throw e
            val code = Errors.code(e.message ?: "")
            if (code in setOf("unsupported", "unknown", "login_required") && reason.code != "unknown") throw reason
            throw e
        }
    }

    private fun setClipping(task: Task) {
        synchronized(task) {
            task.state = "clipping"
            task.progress = 0.0
            task.eta = -1
            emit(task, force = true)
            updateNotification(force = true)
        }
    }

    private fun setProcessing(task: Task) {
        task.state = "processing"
        task.progress = -1.0
        task.eta = -1
        emit(task, force = true)
        updateNotification(force = true)
    }

    /**
     * State "clipping": cuts [range] (position in [file]) out of the downloaded [file]
     * and deletes it. Returns the section's file (same folder, [clip], the section's
     * position in the whole video, in the name).
     */
    private fun cutSection(task: Task, file: File, range: ClipRange, clip: ClipRange): Pair<File, Clipper.Path> {
        if (task.cancelled) throw YoutubeDL.CanceledException()
        task.state = "clipping"
        task.progress = 0.0
        task.eta = -1
        emit(task, force = true)
        updateNotification(force = true)
        val out = File(file.parentFile, Clips.fileName(file.name, clip, Clips.outputExtension(task.format)))
        val how = try {
            Clipper.clip(
                this, file, out, range, audioOnly = Formats.isAudio(task.format),
                cancelled = { task.cancelled },
            ) { pct ->
                task.progress = pct.toDouble()
                emit(task)
                updateNotification()
            }
        } catch (e: Clipper.CancelledException) {
            throw YoutubeDL.CanceledException()
        }
        if (out.canonicalPath != file.canonicalPath) file.delete()
        return out to how
    }

    /**
     * One yt-dlp run. No yt-dlp update can start while it is running. [window]: download
     * only that part (a section); else the whole video.
     */
    private fun download(
        task: Task, dir: File, titleFile: File, pathFile: File, mkvFallback: Boolean,
        window: ClipRange? = null, info: File? = null,
        url: String = task.url,
        /** Own `-f …` (and merge) arguments instead of the task's format/quality ([redownloadSmall]). */
        formatOverride: List<String>? = null,
    ) {
        val request = YoutubeDLRequest(url)
        synchronized(task) {
            task.full = null
            task.fullEta = YtdlpProgress.etaEstimator()
            task.fullPercent = MonotonicPercent()
            task.sizesFile = if (window == null) File(titleFile.parentFile, "sizes.txt").also { it.delete() } else null
        }
        // yt-dlp then skips the extraction (the link it also gets is ignored).
        if (info != null) request.addCommands(listOf("--load-info-json", info.absolutePath))
        request.addCommands(
            listOf(
                "--no-playlist",
                "--no-mtime",
                "--restrict-filenames",
                "--socket-timeout", "30",
                // Without --cache-dir youtubedl-android adds --no-cache-dir, so yt-dlp
                // would fetch YouTube's player JS and re-solve its challenges (in QuickJS)
                // on every run. A persistent cache makes repeat downloads start much faster.
                "--cache-dir", Storage.ytdlpCacheDir(this).absolutePath,
                // Download fragmented formats (HLS/DASH) 4 fragments at a time.
                "--concurrent-fragments", "4",
                "--retries", "3",
                "-P", dir.absolutePath,
                // Title (cut to 60 bytes) plus id, so the name is never empty.
                "-o", "%(title).60B_%(id).24B.%(ext)s",
                // Unlike --print these do not switch yt-dlp to quiet/simulate mode.
                "--print-to-file", "before_dl:%(title)s", titleFile.absolutePath,
                "--print-to-file", "after_move:%(filepath)s", pathFile.absolutePath,
            ) + if (window != null) {
                formatOverride?.plus(listOf("--download-sections", Sections.spec(window)))
                    ?: Formats.sectionArgs(task.format, task.quality, window)
            } else (formatOverride ?: Formats.args(task.format, task.quality, mkvFallback, forSection = task.clip != null)) + listOf(
                // Raw byte counts and the sizes of all requested formats: progress and
                // ETA over the whole download ([YtdlpProgress]), not per file.
                "--newline",
                "--progress-template", YtdlpProgress.TEMPLATE,
                "--print-to-file", YtdlpProgress.SIZES_PRINT, task.sizesFile!!.absolutePath,
            )
        )
        if (!YtdlpUpdate.downloadStarting { task.cancelled }) throw YoutubeDL.CanceledException()
        try {
            YoutubeDL.getInstance().execute(request, task.id) { progress, eta, line ->
                onOutput(task, progress, eta, line, titleFile)
            }
        } finally {
            YtdlpUpdate.downloadFinished()
        }
    }

    /** A full disk is reported as such even offline; otherwise offline means "network". */
    private fun errorCode(raw: String): String {
        val code = Errors.code(raw)
        return if (code != "storage" && !isOnline()) "network" else code
    }

    /** Lets the owning activity react to its result having gone to a notification. */
    private fun tellOwner(task: Task) {
        val owner = task.owner.get() ?: return
        main.post { owner.onResultNotified(task.id) }
    }

    private fun reportCancelled(task: Task) {
        task.state = "cancelled"
        finishTask(task)
        emit(task, force = true, errorCode = "cancelled")
    }

    private fun onOutput(task: Task, progress: Float, eta: Long, line: String, titleFile: File) {
        if (task.title == null) readTitle(task, titleFile)
        val previous = task.state
        val trimmed = line.trim()
        when {
            trimmed.startsWith("[Merger]") || trimmed.startsWith("[ExtractAudio]") ||
                trimmed.startsWith("[VideoRemuxer]") || trimmed.startsWith("[VideoConvertor]") ||
                trimmed.startsWith("[Fixup") || trimmed.startsWith("[Metadata]") ->
                task.state = "processing"
            trimmed.startsWith("[download]") -> task.state = "running"
        }
        val line = if (task.state == "running") YtdlpProgress.parse(trimmed) else null
        if (line != null || task.state == "running" && task.full != null) {
            // A full download (see download()): bytes over all files.
            if (line != null) {
                val full = task.full ?: YtdlpProgress(
                    runCatching { task.sizesFile?.takeIf { it.isFile }?.readText() }.getOrNull()
                        ?.let(YtdlpProgress::expectedSizes) ?: emptyMap()
                ).also { task.full = it }
                val (done, total) = full.update(line)
                task.progress = task.fullPercent.update(done, total).takeIf { total > 0 } ?: -1.0
                task.eta = task.fullEta.update(SystemClock.elapsedRealtime(), done, total)
            }
        } else if (task.state == "running") {
            val p = if (progress in 0f..100f) progress.toDouble() else -1.0
            // A new stream (yt-dlp counts 0→100 per stream) or a new phase: start over.
            if (previous != "running" || p >= 0 && task.progress >= 0 && p + 5 < task.progress) {
                task.etaSmoother.reset()
            }
            task.progress = p
            task.eta = task.etaSmoother.update(SystemClock.elapsedRealtime(), if (eta >= 0) eta.toInt() else -1)
        } else {
            task.eta = -1
        }
        emit(task, force = previous != task.state)
        updateNotification(force = previous != task.state)
    }

    private fun readTitle(task: Task, titleFile: File) {
        if (task.title != null || !titleFile.isFile) return
        val title = runCatching { titleFile.readLines().firstOrNull()?.trim() }.getOrNull()
        if (!title.isNullOrEmpty() && title != "NA") task.title = title
    }

    /** The path yt-dlp reported after its last move, else the biggest finished file in [dir]. */
    private fun resolveOutput(dir: File, pathFile: File): File? {
        val reported = runCatching {
            pathFile.readLines().lastOrNull { it.isNotBlank() }?.trim()?.let(::File)
        }.getOrNull()
        if (reported != null && reported.isFile && reported.length() > 0) return reported
        return dir.listFiles()
            ?.filter { it.isFile && it.length() > 0 && it.extension !in setOf("part", "ytdl", "tmp") }
            ?.maxByOrNull { it.length() }
    }

    private fun isOnline(): Boolean = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) cm.activeNetwork != null
        else @Suppress("DEPRECATION") (cm.activeNetworkInfo?.isConnected == true)
    }.getOrDefault(true)

    // ---- gallery copy ---------------------------------------------------------------------

    /**
     * Copies into Movies/Grabbit (video), Music/Grabbit (audio) or Pictures/Grabbit
     * (pictures) and returns the uri.
     * API 29+: MediaStore, no permission. API 24–28: direct file copy, which needs
     * WRITE_EXTERNAL_STORAGE (requested by the activity); returns null when it was declined.
     */
    private fun copyToGallery(file: File, mime: String): String? {
        val audio = mime.startsWith("audio/")
        val image = mime.startsWith("image/")
        val folder = when {
            audio -> Environment.DIRECTORY_MUSIC
            image -> Environment.DIRECTORY_PICTURES
            else -> Environment.DIRECTORY_MOVIES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
            val collection = when {
                audio -> MediaStore.Audio.Media.getContentUri(volume)
                image -> MediaStore.Images.Media.getContentUri(volume)
                else -> MediaStore.Video.Media.getContentUri(volume)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Grabbit")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            try {
                contentResolver.openOutputStream(uri)!!.use { out ->
                    file.inputStream().use { it.copyTo(out, 1 shl 16) }
                }
                contentResolver.update(
                    uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null, null,
                )
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
            return uri.toString()
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "storage permission declined; skipping gallery copy")
            return null
        }
        @Suppress("DEPRECATION")
        val targetDir = File(Environment.getExternalStoragePublicDirectory(folder), "Grabbit")
        targetDir.mkdirs()
        // Don't overwrite another download's copy (post pictures often share a name pattern).
        var target = File(targetDir, file.name)
        var i = 2
        while (target.exists()) target = File(targetDir, "${file.nameWithoutExtension}-${i++}.${file.extension}")
        file.copyTo(target)
        MediaScannerConnection.scanFile(this, arrayOf(target.absolutePath), arrayOf(mime), null)
        return Uri.fromFile(target).toString()
    }

    // ---- notifications --------------------------------------------------------------------

    private fun pendingFlags() =
        PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        pendingFlags(),
    )

    private fun statusOf(task: Task): String = when (task.state) {
        "queued" -> "Waiting…"
        "fetching" -> "Getting video info…"
        "processing" -> "Processing…"
        "converting" -> if (task.progress > 0) "Making a smaller copy… ${task.progress.toInt()} %" else "Making a smaller copy…"
        "clipping" -> if (task.progress > 0) "Cutting… ${task.progress.toInt()} %" else "Cutting…"
        else -> {
            val what = if (task.clip != null) "Downloading section" else "Downloading"
            if (task.progress >= 0) "$what ${task.progress.toInt()} %" else "$what…"
        }
    }

    /**
     * The one foreground notification. One task: its title, status, progress and Cancel.
     * Several (the queue): "2 downloading, 3 waiting", the first working task's status and
     * progress, a line per task, and "Cancel all".
     */
    private fun buildNotification(): Notification {
        val all = synchronized(order) { order.toList() }.mapNotNull { tasks[it] }
        val waiting = all.filter { it.state == "queued" }
        val working = all - waiting.toSet()
        val task = working.firstOrNull() ?: all.firstOrNull()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent())
        if (task == null) {
            return builder.setContentTitle("Grabbit")
                .setContentText(if (updating) "Updating the downloader…" else null)
                .setProgress(0, 0, true).build()
        }
        val status = statusOf(task)
        val indeterminate = task.state !in setOf("running", "clipping", "converting") || task.progress < 0
        builder.setProgress(100, task.progress.toInt().coerceIn(0, 100), indeterminate)
        if (all.size == 1) {
            val cancelIntent = PendingIntent.getService(
                this, task.id.hashCode(),
                Intent(this, DownloadService::class.java)
                    .setAction(ACTION_CANCEL)
                    .putExtra(EXTRA_TASK_ID, task.id),
                pendingFlags(),
            )
            return builder
                .setContentTitle(task.title ?: "Grabbit")
                .setContentText(status)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
                .build()
        }
        val cancelAll = PendingIntent.getService(
            this, ACTION_CANCEL_ALL.hashCode(),
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL_ALL),
            pendingFlags(),
        )
        val label = { t: Task -> t.title ?: Urls.host(t.url).ifEmpty { "Download" } }
        val inbox = NotificationCompat.InboxStyle()
        all.take(6).forEach { inbox.addLine("${label(it)} · ${statusOf(it)}") }
        if (all.size > 6) inbox.setSummaryText("+${all.size - 6} more")
        return builder
            .setContentTitle(DownloadQueue.summary(working.size, waiting.size))
            .setContentText("${label(task)} · $status")
            .setStyle(inbox)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel all", cancelAll)
            .build()
    }

    @Synchronized
    private fun updateNotification(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotification < 700) return
        lastNotification = now
        if (tasks.isEmpty()) return
        runCatching { notificationManager.notify(NOTIFICATION_ID, buildNotification()) }
    }

    /**
     * "Download finished": tap opens the file, the Share action opens the share
     * sheet. Activities are started straight from the notification (no service or
     * receiver in between, which Android 12+ blocks), with a read grant on the
     * FileProvider uri.
     */
    private fun notifyDone(
        task: Task, files: List<File>, mimes: List<String>, copyFailed: Boolean, finishedText: String? = null,
    ) {
        runCatching {
            val code = task.id.hashCode()
            val chooser = FileShare.chooser(this, files, mimes)
            // Several files (an Instagram post): tapping shares them all, like History.
            val view = if (files.size == 1) FileShare.view(this, files[0], mimes[0]) else chooser
            val open =
                if (files.size > 1 || view.resolveActivity(packageManager) != null) {
                    PendingIntent.getActivity(this, code, view, pendingFlags())
                } else {
                    openAppIntent()
                }
            val share = PendingIntent.getActivity(this, code, chooser, pendingFlags())
            val finished = finishedText
                ?: if (files.size > 1) "Download finished · ${files.size} items" else "Download finished"
            val text =
                if (copyFailed) "$finished. Couldn't save a copy to your gallery."
                else finished
            val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(task.title ?: "Grabbit")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(open)
                .addAction(android.R.drawable.ic_menu_share, "Share", share)
                .apply {
                    // A finished video: "Smaller copy" opens the app, which makes it and shares it.
                    if (finishedText == null && files.size == 1 && mimes[0].startsWith("video/")) {
                        addAction(android.R.drawable.ic_menu_share, "Share smaller", PendingIntent.getActivity(
                            this@DownloadService, code + 1,
                            MainActivity.smallCopyIntent(this@DownloadService, files[0], task.title),
                            pendingFlags(),
                        ))
                    }
                }
                .build()
            notificationManager.notify(code, notification)
        }.onFailure { Log.e(TAG, "result notification failed", it) }
    }

    private fun notifyFailed(task: Task, text: String = "Download failed") {
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(task.title ?: "Grabbit")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        runCatching { notificationManager.notify(task.id.hashCode(), notification) }
    }
}
