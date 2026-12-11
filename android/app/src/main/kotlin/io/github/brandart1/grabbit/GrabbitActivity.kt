package io.github.brandart1.grabbit

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.yausername.youtubedl_android.YoutubeDL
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

    /** EXTRA_TEXT of the share intent, null when this is not a share launch. */
    protected open fun sharedText(): String? = null

    /** Closes this activity (ShareActivity also removes its task). */
    protected open fun close() = finish()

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
                "getSharedText" -> result.success(sharedText())
                "startDownload" -> startDownload(call, result)
                "cancelDownload" -> {
                    val taskId = call.argument<String>("taskId")
                        ?: return result.error("bad_args", "taskId missing", null)
                    DownloadService.cancel(taskId)
                    result.success(null)
                }
                "shareFile" -> sendFile(call, result, view = false)
                "openFile" -> sendFile(call, result, view = true)
                "fileExists" -> {
                    val path = call.argument<String>("path")
                    result.success(path != null && File(path).isFile)
                }
                "updateYtDlp" -> updateYtDlp(result)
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

        // Android 7–9 only: the gallery copy needs the legacy storage permission.
        // The download starts right away; the copy is skipped if the user declines.
        if (keepCopy && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
        }
        result.success(DownloadService.start(this, url, format, quality, keepCopy))
    }

    private fun sendFile(call: MethodCall, result: MethodChannel.Result, view: Boolean) {
        val path = call.argument<String>("path")
            ?: return result.error("bad_args", "path missing", null)
        val file = File(path)
        if (!file.isFile || !Storage.isInDownloads(this, file)) {
            return result.error("file_missing", "File no longer exists: $path", null)
        }
        val mime = call.argument<String>("mimeType") ?: Formats.mimeFor(file)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = if (view) {
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        } else {
            Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        }
        // ClipData makes the read grant reach the chooser's preview and the chosen app.
        intent.clipData = ClipData.newRawUri(file.name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            // NEW_TASK: Dart calls finish() right after shareFile returns, and
            // ShareActivity removes its whole task; the chooser must not be in it.
            if (view) {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                startActivity(
                    Intent.createChooser(intent, null).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                )
            }
            result.success(null)
        } catch (e: ActivityNotFoundException) {
            result.error("no_app", "No app can handle this file", null)
        }
    }

    private fun updateYtDlp(result: MethodChannel.Result) {
        Ytdl.io.execute {
            try {
                Ytdl.ensureInit(this)
                val status = YoutubeDL.getInstance()
                    .updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                val value =
                    if (status == YoutubeDL.UpdateStatus.DONE) "updated" else "up_to_date"
                main.post { result.success(value) }
            } catch (e: Throwable) {
                val message = generateSequence(e) { it.cause }
                    .mapNotNull { it.message }.firstOrNull() ?: e.javaClass.simpleName
                main.post { result.error("update_failed", message, null) }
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
