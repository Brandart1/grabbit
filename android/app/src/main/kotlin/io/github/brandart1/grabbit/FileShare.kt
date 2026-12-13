package io.github.brandart1.grabbit

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/** Intents that hand a downloaded file to other apps (FileProvider uri + read grant). */
object FileShare {
    fun uri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /** The system share sheet for [file]. */
    fun chooser(context: Context, file: File, mime: String): Intent {
        val uri = uri(context, file)
        val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        grant(send, file, uri)
        // NEW_TASK: the share pop-up removes its whole task right after; the chooser
        // must not be in it. Also needed when started from a notification.
        return Intent.createChooser(send, null).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
        )
    }

    /** The system share sheet for several files (ACTION_SEND_MULTIPLE; one file: [chooser]). */
    fun chooser(context: Context, files: List<File>, mimes: List<String>): Intent {
        if (files.size == 1) return chooser(context, files[0], mimes[0])
        val uris = ArrayList(files.map { uri(context, it) })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType(Formats.commonMime(mimes))
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        send.clipData = ClipData.newRawUri(files[0].name, uris[0]).apply {
            for (u in uris.drop(1)) addItem(ClipData.Item(u))
        }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, null).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
        )
    }

    /** Opens [file] in a player. */
    fun view(context: Context, file: File, mime: String): Intent {
        val uri = uri(context, file)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        grant(view, file, uri)
        return view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun grant(intent: Intent, file: File, uri: Uri) {
        // ClipData makes the read grant reach the chooser's preview and the chosen app.
        intent.clipData = ClipData.newRawUri(file.name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
