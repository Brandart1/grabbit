package io.github.brandart1.grabbit

import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.io.File

/** Launcher activity: runs Dart main() (settings, paste-a-link, history). */
class MainActivity : GrabbitActivity() {
    /** "Share smaller" from a finished-download notification, until Dart takes it. */
    private var smallCopyRequest: Map<String, Any?>? = null

    /**
     * What the Grab page and the smaller-copy dialog show: the newest download and copy
     * started here. An earlier grab that is still queued or running when a newer one
     * starts can't be presented any more; its result goes to a notification.
     */
    @Volatile private var shownDownload: String? = null
    @Volatile private var shownSmallCopy: String? = null

    override fun presents(taskId: String) = taskId == shownDownload || taskId == shownSmallCopy

    override fun onDownloadStarted(taskId: String) {
        shownDownload = taskId
    }

    override fun onSmallCopyStarted(taskId: String) {
        shownSmallCopy = taskId
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) smallCopyRequest = requestOf(intent)
        super.onCreate(savedInstanceState)
        // Downloads that were waiting when the process was killed go on now.
        DownloadService.restorePersisted(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val request = requestOf(intent) ?: return
        smallCopyRequest = request
        methodChannel?.invokeMethod("smallCopyRequested", null)
    }

    override fun takeSmallCopyRequest(): Map<String, Any?>? = smallCopyRequest.also { smallCopyRequest = null }

    private fun requestOf(intent: Intent?): Map<String, Any?>? {
        if (intent?.action != ACTION_SMALL_COPY) return null
        val path = intent.getStringExtra(EXTRA_PATH) ?: return null
        return mapOf("path" to path, "title" to intent.getStringExtra(EXTRA_TITLE))
    }

    companion object {
        private const val ACTION_SMALL_COPY = "io.github.brandart1.grabbit.SMALL_COPY"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_TITLE = "title"

        /** Opens the app on the "smaller copy" dialog for [file]. */
        fun smallCopyIntent(context: Context, file: File, title: String?): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_SMALL_COPY)
                .putExtra(EXTRA_PATH, file.absolutePath)
                .putExtra(EXTRA_TITLE, title)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
