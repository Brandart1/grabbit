package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FormatsTest {
    private val formats = listOf("mp4", "webm", "m4a", "mp3")
    private val qualities = listOf("max", "best", "1080", "720", "smallest")

    private fun value(args: List<String>, option: String): String? =
        args.indexOf(option).takeIf { it >= 0 }?.let { args[it + 1] }

    @Test
    fun everyCombinationHasAFormatSelector() {
        for (f in formats) for (q in qualities) {
            val args = Formats.args(f, q)
            assertTrue("$f/$q", value(args, "-f")!!.isNotEmpty())
            assertEquals("$f/$q: one -f", 1, args.count { it == "-f" })
            assertTrue("$f/$q: at most one -S", args.count { it == "-S" } <= 1)
        }
    }

    @Test
    fun mp4Best_prefersH264BeforeResolution() {
        assertEquals(
            listOf(
                "-f", "bv*+ba/b", "-S", "vcodec:h264,res,acodec:aac",
                "--merge-output-format", "mp4", "--remux-video", "mp4",
            ),
            Formats.args("mp4", "best"),
        )
    }

    @Test
    fun mp4Max_sortsByResolutionFirstAndStaysMp4() {
        val args = Formats.args("mp4", "max")
        assertEquals(
            listOf(
                "-f", "bv*+ba/b", "-S", "res,vcodec:h264,acodec:aac",
                "--merge-output-format", "mp4", "--remux-video", "mp4",
            ),
            args,
        )
        val sort = value(args, "-S")!!.split(",")
        assertEquals("res", sort.first())
        assertTrue(sort.indexOf("vcodec:h264") > sort.indexOf("res"))
    }

    @Test
    fun mp4Max_mkvOnlyAsFallback() {
        assertTrue(Formats.canFallBackToMkv("mp4", "max"))
        for (f in formats) for (q in qualities) {
            if (f == "mp4" && q == "max") continue
            assertFalse("$f/$q", Formats.canFallBackToMkv(f, q))
            assertEquals("$f/$q", Formats.args(f, q), Formats.args(f, q, mkvFallback = true))
        }
        val fallback = Formats.args("mp4", "max", mkvFallback = true)
        assertEquals("mkv", value(fallback, "--merge-output-format"))
        assertEquals("res,vcodec:h264,acodec:aac", value(fallback, "-S"))
        assertFalse(fallback.contains("--remux-video"))
    }

    @Test
    fun mp4Capped() {
        for (h in listOf("1080", "720")) {
            val args = Formats.args("mp4", h)
            assertEquals("bv*[height<=$h]+ba/b[height<=$h]/bv*+ba/b", value(args, "-f"))
            assertEquals("vcodec:h264,res,acodec:aac", value(args, "-S"))
            assertEquals("mp4", value(args, "--merge-output-format"))
            assertEquals("mp4", value(args, "--remux-video"))
        }
    }

    @Test
    fun mp4Smallest() {
        val args = Formats.args("mp4", "smallest")
        assertEquals("bv*[height>0]+ba/b[height>0]/bv*+ba/b", value(args, "-f"))
        assertEquals("+res,vcodec:h264,acodec:aac,+size", value(args, "-S"))
        assertEquals("mp4", value(args, "--merge-output-format"))
    }

    @Test
    fun webm() {
        val best = Formats.args("webm", "best")
        assertEquals(
            listOf(
                "-f", "bv*[ext=webm]+ba[ext=webm]/b[ext=webm]/bv*+ba/b",
                "--merge-output-format", "webm/mp4/mkv",
            ),
            best,
        )
        // yt-dlp's default order is resolution first: max is the best resolution webm.
        assertEquals(best, Formats.args("webm", "max"))
        assertEquals(
            "bv*[ext=webm][height<=720]+ba[ext=webm]/b[ext=webm][height<=720]" +
                "/bv*[height<=720]+ba/b[height<=720]/bv*+ba/b",
            value(Formats.args("webm", "720"), "-f"),
        )
        assertTrue(value(Formats.args("webm", "1080"), "-f")!!.contains("[height<=1080]"))
        assertEquals("+res,+size,+br", value(Formats.args("webm", "smallest"), "-S"))
    }

    @Test
    fun audio() {
        for (q in listOf("max", "best", "1080", "720")) {
            assertEquals(
                listOf("-f", "ba[ext=m4a]/ba/b", "-x", "--audio-format", "m4a"),
                Formats.args("m4a", q),
            )
            assertEquals(
                listOf("-f", "ba/b", "-x", "--audio-format", "mp3", "--audio-quality", "2"),
                Formats.args("mp3", q),
            )
        }
        assertEquals("+size,+br", value(Formats.args("m4a", "smallest"), "-S"))
        assertEquals("7", value(Formats.args("mp3", "smallest"), "--audio-quality"))
        assertEquals("+size,+br", value(Formats.args("mp3", "smallest"), "-S"))
    }

    @Test
    fun mp3ForASectionIsConstantBitrate() {
        assertEquals("192K", value(Formats.args("mp3", "best", forSection = true), "--audio-quality"))
        assertEquals("96K", value(Formats.args("mp3", "smallest", forSection = true), "--audio-quality"))
        // Other formats download the same for a section.
        for (f in listOf("mp4", "webm", "m4a")) {
            assertEquals(Formats.args(f, "best"), Formats.args(f, "best", forSection = true))
        }
    }

    private val window = ClipRange(297_000, 323_500)

    @Test
    fun sectionArgs_alwaysDownloadOnlyTheWindow() {
        for (f in formats) for (q in qualities) {
            val args = Formats.sectionArgs(f, q, window)
            assertEquals("$f/$q", "*297.000-323.500", value(args, "--download-sections"))
            assertEquals("$f/$q: one -f", 1, args.count { it == "-f" })
            assertTrue("$f/$q: at most one -S", args.count { it == "-S" } <= 1)
            // A WebM remuxed to MP4 after the download would look exact but start early.
            assertFalse("$f/$q", args.contains("--remux-video"))
        }
    }

    @Test
    fun sectionArgs_videoIsMp4WithH264AndHlsFirst() {
        for (f in listOf("mp4", "webm")) {
            val best = Formats.sectionArgs(f, "best", window)
            assertEquals(
                listOf(
                    "-f", "bv*[protocol^=m3u8][vcodec!=none]+ba[protocol^=m3u8]/" +
                        "bv*[vcodec!=none]+ba[acodec!=none]/b[vcodec!=none]/bv*+ba/b",
                    "-S", "vcodec:h264,res,fps,proto:m3u8,acodec:aac",
                    "--merge-output-format", "mp4",
                    "--download-sections", "*297.000-323.500",
                ),
                best,
            )
            assertEquals(
                "bv*[protocol^=m3u8][vcodec!=none][height<=720]+ba[protocol^=m3u8]/" +
                    "bv*[vcodec!=none][height<=720]+ba[acodec!=none]/b[vcodec!=none][height<=720]/" +
                    "bv*[height<=720]+ba/b[height<=720]/bv*+ba/b",
                value(Formats.sectionArgs(f, "720", window), "-f"),
            )
            assertEquals(
                "vcodec:h264,res,fps,proto:m3u8,acodec:aac",
                value(Formats.sectionArgs(f, "1080", window), "-S"),
            )
            // Max: resolution first (1440p/4K are VP9/AV1 only and get re-encoded).
            assertEquals(
                "res,vcodec:h264,fps,proto:m3u8,acodec:aac",
                value(Formats.sectionArgs(f, "max", window), "-S"),
            )
            assertEquals(
                "+res,vcodec:h264,proto:m3u8,acodec:aac,+size",
                value(Formats.sectionArgs(f, "smallest", window), "-S"),
            )
            assertEquals("mp4", value(Formats.sectionArgs(f, "max", window), "--merge-output-format"))
        }
    }

    @Test
    fun sectionArgs_audioPrefersHlsThenSelectsLikeTheFullDownload() {
        for (f in listOf("m4a", "mp3")) for (q in qualities) {
            val full = Formats.args(f, q, forSection = true)
            val expected = full.toMutableList()
            val i = expected.indexOf("-f")
            expected[i + 1] = "ba[protocol^=m3u8]/" + full[i + 1]
            assertEquals(
                expected + listOf("--download-sections", "*297.000-323.500"),
                Formats.sectionArgs(f, q, window),
            )
        }
    }

    @Test
    fun unknownValuesBehaveLikeMp4Best() {
        assertEquals(Formats.args("mp4", "best"), Formats.args("mov", "weird"))
    }

    @Test
    fun isAudioAndMime() {
        assertTrue(Formats.isAudio("m4a"))
        assertTrue(Formats.isAudio("mp3"))
        assertFalse(Formats.isAudio("mp4"))
        assertFalse(Formats.isAudio("webm"))
        assertEquals("video/mp4", Formats.mimeFor(File("a.MP4")))
        assertEquals("video/webm", Formats.mimeFor(File("a.webm")))
        assertEquals("video/x-matroska", Formats.mimeFor(File("a.mkv")))
        assertEquals("audio/mp4", Formats.mimeFor(File("a.m4a")))
        assertEquals("audio/mpeg", Formats.mimeFor(File("a.mp3")))
        assertEquals("application/octet-stream", Formats.mimeFor(File("a.bin")))
    }

    @Test
    fun downloadSettingsFallbacks() {
        assertEquals(DownloadSettings("mp4", "best", false), DownloadSettings.of(null, null, null))
        assertEquals(DownloadSettings("mp4", "best", false), DownloadSettings.of("x", "y", false))
        assertEquals(DownloadSettings("webm", "max", true), DownloadSettings.of("webm", "max", true))
        assertEquals(DownloadSettings("mp4", "720", false), DownloadSettings.of("mp4", "720", null))
        // Audio ignores the quality setting, as in Dart's AppSettings.wireQuality.
        assertEquals(DownloadSettings("mp3", "best", true), DownloadSettings.of("mp3", "smallest", true))
        assertEquals(DownloadSettings("m4a", "best", false), DownloadSettings.of("m4a", "max", false))
    }
}
