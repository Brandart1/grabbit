package io.github.brandart1.grabbit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The download queue (docs/channel-contract.md, "Queue"): at most [MAX_PARALLEL]
 * downloads run at once, the rest wait in state `queued`. Pure parts here (JVM-tested);
 * the scheduling is [DownloadService]'s worker pool.
 */
object DownloadQueue {
    /**
     * Downloads that run at the same time. Two keep a phone's connection and storage
     * busy without the downloads slowing each other down much (a yt-dlp run is a
     * Python process plus ffmpeg; HLS sections already fetch 6 segments in parallel),
     * and a short video shared after a long one still starts right away.
     */
    const val MAX_PARALLEL = 2

    /** What is persisted per waiting or running download, so it survives the process being killed. */
    data class Entry(
        val id: String,
        val url: String,
        val format: String,
        val quality: String,
        val keepCopy: Boolean,
        val imageFormat: String,
        val clip: ClipRange?,
    )

    fun encode(entries: List<Entry>): String = JSONArray().apply {
        for (e in entries) {
            put(JSONObject()
                .put("id", e.id).put("url", e.url).put("format", e.format).put("quality", e.quality)
                .put("keepCopy", e.keepCopy).put("imageFormat", e.imageFormat)
                .apply { if (e.clip != null) put("clipStartMs", e.clip.startMs).put("clipEndMs", e.clip.endMs) })
        }
    }.toString()

    /** Entries in order; broken ones are skipped, never thrown. */
    fun decode(json: String?): List<Entry> {
        val array = runCatching { JSONArray(json ?: "[]") }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val url = o.optString("url").takeIf { it.startsWith("http", ignoreCase = true) } ?: return@mapNotNull null
            val settings = DownloadSettings.of(o.optString("format"), o.optString("quality"), o.optBoolean("keepCopy"))
            val clip = if (o.has("clipStartMs") && o.has("clipEndMs")) {
                runCatching { ClipRange.of(o.getLong("clipStartMs"), o.getLong("clipEndMs")) }.getOrNull()
            } else null
            Entry(id, url, settings.format, settings.quality, settings.keepCopy,
                DownloadSettings.imageFormatOf(o.optString("imageFormat")), clip)
        }
    }

    /**
     * The grouped progress notification's title: "2 downloading, 3 waiting",
     * "1 downloading", "3 waiting" (none running yet). [working] counts every task that
     * is not waiting (also a smaller copy being made).
     */
    fun summary(working: Int, waiting: Int): String = listOfNotNull(
        if (working > 0) "$working downloading" else null,
        if (waiting > 0) "$waiting waiting" else null,
    ).joinToString(", ").ifEmpty { "Grabbit" }
}

/** The persisted queue: SharedPreferences file `grabbit`, key `queue` (JSON of [DownloadQueue.Entry]). */
object QueueStore {
    private const val FILE = "grabbit"
    private const val KEY = "queue"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized
    fun save(context: Context, entries: List<DownloadQueue.Entry>) {
        // commit(): the queue must be on disk before the process can be killed.
        prefs(context).edit().putString(KEY, DownloadQueue.encode(entries)).commit()
    }

    @Synchronized
    fun load(context: Context): List<DownloadQueue.Entry> = DownloadQueue.decode(prefs(context).getString(KEY, null))
}
