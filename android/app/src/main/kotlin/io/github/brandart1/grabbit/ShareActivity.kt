package io.github.brandart1.grabbit

import android.content.Intent
import io.flutter.embedding.android.FlutterActivityLaunchConfigs.BackgroundMode

/**
 * Share target (ACTION_SEND text/plain). Transparent window; the Dart entrypoint
 * `shareMain` draws a small dialog card over a dimmed backdrop.
 */
class ShareActivity : GrabbitActivity() {
    override fun getDartEntrypointFunctionName(): String = "shareMain"

    override fun getBackgroundMode(): BackgroundMode = BackgroundMode.transparent

    override fun sharedText(): String? =
        intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT)

    override fun close() = finishAndRemoveTask()

    /**
     * A second share while the dialog is still open (launchMode singleTask).
     * The Dart side has no handler for a new intent, so the activity is recreated:
     * shareMain starts again and reads the new text through getSharedText. A download
     * that was already running continues in the service.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (sharedText() != null) recreate()
    }
}
