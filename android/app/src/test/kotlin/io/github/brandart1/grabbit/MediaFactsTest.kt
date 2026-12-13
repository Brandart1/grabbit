package io.github.brandart1.grabbit

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class MediaFactsTest {
    @Test
    fun codecNames() {
        assertEquals("H.264", MediaFacts.codecName("video/avc"))
        assertEquals("H.265", MediaFacts.codecName("video/hevc"))
        assertEquals("VP9", MediaFacts.codecName("video/x-vnd.on2.vp9"))
        assertEquals("AV1", MediaFacts.codecName("video/av01"))
        assertNull(MediaFacts.codecName(null))
    }

    @Test
    fun kbpsSnapsToUsualSteps() {
        assertEquals(128, MediaFacts.kbps(127_600))
        assertEquals(128, MediaFacts.kbps(129_900))
        assertEquals(192, MediaFacts.kbps(191_000))
        assertEquals(0, MediaFacts.kbps(0))
        assertEquals(140, MediaFacts.kbps(140_000)) // between steps: as is
    }

    @Test
    fun historyEntryCarriesQuality() {
        val e = HistoryJson.entry(
            "V", "https://youtu.be/x", "/d/v.mp4", "video/mp4", "mp4", "2026-12-13T10:00:00.000",
            facts = MediaFacts(3840, 2160, "VP9"), quality = "max",
        )
        val back = JSONArray(HistoryJson.add(null, e)).getJSONObject(0)
        assertEquals(3840, back.getInt("width"))
        assertEquals(2160, back.getInt("height"))
        assertEquals("VP9", back.getString("videoCodec"))
        assertEquals("max", back.getString("quality"))
        assertFalse(back.has("audioKbps"))
        val audio = HistoryJson.entry(
            "A", "u", "/d/a.m4a", "audio/mp4", "m4a", "2026-12-13T10:00:00.000", facts = MediaFacts(audioKbps = 128),
        )
        assertEquals(128, audio.getInt("audioKbps"))
        assertFalse(audio.has("width"))
        assertFalse(audio.has("quality"))
    }
}
