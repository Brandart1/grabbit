package io.github.brandart1.grabbit

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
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
 * ffmpeg:
 * - video, M4A: first [CopyCutter], a copy without re-encoding (keyframe before the
 *   start to the end, MP4 edit list for the exact start; any codec MP4 can hold:
 *   H.264, H.265, VP9, AV1, AAC, Opus). Takes about as long as copying the section.
 * - if that can't be done (container or codec it can't copy, or it fails): the
 *   androidx.media3 Transformer with a ClippingConfiguration, as before. SDR H.264/H.265
 *   MP4 ([TrimPlan]): trim optimization (only the frames from the cut to the next
 *   keyframe re-encoded); anything else: the whole section re-encoded to H.264 (HDR
 *   tone-mapped to SDR). Output MP4 (also for WebM).
 * - MP3: [Mp3Cutter] (Android has no MP3 encoder).
 */
object Clipper {
    class ClipException(message: String, cause: Throwable? = null) : Exception(message, cause)

    class CancelledException : Exception("cancelled")

    private const val TAG = "GrabbitClipper"

    private val main = Handler(Looper.getMainLooper())

    /** How a section was cut (for the timing log). */
    enum class Path(val label: String) {
        COPY("copy"), TRIM("transformer-trim"), TRANSFORMER("transformer"), MP3("mp3")
    }

    /**
     * Blocking; call from a worker thread. Writes the section of [input] to [output].
     * [onProgress] gets 0..100 (may not be called when the progress is unknown).
     * Throws [CancelledException] when [cancelled] turns true, [ClipException] on failure.
     * Returns how it was cut.
     */
    fun clip(
        context: Context,
        input: File,
        output: File,
        range: ClipRange,
        audioOnly: Boolean,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): Path {
        output.delete()
        var path: Path
        try {
            if (input.extension.equals("mp3", ignoreCase = true)) {
                path = Path.MP3
                input.inputStream().use { src ->
                    output.outputStream().use { dst -> Mp3Cutter.cut(src, dst, range) }
                }
            } else if (copyCut(input, output, range, audioOnly, cancelled, onProgress)) {
                path = Path.COPY
            } else {
                onProgress(0)
                val app = context.applicationContext
                val (mime, transfer) = if (audioOnly) null to null else probeVideo(input)
                if (!audioOnly && TrimPlan.canOptimize(input.extension, mime, transfer)) {
                    path = Path.TRIM
                    try {
                        transform(app, input, output, range, false, cancelled, onProgress, keepVideoMime = mime)
                    } catch (e: ClipException) {
                        Log.w(TAG, "trim optimization failed, re-encoding the whole section", e)
                        output.delete()
                        onProgress(0)
                        path = Path.TRANSFORMER
                        transform(app, input, output, range, false, cancelled, onProgress)
                    }
                } else {
                    path = Path.TRANSFORMER
                    transform(app, input, output, range, audioOnly, cancelled, onProgress)
                }
            }
            if (!output.isFile || output.length() == 0L) throw ClipException("The section came out empty")
            return path
        } catch (e: Throwable) {
            output.delete()
            when (e) {
                is CancelledException, is ClipException -> throw e
                else -> throw ClipException(e.message ?: e.javaClass.simpleName, e)
            }
        }
    }

    /**
     * [CopyCutter] for [input]; false (output deleted, reason logged) when it can't copy
     * this file, so the caller re-encodes instead. Cancel is passed on.
     */
    private fun copyCut(
        input: File,
        output: File,
        range: ClipRange,
        audioOnly: Boolean,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): Boolean {
        val t = Timing.now()
        return try {
            CopyCutter.cut(input, output, range, audioOnly, cancelled, onProgress)
            true
        } catch (e: InterruptedException) {
            output.delete()
            throw CancelledException()
        } catch (e: Throwable) {
            output.delete()
            if (cancelled()) throw CancelledException()
            // Our own messages only (no paths or titles in the log).
            val reason = if (e is SectionWriter.Unsupported) e.message else e.javaClass.simpleName
            Log.w(TAG, "copy cut not possible ($reason), re-encoding")
            Timing.log("cut-copy-failed", t, "reason=$reason")
            false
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

    /** The MIME type and MediaFormat color transfer of [input]'s video track (null if unknown). */
    private fun probeVideo(input: File): Pair<String?, Int?> = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(input.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
                    format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else null
                return@runCatching mime to transfer
            }
            null to null
        } finally {
            extractor.release()
        }
    }.getOrElse {
        Log.w(TAG, "could not read the video format", it)
        null to null
    }

    /**
     * [range] null = the whole file. [keepVideoMime]: trim optimization (see [TrimPlan]),
     * video kept in this codec and HDR mode KEEP_HDR (any other mode or codec would make
     * the Transformer abandon it); null = re-encode to H.264, HDR tone-mapped to SDR.
     */
    @OptIn(UnstableApi::class)
    private fun transform(
        context: Context,
        input: File,
        output: File,
        range: ClipRange?,
        audioOnly: Boolean,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
        keepVideoMime: String? = null,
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
                            if (keepVideoMime != null) {
                                Log.i(TAG, "trim optimization result ${exportResult.optimizationResult}" +
                                    " (${ExportResult.OPTIMIZATION_SUCCEEDED} = applied)")
                            }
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
                if (!audioOnly) builder.setVideoMimeType(keepVideoMime ?: MimeTypes.VIDEO_H264)
                if (keepVideoMime != null) builder.experimentalSetTrimOptimizationEnabled(true)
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
                    // HDR "max" downloads: H.264 is written as SDR. The optimized trim
                    // (SDR input only) needs KEEP_HDR, which is then a no-op.
                    .setHdrMode(
                        if (keepVideoMime != null) Composition.HDR_MODE_KEEP_HDR
                        else Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                    )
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
