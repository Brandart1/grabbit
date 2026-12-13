package io.github.brandart1.grabbit

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Cuts a section out of a finished download, on the device and without yt-dlp or
 * ffmpeg (which are going away):
 * - video, M4A: androidx.media3 Transformer with a ClippingConfiguration. A start
 *   after 0 makes the Transformer re-encode the video (H.264, AAC audio), so the cut
 *   is exact and not on the previous keyframe. Output is always MP4 (also for WebM).
 * - MP3: [Mp3Cutter] (Android has no MP3 encoder).
 */
object Clipper {
    class ClipException(message: String, cause: Throwable? = null) : Exception(message, cause)

    class CancelledException : Exception("cancelled")

    private val main = Handler(Looper.getMainLooper())

    /**
     * Blocking; call from a worker thread. Writes the section of [input] to [output].
     * [onProgress] gets 0..100 (may not be called when the progress is unknown).
     * Throws [CancelledException] when [cancelled] turns true, [ClipException] on failure.
     */
    fun clip(
        context: Context,
        input: File,
        output: File,
        range: ClipRange,
        audioOnly: Boolean,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ) {
        output.delete()
        try {
            if (input.extension.equals("mp3", ignoreCase = true)) {
                input.inputStream().use { src ->
                    output.outputStream().use { dst -> Mp3Cutter.cut(src, dst, range) }
                }
            } else {
                transform(context.applicationContext, input, output, range, audioOnly, cancelled, onProgress)
            }
            if (!output.isFile || output.length() == 0L) throw ClipException("The section came out empty")
        } catch (e: Throwable) {
            output.delete()
            when (e) {
                is CancelledException, is ClipException -> throw e
                else -> throw ClipException(e.message ?: e.javaClass.simpleName, e)
            }
        }
    }

    /**
     * Blocking. The audio track of the video [input] as AAC in an M4A [output]
     * (TikTok MP4s have AAC audio, so this is a copy, not a re-encode).
     * Same exceptions as [clip].
     */
    fun extractAudio(
        context: Context,
        input: File,
        output: File,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ) {
        output.delete()
        try {
            transform(context.applicationContext, input, output, null, true, cancelled, onProgress)
            if (!output.isFile || output.length() == 0L) throw ClipException("The audio came out empty")
        } catch (e: Throwable) {
            output.delete()
            when (e) {
                is CancelledException, is ClipException -> throw e
                else -> throw ClipException(e.message ?: e.javaClass.simpleName, e)
            }
        }
    }

    /** [range] null = the whole file. */
    @OptIn(UnstableApi::class)
    private fun transform(
        context: Context,
        input: File,
        output: File,
        range: ClipRange?,
        audioOnly: Boolean,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ) {
        val finished = CountDownLatch(1)
        var failure: Throwable? = null
        // Only touched on the main thread (the Transformer's looper).
        var transformer: Transformer? = null

        main.post {
            try {
                val builder = Transformer.Builder(context)
                    .setLooper(Looper.getMainLooper())
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            finished.countDown()
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            failure = exportException
                            finished.countDown()
                        }
                    })
                // H.264 plays everywhere (also for WebM or VP9/AV1 "max" downloads).
                if (!audioOnly) builder.setVideoMimeType(MimeTypes.VIDEO_H264)
                val t = builder.build()
                val item = MediaItem.Builder()
                    .setUri(Uri.fromFile(input))
                    .apply {
                        if (range != null) setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(range.startMs)
                                .setEndPositionMs(range.endMs)
                                .build()
                        )
                    }
                    .build()
                val edited = EditedMediaItem.Builder(item).setRemoveVideo(audioOnly).build()
                val composition = Composition.Builder(EditedMediaItemSequence.Builder(edited).build())
                    // HDR "max" downloads: H.264 is written as SDR.
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()
                t.start(composition, output.absolutePath)
                transformer = t
            } catch (e: Throwable) {
                failure = e
                finished.countDown()
            }
        }

        val holder = ProgressHolder()
        while (!finished.await(400, TimeUnit.MILLISECONDS)) {
            if (cancelled()) {
                main.post { transformer?.cancel() }
                throw CancelledException()
            }
            main.post {
                val t = transformer ?: return@post
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(holder.progress.coerceIn(0, 100))
                }
            }
        }
        failure?.let { e ->
            val code = (e as? ExportException)?.errorCodeName
            throw ClipException(listOfNotNull(code, e.message).joinToString(": "), e)
        }
    }
}
