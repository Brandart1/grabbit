package io.github.brandart1.grabbit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What a download is started with (wire values of docs/channel-contract.md).
 * [imageFormat] is only used for Instagram posts with pictures (jpg | png | webp).
 */
data class DownloadSettings(
    val format: String,
    val quality: String,
    val keepCopy: Boolean,
    val imageFormat: String = "jpg",
) {
    companion object {
        private val formats = setOf("mp4", "webm", "m4a", "mp3")
        private val qualities = setOf("max", "best", "1080", "720", "smallest")
        val imageFormats = setOf("jpg", "png", "webp")

        fun imageFormatOf(value: String?): String = value?.takeIf { it in imageFormats } ?: "jpg"

        /**
         * The defaults for a link of [kind], read through [read] (a key without the
         * "flutter." prefix → its String value or null). Keys (written by Dart's Store):
         * `format.<videoKey>` / `quality.<videoKey>` per video kind ([LinkKind.videoKey]),
         * falling back to the single `format` / `quality` of app versions before 2.0.0-alpha.7
         * when the kind has no value yet (that is the migration: nothing is rewritten),
         * then to mp4 / best; `imageFormat` (jpg when missing or unknown).
         */
        fun forKind(kind: LinkKind, read: (String) -> String?, keepCopy: Boolean?): DownloadSettings {
            val format = read("format.${kind.videoKey}") ?: read("format")
            val quality = read("quality.${kind.videoKey}") ?: read("quality")
            return of(format, quality, keepCopy).copy(imageFormat = imageFormatOf(read("imageFormat")))
        }

        /** Same fallbacks as Dart's `AppSettings`: unknown → mp4 / best; audio ignores quality. */
        fun of(format: String?, quality: String?, keepCopy: Boolean?): DownloadSettings {
            val f = format?.takeIf { it in formats } ?: "mp4"
            val q = if (Formats.isAudio(f)) "best" else quality?.takeIf { it in qualities } ?: "best"
            return DownloadSettings(f, q, keepCopy ?: false)
        }
    }
}

/**
 * Read-only view of the settings that Dart saves with the shared_preferences
 * plugin (lib/store.dart): file "FlutterSharedPreferences", keys prefixed "flutter.".
 * Dart is the only writer, so the share pop-up can start a download before the
 * Flutter engine is up and still use the user's defaults.
 */
object FlutterPrefs {
    private const val FILE = "FlutterSharedPreferences"

    /** The user's defaults for [url]'s kind ([LinkKind]). */
    fun settings(context: Context, url: String): DownloadSettings {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        // runCatching: a value of an unexpected type throws ClassCastException.
        return DownloadSettings.forKind(
            LinkKind.of(url),
            { key -> runCatching { prefs.getString("flutter.$key", null) }.getOrNull() },
            runCatching { prefs.getBoolean("flutter.keepCopy", false) }.getOrNull(),
        )
    }

    /** History as v1.0.0 stored it (Dart wrote it then); imported once by [HistoryStore]. */
    fun legacyHistory(context: Context): String? = runCatching {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString("flutter.history", null)
    }.getOrNull()
}

/** List operations on the history JSON (an array of entries, newest first). */
object HistoryJson {
    const val MAX = 30

    /**
     * [clip]: the section of the video this file holds; null for the full video.
     * [files]: all files (path, mimeType) of an Instagram post, in order ([path] is the
     * first); [thumbnail]: its first picture.
     */
    fun entry(
        title: String, url: String, path: String, mimeType: String, format: String, date: String,
        clip: ClipRange? = null,
        files: List<Pair<String, String>>? = null,
        thumbnail: String? = null,
        facts: MediaFacts? = null,
        quality: String? = null,
    ): JSONObject = JSONObject()
        .put("title", title).put("url", url).put("path", path)
        .put("mimeType", mimeType).put("format", format).put("date", date)
        .apply {
            if (clip != null) put("clipStartMs", clip.startMs).put("clipEndMs", clip.endMs)
            if (files != null) {
                put("files", JSONArray().apply {
                    files.forEach { (p, m) -> put(JSONObject().put("path", p).put("mimeType", m)) }
                })
            }
            if (thumbnail != null) put("thumbnail", thumbnail)
            // What the file really is (History shows "MP4 · 2160p VP9 · Max").
            if (facts != null) {
                if (facts.width > 0 && facts.height > 0) put("width", facts.width).put("height", facts.height)
                if (facts.videoCodec != null) put("videoCodec", facts.videoCodec)
                if (facts.audioKbps > 0) put("audioKbps", facts.audioKbps)
            }
            if (quality != null) put("quality", quality)
        }

    private fun parse(json: String?): List<JSONObject> = runCatching {
        val array = JSONArray(json ?: "[]")
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }.getOrDefault(emptyList())

    private fun encode(list: List<JSONObject>): String =
        JSONArray().apply { list.forEach { put(it) } }.toString()

    /** Puts [entry] on top, drops an older entry for the same file, keeps at most [MAX]. */
    fun add(json: String?, entry: JSONObject): String {
        val path = entry.optString("path")
        return encode((listOf(entry) + parse(json).filter { it.optString("path") != path }).take(MAX))
    }

    fun remove(json: String?, path: String): String =
        encode(parse(json).filter { it.optString("path") != path })

    /** Every file of the entry whose first file is [path] (a post has several). */
    fun filesOf(json: String?, path: String): List<String> =
        parse(json).filter { it.optString("path") == path }.flatMap { e ->
            val files = e.optJSONArray("files")
            val all = (0 until (files?.length() ?: 0)).mapNotNull { files?.optJSONObject(it)?.optString("path") }
            (listOf(path) + all).filter { it.isNotEmpty() }.distinct()
        }.ifEmpty { listOf(path) }

    fun normalize(json: String?): String = encode(parse(json))
}

/**
 * The download history. Owned by the native side (the service writes an entry for
 * every finished download, whether or not a Flutter UI is alive); Dart reads and
 * removes through the channel.
 */
object HistoryStore {
    private const val FILE = "grabbit"
    private const val KEY = "history"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized
    fun json(context: Context): String {
        val prefs = prefs(context)
        prefs.getString(KEY, null)?.let { return it }
        // First run after v1.0.0: take over the history Dart kept.
        val imported = HistoryJson.normalize(FlutterPrefs.legacyHistory(context))
        prefs.edit().putString(KEY, imported).apply()
        return imported
    }

    @Synchronized
    fun add(
        context: Context, title: String, url: String, path: String, mimeType: String, format: String,
        clip: ClipRange? = null,
        files: List<Pair<String, String>>? = null,
        thumbnail: String? = null,
        facts: MediaFacts? = null,
        quality: String? = null,
    ) {
        // Local time without a zone, like Dart's DateTime.now().toIso8601String().
        val date = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = HistoryJson.entry(title, url, path, mimeType, format, date, clip, files, thumbnail, facts, quality)
        prefs(context).edit().putString(KEY, HistoryJson.add(json(context), entry)).apply()
    }

    /** Removes the entry and deletes its files from the app's storage. */
    @Synchronized
    fun remove(context: Context, path: String): String {
        Storage.deleteFiles(Storage.downloadsDir(context), HistoryJson.filesOf(json(context), path))
        val updated = HistoryJson.remove(json(context), path)
        prefs(context).edit().putString(KEY, updated).apply()
        return updated
    }

    /** Empties the history and deletes every finished download. */
    @Synchronized
    fun clear(context: Context): String {
        Storage.deleteAll(Storage.downloadsDir(context)) { DownloadService.isActive(it) }
        prefs(context).edit().putString(KEY, "[]").apply()
        return "[]"
    }
}

/** When yt-dlp was last updated; shared by the service, the manual button and Dart's auto-update. */
object UpdateClock {
    private const val FILE = "grabbit"
    private const val SUCCESS = "lastYtDlpUpdate"
    private const val ATTEMPT = "lastYtDlpUpdateAttempt"
    const val DAY_MS = 24L * 60 * 60 * 1000
    const val HOUR_MS = 60L * 60 * 1000

    /** Regular update: a day after the last success, and not within an hour of a failed try. */
    fun isDue(lastSuccess: Long, lastAttempt: Long, now: Long): Boolean =
        elapsed(lastSuccess, now) > DAY_MS && elapsed(lastAttempt, now) > HOUR_MS

    /** After a download failed in a way a newer yt-dlp might fix: at most one check an hour. */
    fun isDueAfterFailure(lastAttempt: Long, now: Long): Boolean =
        elapsed(lastAttempt, now) > HOUR_MS

    // A timestamp in the future (clock changed) counts as "long ago".
    private fun elapsed(then: Long, now: Long): Long =
        if (then <= 0 || then > now) Long.MAX_VALUE else now - then

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isDue(context: Context): Boolean = prefs(context).let {
        isDue(it.getLong(SUCCESS, 0), it.getLong(ATTEMPT, 0), System.currentTimeMillis())
    }

    fun isDueAfterFailure(context: Context): Boolean =
        isDueAfterFailure(prefs(context).getLong(ATTEMPT, 0), System.currentTimeMillis())

    fun markAttempt(context: Context) =
        prefs(context).edit().putLong(ATTEMPT, System.currentTimeMillis()).apply()

    fun markSuccess(context: Context) {
        val now = System.currentTimeMillis()
        prefs(context).edit().putLong(SUCCESS, now).putLong(ATTEMPT, now).apply()
    }
}
