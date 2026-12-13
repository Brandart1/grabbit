package io.github.brandart1.grabbit

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryAndClockTest {
    @Test
    fun postEntryListsAllFiles() {
        val files = listOf("/d/t/Post_1.jpg" to "image/jpeg", "/d/t/Post_2.mp4" to "video/mp4")
        val e = HistoryJson.entry(
            "Post", "https://www.instagram.com/p/x/", files[0].first, "*/*", "jpg", "2026-12-13T10:00:00.000",
            files = files, thumbnail = files[0].first,
        )
        val list = JSONArray(HistoryJson.add(null, e))
        val back = list.getJSONObject(0)
        assertEquals("/d/t/Post_1.jpg", back.getString("path"))
        assertEquals("jpg", back.getString("format"))
        assertEquals("/d/t/Post_1.jpg", back.getString("thumbnail"))
        val arr = back.getJSONArray("files")
        assertEquals(2, arr.length())
        assertEquals("/d/t/Post_2.mp4", arr.getJSONObject(1).getString("path"))
        assertEquals("video/mp4", arr.getJSONObject(1).getString("mimeType"))
        // Plain downloads have neither key.
        val plain = HistoryJson.entry("V", "u", "/d/v.mp4", "video/mp4", "mp4", "2026-12-13T10:00:00.000")
        assertFalse(plain.has("files"))
        assertFalse(plain.has("thumbnail"))
        // Removing by the first path drops the whole post.
        assertEquals(0, JSONArray(HistoryJson.remove(list.toString(), "/d/t/Post_1.jpg")).length())
    }

    private fun entry(path: String, title: String = "t") =
        HistoryJson.entry(title, "https://youtu.be/x", path, "video/mp4", "mp4", "2026-12-11T10:00:00.000")

    private fun paths(json: String) = JSONArray(json).let { a ->
        (0 until a.length()).map { a.getJSONObject(it).getString("path") }
    }

    @Test
    fun addPutsNewestFirstWithoutDuplicates() {
        var json = HistoryJson.add(null, entry("/a"))
        json = HistoryJson.add(json, entry("/b"))
        json = HistoryJson.add(json, entry("/a", title = "again"))
        assertEquals(listOf("/a", "/b"), paths(json))
        assertEquals("again", JSONArray(json).getJSONObject(0).getString("title"))
    }

    @Test
    fun entryHasTheFieldsDartReads() {
        val e = JSONArray(HistoryJson.add("not json", entry("/a"))).getJSONObject(0)
        assertEquals(setOf("title", "url", "path", "mimeType", "format", "date"), e.keys().asSequence().toSet())
    }

    @Test
    fun cappedAtMax() {
        var json: String? = null
        for (i in 0 until HistoryJson.MAX + 5) json = HistoryJson.add(json, entry("/$i"))
        val list = paths(json!!)
        assertEquals(HistoryJson.MAX, list.size)
        assertEquals("/${HistoryJson.MAX + 4}", list.first())
    }

    @Test
    fun removeAndNormalize() {
        val json = HistoryJson.add(HistoryJson.add(null, entry("/a")), entry("/b"))
        assertEquals(listOf("/b"), paths(HistoryJson.remove(json, "/a")))
        assertEquals("[]", HistoryJson.remove(null, "/a"))
        assertEquals("[]", HistoryJson.normalize("garbage"))
        assertEquals(listOf("/b", "/a"), paths(HistoryJson.normalize(json)))
    }

    @Test
    fun updateIsDueOnceADay() {
        val now = 1_800_000_000_000L
        val hour = UpdateClock.HOUR_MS
        assertTrue("never updated", UpdateClock.isDue(0, 0, now))
        assertFalse("updated 23 h ago", UpdateClock.isDue(now - 23 * hour, now - 23 * hour, now))
        assertTrue("updated 25 h ago", UpdateClock.isDue(now - 25 * hour, now - 25 * hour, now))
        assertFalse("failed 10 min ago", UpdateClock.isDue(now - 48 * hour, now - hour / 6, now))
        assertTrue("failed 2 h ago", UpdateClock.isDue(now - 48 * hour, now - 2 * hour, now))
        assertTrue("clock went backwards", UpdateClock.isDue(now + hour, now + hour, now))
    }

    @Test
    fun updateAfterAFailedDownloadAtMostHourly() {
        val now = 1_800_000_000_000L
        assertTrue(UpdateClock.isDueAfterFailure(0, now))
        assertFalse(UpdateClock.isDueAfterFailure(now - UpdateClock.HOUR_MS / 2, now))
        assertTrue(UpdateClock.isDueAfterFailure(now - 2 * UpdateClock.HOUR_MS, now))
    }
}
