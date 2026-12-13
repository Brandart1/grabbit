package io.github.brandart1.grabbit

import android.os.Bundle

/** Launcher activity: runs Dart main() (settings, paste-a-link, history). */
class MainActivity : GrabbitActivity() {
    /**
     * What the Grab page shows: the newest download started here. An earlier grab that is
     * still queued or running when a newer one starts can't be presented any more; its
     * result goes to a notification.
     */
    @Volatile private var shownDownload: String? = null

    override fun presents(taskId: String) = taskId == shownDownload

    override fun onDownloadStarted(taskId: String) {
        shownDownload = taskId
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Downloads that were waiting when the process was killed go on now.
        DownloadService.restorePersisted(this)
    }
}
