package io.github.brandart1.grabbit

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ClipsTest {
    // ---- ClipRange ----

    @Test
    fun noRangeMeansFullVideo() {
        assertNull(ClipRange.of(null, null))
    }

    @Test
    fun validRange() {
        assertEquals(ClipRange(42_000, 70_000), ClipRange.of(42_000, 70_000L))
        assertEquals(ClipRange(0, 1000), ClipRange.of(0, 1000))
        assertEquals(28_000L, ClipRange(42_000, 70_000).durationMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun onlyStartIsRejected() {
        ClipRange.of(1000, null)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeStartIsRejected() {
        ClipRange.of(-1, 5000)
    }

    @Test(expected = IllegalArgumentException::class)
    fun tooShortIsRejected() {
        ClipRange.of(5000, 5999)
    }

    @Test(expected = IllegalArgumentException::class)
    fun endBeforeStartIsRejected() {
        ClipRange.of(9000, 5000)
    }

    // ---- file names ----

    @Test
    fun stamps() {
        assertEquals("0m00s", Clips.stamp(0))
        assertEquals("0m05s", Clips.stamp(5_000))
        assertEquals("0m42s", Clips.stamp(42_000))
        assertEquals("1m10s", Clips.stamp(70_000))
        assertEquals("1m05s", Clips.stamp(65_000))
        assertEquals("1h02m03s", Clips.stamp(3_723_000))
        assertEquals("0m42.5s", Clips.stamp(42_500))
        assertEquals("1m05.5s", Clips.stamp(65_500))
    }

    @Test
    fun fileNameHasTheRange() {
        val r = ClipRange(42_000, 70_000)
        assertEquals("Cat_video_abc123_0m42s-1m10s.mp4", Clips.fileName("Cat_video_abc123.mp4", r, "mp4"))
        assertEquals("Cat_abc_0m42s-1m10s.mp4", Clips.fileName("Cat_abc.webm", r, "mp4"))
        assertEquals("noext_0m42s-1m10s.mp3", Clips.fileName("noext", r, "mp3"))
    }

    @Test
    fun outputFormats() {
        assertEquals("mp4", Clips.outputExtension("mp4"))
        assertEquals("mp4", Clips.outputExtension("webm"))
        assertEquals("m4a", Clips.outputExtension("m4a"))
        assertEquals("mp3", Clips.outputExtension("mp3"))
        assertEquals("mp4", Clips.outputFormat("webm"))
        assertEquals("mp3", Clips.outputFormat("mp3"))
    }

    // ---- InfoJson ----

    private fun format(id: String, height: Int, vcodec: String, protocol: String = "https", ext: String = "mp4") =
        JSONObject().put("format_id", id).put("url", "https://cdn/$id").put("height", height)
            .put("vcodec", vcodec).put("protocol", protocol).put("ext", ext)
            .put("http_headers", JSONObject().put("User-Agent", "UA-$id"))

    private fun video(vararg formats: JSONObject) = JSONObject()
        .put("title", "Cat").put("duration", 125.4).put("thumbnail", "https://img/cat.jpg")
        .put("formats", JSONArray(formats.toList()))

    @Test
    fun infoHasTitleDurationThumbnail() {
        val info = InfoJson.parse(video(format("18", 360, "avc1.42001E")).toString())
        assertEquals("Cat", info["title"])
        assertEquals(125_400L, info["durationMs"])
        assertEquals("https://img/cat.jpg", info["thumbnailUrl"])
        assertEquals("https://cdn/18", info["previewUrl"])
        assertEquals(mapOf("User-Agent" to "UA-18"), info["previewHeaders"])
        assertEquals(false, info["previewIsHls"])
        assertEquals(false, info["isLive"])
    }

    @Test
    fun previewPrefersSmallH264OverHugeOrAv1() {
        val info = InfoJson.parse(
            video(
                format("sb0", 90, "none", ext = "mhtml"),
                format("av1-360", 360, "av01.0.01M.08"),
                format("h264-1080", 1080, "avc1.640028"),
                format("vp9-240", 240, "vp9"),
                format("h264-360", 360, "avc1.4d401e"),
                format("dash", 360, "avc1", protocol = "http_dash_segments"),
            ).toString()
        )
        assertEquals("https://cdn/h264-360", info["previewUrl"])
    }

    @Test
    fun previewPrefersProgressiveOverHls() {
        val info = InfoJson.parse(
            video(format("hls", 360, "avc1", protocol = "m3u8_native"), format("big", 720, "avc1")).toString()
        )
        assertEquals("https://cdn/big", info["previewUrl"])
        val hlsOnly = InfoJson.parse(video(format("hls", 360, "avc1", protocol = "m3u8_native")).toString())
        assertEquals("https://cdn/hls", hlsOnly["previewUrl"])
        assertEquals(true, hlsOnly["previewIsHls"])
    }

    // ---- SizeEstimates ----

    private fun infoResource(name: String) =
        JSONObject(javaClass.classLoader!!.getResource("info/$name.json")!!.readText())

    private fun assertNear(expected: Long, actual: Long?, tolerance: Double = 0.01) {
        assertTrue("expected ~$expected, got $actual", actual != null && Math.abs(actual - expected) <= expected * tolerance)
    }

    /**
     * Formats of real `yt-dlp -J` output (2026-12, URLs dropped); expected = the sizes of
     * what yt-dlp itself picks with [Formats.args] for each quality (`--simulate --print
     * "%(format_id)s %(filesize,filesize_approx)s"`).
     */
    @Test
    fun sizeEstimatesOf4kVideoMatchYtdlpsChoice() {
        val s = SizeEstimates.of(infoResource("youtube-4k-5min"))
        assertNear(948_007_326, s["max"]) // 315 (VP9 2160p60) + 140
        assertNear(171_030_247, s["best"]) // 299 (H.264 1080p60) + 140
        assertNear(171_030_247, s["1080"])
        assertNear(99_303_105, s["720"]) // 298 + 140
        assertNear(4_554_318, s["smallest"]) // 160 + 139
        // The info map carries them for Dart.
        assertEquals(s, InfoJson.parse(infoResource("youtube-4k-5min").toString())["sizes"])
    }

    @Test
    fun sizeEstimatesOfHourLong1080pVideo() {
        val s = SizeEstimates.of(infoResource("youtube-1080-1h"))
        assertNear(1_164_460_389, s["max"]) // 137 + 140: Max = Best on a 1080p video
        assertNear(1_164_460_389, s["best"])
        assertNear(347_024_436, s["720"]) // 136 + 140
    }

    @Test
    fun sizeEstimatesWithoutSizes() {
        // Bitrate × duration when there is no file size; HLS bitrates only without anything else.
        val hlsOnly = video(
            format("hls-720", 720, "avc1", protocol = "m3u8_native").put("tbr", 2000).put("acodec", "mp4a.40.2"),
        )
        assertEquals(mapOf("max" to 31_350_000L, "best" to 31_350_000L, "1080" to 31_350_000L,
            "720" to 31_350_000L, "smallest" to 31_350_000L), SizeEstimates.of(hlsOnly))
        val mixed = video(
            format("hls-1080", 1080, "avc1", protocol = "m3u8_native").put("tbr", 9000),
            format("137", 1080, "avc1").put("filesize", 100_000_000),
        )
        assertEquals(100_000_000L, SizeEstimates.of(mixed)["max"])
        // Nothing known, and live videos: no estimates.
        assertEquals(emptyMap<String, Long>(), SizeEstimates.of(video(format("18", 360, "avc1"))))
        assertEquals(emptyMap<String, Long>(), InfoJson.parse(video(format("18", 360, "avc1").put("filesize", 5)).put("is_live", true).toString())["sizes"])
    }

    @Test
    fun audioOnlyHasNoPreview() {
        val info = InfoJson.parse(video(format("140", 0, "none", ext = "m4a")).toString())
        assertNull(info["previewUrl"])
        assertEquals(125_400L, info["durationMs"])
    }

    @Test
    fun liveHasNoDuration() {
        val live = video(format("hls", 360, "avc1", protocol = "m3u8")).put("live_status", "is_live")
        val info = InfoJson.parse(live.toString())
        assertEquals(true, info["isLive"])
        assertNull(info["durationMs"])
        val noDuration = video(format("18", 360, "avc1")).apply { remove("duration") }
        assertNull(InfoJson.parse(noDuration.toString())["durationMs"])
    }

    @Test
    fun playlistUsesFirstEntryButMultiHasNoDuration() {
        val one = JSONObject().put("_type", "playlist").put("entries", JSONArray().put(video(format("18", 360, "avc1"))))
        assertEquals(125_400L, InfoJson.parse(one.toString())["durationMs"])
        val two = JSONObject().put("_type", "playlist")
            .put("entries", JSONArray().put(video(format("18", 360, "avc1"))).put(video()))
        val info = InfoJson.parse(two.toString())
        assertEquals("Cat", info["title"])
        assertNull(info["durationMs"])
    }

    @Test
    fun thumbnailFallsBackToTheBestOfTheList() {
        val o = video(format("18", 360, "avc1")).apply { remove("thumbnail") }
            .put("thumbnails", JSONArray().put(JSONObject().put("url", "https://img/small")).put(JSONObject().put("url", "https://img/big")))
        assertEquals("https://img/big", InfoJson.parse(o.toString())["thumbnailUrl"])
    }

    // ---- Mp3Cutter ----

    /** MPEG-1 Layer III, 128 kbit/s, 44.1 kHz, stereo: 417 bytes, 1152 samples (~26.12 ms). */
    private fun frame(marker: Int, info: String? = null): ByteArray {
        val f = ByteArray(417)
        f[0] = 0xFF.toByte(); f[1] = 0xFB.toByte(); f[2] = 0x90.toByte(); f[3] = 0x00
        f[4 + 32 + 4] = marker.toByte() // after side info, so it is never a sync word
        info?.toByteArray(Charsets.ISO_8859_1)?.copyInto(f, 4 + 32)
        return f
    }

    private fun mp3(frames: Int, withInfo: Boolean = true, id3v2: Boolean = true, id3v1: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        if (id3v2) {
            out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 5))
            out.write(byteArrayOf(1, 2, 3, 4, 5))
        }
        if (withInfo) out.write(frame(0x7E, "Info"))
        for (i in 0 until frames) out.write(frame(i % 100))
        if (id3v1) out.write(ByteArray(128).also { "TAG".toByteArray().copyInto(it) })
        return out.toByteArray()
    }

    private fun cut(input: ByteArray, range: ClipRange): Pair<Mp3Cutter.Result, ByteArray> {
        val out = ByteArrayOutputStream()
        val r = Mp3Cutter.cut(ByteArrayInputStream(input), out, range)
        return r to out.toByteArray()
    }

    @Test
    fun headerParsing() {
        val f = Mp3Cutter.parseHeader(0xFF, 0xFB, 0x90, 0x00)!!
        assertEquals(417, f.length)
        assertEquals(1152, f.samples)
        assertEquals(44100, f.sampleRate)
        assertEquals(32, f.sideInfo)
        assertEquals(418, Mp3Cutter.parseHeader(0xFF, 0xFB, 0x92, 0x00)!!.length) // padding
        assertNull(Mp3Cutter.parseHeader(0xFF, 0xFD, 0x90, 0x00)) // Layer II
        assertNull(Mp3Cutter.parseHeader(0xFF, 0xFB, 0xF0, 0x00)) // bad bitrate
        assertNull(Mp3Cutter.parseHeader(0x00, 0xFB, 0x90, 0x00))
    }

    @Test
    fun cutsAtTheNearestFrameAndKeepsTags() {
        val frameMs = 1152 * 1000.0 / 44100 // 26.12 ms
        // 200 frames ≈ 5.22 s; keep 1 s .. 3 s.
        val (r, bytes) = cut(mp3(200), ClipRange(1000, 3000))
        val expectedFirst = Math.round(1000 / frameMs).toInt() // frame 38 starts at 992.6 ms
        assertEquals(expectedFirst * frameMs, r.firstFrameMs, 0.001)
        assertTrue(Math.abs(r.firstFrameMs - 1000) <= frameMs / 2)
        assertTrue(Math.abs(r.endMs - 3000) <= frameMs / 2)
        assertEquals(15 + r.framesWritten * 417 + 128, bytes.size)
        // ID3v2 kept, Info frame dropped, first audio frame is the expected one, ID3v1 kept.
        assertEquals('I'.code.toByte(), bytes[0])
        assertEquals(expectedFirst.toByte(), bytes[15 + 4 + 32 + 4])
        assertEquals("TAG", String(bytes, bytes.size - 128, 3))
    }

    @Test
    fun cutWithoutTags() {
        val (r, bytes) = cut(mp3(100, withInfo = false, id3v2 = false, id3v1 = false), ClipRange(0, 1000))
        assertEquals(r.framesWritten * 417, bytes.size)
        assertEquals(0.0, r.firstFrameMs, 0.0)
        assertEquals(0.toByte(), bytes[4 + 32 + 4])
    }

    @Test
    fun junkBetweenFramesIsSkipped() {
        val good = mp3(50, id3v2 = false, id3v1 = false, withInfo = false)
        val input = good.copyOfRange(0, 417 * 10) + byteArrayOf(0, 0x12, 0xFF.toByte(), 0x00) + good.copyOfRange(417 * 10, good.size)
        val (r, _) = cut(input, ClipRange(0, 100_000))
        assertEquals(50, r.framesWritten)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rangeAfterTheEndFails() {
        cut(mp3(10), ClipRange(60_000, 70_000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun notAnMp3Fails() {
        cut(ByteArray(2000) { 7 }, ClipRange(0, 1000))
    }

    @Test
    fun historyEntryCarriesTheClip() {
        val plain = HistoryJson.entry("t", "u", "/p", "video/mp4", "mp4", "d")
        assertFalse(plain.has("clipStartMs"))
        val clip = HistoryJson.entry("t", "u", "/p", "video/mp4", "mp4", "d", ClipRange(42_000, 70_000))
        assertEquals(42_000L, clip.getLong("clipStartMs"))
        assertEquals(70_000L, clip.getLong("clipEndMs"))
    }
}
