package io.github.brandart1.grabbit

import android.content.Intent
import android.os.Bundle
import io.flutter.embedding.android.FlutterActivityLaunchConfigs.BackgroundMode

/**
 * Share target (ACTION_SEND text/plain). Transparent window; the Dart entrypoint
 * `shareMain` draws a small dialog card over a dimmed backdrop.
 *
 * The download is started here, as soon as the intent arrives, with the default
 * settings Dart saved; the Dart pop-up attaches to it through `getShareTask` once
 * its engine is up.
 */
class ShareActivity : GrabbitActivity() {
    private var isShare = false
    private var shareUrl: String? = null

    /** The download the pop-up shows; an earlier one keeps running without it. */
    @Volatile
    private var shareTaskId: String? = null

    override fun getDartEntrypointFunctionName(): String = "shareMain"

    override fun getBackgroundMode(): BackgroundMode = BackgroundMode.transparent

    override fun onCreate(savedInstanceState: Bundle?) {
        var keepCopy = false
        // Downloads that were waiting when the process was killed go first, in their order.
        DownloadService.restorePersisted(this)
        if (savedInstanceState == null) {
            // Before super.onCreate, which sets up the Flutter engine.
            keepCopy = startShare(intent)
        } else {
            // Recreated by the system: don't download the same link twice.
            isShare = savedInstanceState.getBoolean(STATE_IS_SHARE)
            shareUrl = savedInstanceState.getString(STATE_URL)
            shareTaskId = savedInstanceState.getString(STATE_TASK)
        }
        super.onCreate(savedInstanceState)
        requestStoragePermissionIfNeeded(keepCopy)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_IS_SHARE, isShare)
        outState.putString(STATE_URL, shareUrl)
        outState.putString(STATE_TASK, shareTaskId)
    }

    /** Reads the share intent and starts its download. Returns the keepCopy setting used. */
    private fun startShare(intent: Intent?): Boolean {
        isShare = intent?.action == Intent.ACTION_SEND
        // Not getStringExtra: some apps send styled text (a Spanned).
        val text = if (isShare) intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else null
        shareUrl = Urls.extract(text)
        shareTaskId = null
        val url = shareUrl ?: return false
        val settings = FlutterPrefs.settings(this, url)
        shareTaskId = DownloadService.start(
            this, url, settings.format, settings.quality, settings.keepCopy, owner = this,
            imageFormat = settings.imageFormat,
        )
        return settings.keepCopy
    }

    override fun shareTask(): Map<String, Any?>? {
        if (!isShare) return null
        // A task the service no longer knows (the process was restarted) is not
        // reported; Dart then starts the download itself.
        val event = shareTaskId?.let(ProgressBus::snapshot)
        return mapOf(
            "url" to shareUrl,
            "taskId" to shareTaskId.takeIf { event != null },
            "event" to event,
        )
    }

    override fun presents(taskId: String) = taskId == shareTaskId

    /** Retry in the pop-up: Dart started a new download for the same link. */
    override fun onDownloadStarted(taskId: String) {
        shareTaskId = taskId
    }

    /** The result went to a notification because the pop-up was left; nothing more to show. */
    override fun onResultNotified(taskId: String) {
        if (taskId == shareTaskId && !canPresent(taskId)) close()
    }

    override fun close() = finishAndRemoveTask()

    /**
     * A second share while the pop-up is still open (launchMode singleTask). The
     * new link starts downloading right away and Dart is told to show it. The
     * earlier download keeps running in the service; its result lands in History
     * and in a "Download finished" notification.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action != Intent.ACTION_SEND) return
        requestStoragePermissionIfNeeded(startShare(intent))
        methodChannel?.invokeMethod("shareChanged", null)
    }

    private companion object {
        const val STATE_IS_SHARE = "isShare"
        const val STATE_URL = "shareUrl"
        const val STATE_TASK = "shareTaskId"
    }
}
