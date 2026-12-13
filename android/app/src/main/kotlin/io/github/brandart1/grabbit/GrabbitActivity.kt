package io.github.brandart1.grabbit

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File

/** Wires the channels from docs/channel-contract.md; shared by MainActivity and ShareActivity. */
abstract class GrabbitActivity : FlutterActivity() {
    private val main = Handler(Looper.getMainLooper())
    protected var methodChannel: MethodChannel? = null
    private var sink: EventChannel.EventSink? = null
    private var pendingNotificationResult: MethodChannel.Result? = null

    /** Between onStart and onStop, i.e. on screen (maybe behind a permission dialog). */
    @Volatile
    private var started = false

    /** The share pop-up's link and download (see `getShareTask`); null in the full app. */
    protected open fun shareTask(): Map<String, Any?>? = null

    /** MainActivity: a "Share smaller" request from a notification, taken once (`takeSmallCopyRequest`). */
    protected open fun takeSmallCopyRequest(): Map<String, Any?>? = null

    /** Closes this activity (ShareActivity also removes its task). */
    protected open fun close() = finish()

    /** Whether this activity's Flutter UI is (still) the one presenting [taskId]. */
    protected open fun presents(taskId: String): Boolean = true

    /** Main thread. Dart started [taskId] from this activity. */
    protected open fun onDownloadStarted(taskId: String) {}

    /** Main thread. Dart started the smaller copy [taskId] from this activity. */
    protected open fun onSmallCopyStarted(taskId: String) {}

    /**
     * True if the result of [taskId] can be handed to this activity's UI now: it is on
     * screen (so it may open the share sheet) and still showing that download.
     */
    fun canPresent(taskId: String): Boolean =
        started && !isFinishing && !isDestroyed && presents(taskId)

    /**
     * Main thread. The service posted a notification for [taskId] because this
     * activity could not present the result.
     */
    open fun onResultNotified(taskId: String) {}

    override fun onStart() {
        super.onStart()
        started = true
    }

    override fun onStop() {
        started = false
        super.onStop()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        methodChannel = MethodChannel(messenger, METHOD_CHANNEL).also {
            it.setMethodCallHandler(::onMethodCall)
        }
        EventChannel(messenger, EVENT_CHANNEL).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                sink?.let(ProgressBus::remove)
                sink = events
                ProgressBus.add(events)
            }

            override fun onCancel(arguments: Any?) {
                sink?.let(ProgressBus::remove)
                sink = null
            }
        })
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        sink?.let(ProgressBus::remove)
        sink = null
        methodChannel?.setMethodCallHandler(null)
        methodChannel = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    private fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "getShareTask" -> result.success(shareTask())
                "startDownload" -> startDownload(call, result)
                "startSmallCopy" -> startSmallCopy(call, result)
                "takeSmallCopyRequest" -> result.success(takeSmallCopyRequest())
                "getInfo" -> getInfo(call, result)
                "getWorkerInfo" -> getWorkerInfo(call, result)
                "getPostInfo" -> getPostInfo(call, result)
                "cancelDownload" -> {
                    val taskId = call.argument<String>("taskId")
                        ?: return result.error("bad_args", "taskId missing", null)
                    DownloadService.cancel(taskId)
                    result.success(null)
                }
                "shareFile" -> sendFile(call, result, view = false)
                "openFile" -> sendFile(call, result, view = true)
                "shareFiles" -> shareFiles(call, result)
                "fileExists" -> {
                    val path = call.argument<String>("path")
                    result.success(path != null && File(path).isFile)
                }
                "getHistory" -> result.success(HistoryStore.json(this))
                "removeHistory" -> {
                    val path = call.argument<String>("path")
                        ?: return result.error("bad_args", "path missing", null)
                    result.success(HistoryStore.remove(this, path))
                }
                "showToast" -> {
                    val message = call.argument<String>("message")
                        ?: return result.error("bad_args", "message missing", null)
                    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                    result.success(null)
                }
                "updateYtDlp" -> updateYtDlp(result, YtdlpUpdate.Mode.MANUAL)
                "autoUpdateYtDlp" -> updateYtDlp(result, YtdlpUpdate.Mode.AUTO)
                "getYtDlpVersion" -> background(result) {
                    Ytdl.ensureInit(this)
                    YoutubeDL.getInstance().versionName(applicationContext)
                        ?: YoutubeDL.getInstance().version(applicationContext)
                }
                "requestNotificationPermission" -> requestNotificationPermission(result)
                "getSupportedAbis" -> result.success(Build.SUPPORTED_ABIS.toList())
                "finish" -> {
                    result.success(null)
                    close()
                }
                else -> result.notImplemented()
            }
        } catch (e: Exception) {
            result.error("native_error", e.message ?: e.javaClass.simpleName, null)
        }
    }

    private fun startDownload(call: MethodCall, result: MethodChannel.Result) {
        val url = call.argument<String>("url")?.trim()
        if (url.isNullOrEmpty()) return result.error("bad_args", "url missing", null)
        val format = call.argument<String>("format") ?: "mp4"
        val quality = call.argument<String>("quality") ?: "best"
        val keepCopy = call.argument<Boolean>("keepCopy") ?: false
        val imageFormat = DownloadSettings.imageFormatOf(call.argument<String>("imageFormat"))
        val clip = try {
            ClipRange.of(call.argument<Number>("clipStartMs"), call.argument<Number>("clipEndMs"))
        } catch (e: IllegalArgumentException) {
            return result.error("bad_args", e.message, null)
        }

        requestStoragePermissionIfNeeded(keepCopy)
        val taskId =
            DownloadService.start(
                this, url, format, quality, keepCopy, owner = this, clip = clip, imageFormat = imageFormat,
            )
        onDownloadStarted(taskId)
        result.success(taskId)
    }

    private fun startSmallCopy(call: MethodCall, result: MethodChannel.Result) {
        val path = call.argument<String>("path") ?: return result.error("bad_args", "path missing", null)
        val file = File(path)
        if (!file.isFile || !Storage.isInDownloads(this, file)) {
            return result.error("file_missing", "File no longer exists: $path", null)
        }
        val target = call.argument<Number>("targetBytes")?.toLong()?.takeIf { it > 0 } ?: SmallCopy.DEFAULT_TARGET_BYTES
        val taskId = DownloadService.startSmallCopy(this, file, call.argument<String>("title"), target, owner = this)
        onSmallCopyStarted(taskId)
        result.success(taskId)
    }

    /**
     * Android 7–9 only: the gallery copy needs the legacy storage permission.
     * The download starts right away; the copy is skipped if the user declines.
     */
    protected fun requestStoragePermissionIfNeeded(keepCopy: Boolean) {
        if (keepCopy && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
        }
    }

    private fun sendFile(call: MethodCall, result: MethodChannel.Result, view: Boolean) {
        val path = call.argument<String>("path")
            ?: return result.error("bad_args", "path missing", null)
        val file = File(path)
        if (!file.isFile || !Storage.isInDownloads(this, file)) {
            return result.error("file_missing", "File no longer exists: $path", null)
        }
        val mime = call.argument<String>("mimeType") ?: Formats.mimeFor(file)
        try {
            startActivity(
                if (view) FileShare.view(this, file, mime) else FileShare.chooser(this, file, mime)
            )
            result.success(null)
        } catch (e: ActivityNotFoundException) {
            result.error("no_app", "No app can handle this file", null)
        }
    }

    /** Several files at once (an Instagram post): ACTION_SEND_MULTIPLE. */
    private fun shareFiles(call: MethodCall, result: MethodChannel.Result) {
        val paths = call.argument<List<String>>("paths")
        if (paths.isNullOrEmpty()) return result.error("bad_args", "paths missing", null)
        val files = paths.map(::File)
        val missing = files.firstOrNull { !it.isFile || !Storage.isInDownloads(this, it) }
        if (missing != null) return result.error("file_missing", "File no longer exists: ${missing.path}", null)
        val given = call.argument<List<String>>("mimeTypes")
        val mimes = files.mapIndexed { i, f -> given?.getOrNull(i) ?: Formats.mimeFor(f) }
        try {
            startActivity(FileShare.chooser(this, files, mimes))
            result.success(null)
        } catch (e: ActivityNotFoundException) {
            result.error("no_app", "No app can handle these files", null)
        }
    }

    private fun updateYtDlp(result: MethodChannel.Result, mode: YtdlpUpdate.Mode) {
        Ytdl.io.execute {
            try {
                when (YtdlpUpdate.run(this, mode)) {
                    YtdlpUpdate.Result.UPDATED -> main.post { result.success("updated") }
                    YtdlpUpdate.Result.UP_TO_DATE -> main.post { result.success("up_to_date") }
                    YtdlpUpdate.Result.SKIPPED -> main.post { result.success("skipped") }
                    YtdlpUpdate.Result.BUSY ->
                        if (mode == YtdlpUpdate.Mode.MANUAL) {
                            main.post { result.error("busy", "A download is running", null) }
                        } else {
                            main.post { result.success("skipped") }
                        }
                }
            } catch (e: Throwable) {
                val message = generateSequence(e) { it.cause }
                    .mapNotNull { it.message }.firstOrNull() ?: e.javaClass.simpleName
                main.post { result.error("update_failed", message, null) }
            }
        }
    }

    /** yt-dlp process of the running `getInfo`; a newer call stops it. */
    @Volatile
    private var infoProcess: String? = null

    /**
     * Title, duration, thumbnail and a preview stream for the Grab page (`yt-dlp -J`,
     * with the same cache as downloads so YouTube's player JS is not fetched again).
     */
    private fun getInfo(call: MethodCall, result: MethodChannel.Result) {
        val url = call.argument<String>("url")?.trim()
        if (url.isNullOrEmpty()) return result.error("bad_args", "url missing", null)
        val processId = "info-" + java.util.UUID.randomUUID()
        infoProcess?.let { old -> Ytdl.io.execute { runCatching { YoutubeDL.getInstance().destroyProcessById(old) } } }
        infoProcess = processId
        // A Grab of the same link waits for this instead of extracting it again.
        val pending = InfoCache.begin(url)
        Ytdl.io.execute {
            val started = Timing.now()
            try {
                Ytdl.ensureInit(this)
                if (!YtdlpUpdate.downloadStarting { infoProcess != processId }) {
                    throw YoutubeDL.CanceledException()
                }
                val json = try {
                    val request = YoutubeDLRequest(url).apply {
                        addCommands(
                            listOf(
                                "--no-playlist", "-J", "--no-warnings",
                                "--socket-timeout", "30",
                                "--cache-dir", Storage.ytdlpCacheDir(this@GrabbitActivity).absolutePath,
                            )
                        )
                    }
                    YoutubeDL.getInstance().execute(request, processId).out
                } finally {
                    YtdlpUpdate.downloadFinished()
                }
                val info = InfoJson.parse(json)
                Timing.log("info", started, "bytes=${json.length}")
                // Kept for the download that usually follows (see InfoCache).
                runCatching { InfoCache.store(Storage.infoCacheDir(this), url, json) }
                main.post { result.success(info) }
            } catch (e: YoutubeDL.CanceledException) {
                main.post { result.error("cancelled", "A newer link was asked for", null) }
            } catch (e: Throwable) {
                val raw = e.message ?: e.javaClass.simpleName
                val code = if (infoProcess != processId) "cancelled" else Errors.code(raw)
                main.post { result.error(code, Errors.details(raw), null) }
            } finally {
                InfoCache.end(url, pending)
                if (infoProcess == processId) infoProcess = null
            }
        }
    }

    /**
     * `getInfo` for TikTok links from the `grabbit-api` Worker (no yt-dlp). Errors:
     * `unsupported` (not a TikTok link or the Worker is off) or `worker_failed`; Dart
     * then asks `getInfo`.
     */
    private fun getWorkerInfo(call: MethodCall, result: MethodChannel.Result) {
        val url = call.argument<String>("url")?.trim()
        if (url.isNullOrEmpty()) return result.error("bad_args", "url missing", null)
        if (!WorkerClient.enabled || !TikTok.isTikTok(url)) {
            return result.error("unsupported", "Not a link for the Worker", null)
        }
        Ytdl.io.execute {
            try {
                val info = TikTok.infoMap(WorkerClient.resolve(url))
                main.post { result.success(info) }
            } catch (e: Throwable) {
                main.post { result.error("worker_failed", e.message ?: e.javaClass.simpleName, null) }
            }
        }
    }

    /**
     * `getInfo` for Instagram post links (`/p/`) from our own extractor ([InstagramClient]),
     * plus `imageCount` / `videoCount`. Errors: `unsupported` (not a post link), else the
     * extractor's code (login_required, private, unavailable, network, unknown). Dart falls
     * back to `getInfo` (yt-dlp) for posts without pictures and on any error.
     */
    private fun getPostInfo(call: MethodCall, result: MethodChannel.Result) {
        val url = call.argument<String>("url")?.trim()
        if (url.isNullOrEmpty()) return result.error("bad_args", "url missing", null)
        if (Instagram.postShortcode(url) == null) {
            return result.error("unsupported", "Not an Instagram post link", null)
        }
        Ytdl.io.execute {
            try {
                val info = Instagram.infoMap(InstagramClient.post(url, context = applicationContext))
                main.post { result.success(info) }
            } catch (e: Instagram.InstagramException) {
                main.post { result.error(e.code, e.message, null) }
            } catch (e: Throwable) {
                val code = if (e is java.io.IOException) "network" else "unknown"
                main.post { result.error(code, e.message ?: e.javaClass.simpleName, null) }
            }
        }
    }

    private fun <T> background(result: MethodChannel.Result, block: () -> T) {
        Ytdl.io.execute {
            try {
                val value = block()
                main.post { result.success(value) }
            } catch (e: Throwable) {
                main.post { result.error("native_error", e.message ?: e.javaClass.simpleName, null) }
            }
        }
    }

    private fun requestNotificationPermission(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) {
            return result.success(true)
        }
        pendingNotificationResult?.success(false)
        pendingNotificationResult = result
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            pendingNotificationResult?.success(granted)
            pendingNotificationResult = null
        }
    }

    override fun onDestroy() {
        pendingNotificationResult?.success(false)
        pendingNotificationResult = null
        super.onDestroy()
    }

    companion object {
        const val METHOD_CHANNEL = "io.github.brandart1.grabbit/downloader"
        const val EVENT_CHANNEL = "io.github.brandart1.grabbit/progress"
        private const val REQ_NOTIFICATIONS = 4101
        private const val REQ_STORAGE = 4102
    }
}
