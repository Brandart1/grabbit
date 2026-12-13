package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The same cases as the `linkKindOf` group in test/link_kind_test.dart; keep them in step. */
class LinkKindTest {
    private val cases = listOf(
        "https://www.youtube.com/watch?v=abc" to "youtube",
        "https://youtu.be/abc" to "youtube",
        "https://m.youtube.com/shorts/abc" to "youtube",
        "https://music.youtube.com/watch?v=x" to "youtube",
        "https://www.youtube-nocookie.com/embed/x" to "youtube",
        "https://notyoutube.com/watch" to "other",
        "https://youtube.com.example.org/x" to "other",
        "https://www.tiktok.com/@a/video/1" to "tiktok",
        "https://vm.tiktok.com/ZMabc/" to "tiktok",
        "https://www.instagram.com/p/AbC123_-x/" to "instagram_post",
        "https://instagram.com/p/AbC123/?igsh=xyz" to "instagram_post",
        "https://www.instagram.com/someone/p/AbC123/" to "instagram_post",
        "HTTPS://WWW.INSTAGRAM.COM/P/AbC123/" to "instagram_post",
        "https://user@www.instagram.com:443/p/AbC123/" to "instagram_post",
        "https://www.instagram.com./p/AbC123" to "instagram_post",
        "https://www.instagram.com/reel/AbC123/" to "instagram_reel",
        "https://www.instagram.com/reels/AbC123/" to "instagram_reel",
        "https://www.instagram.com/tv/AbC123" to "instagram_reel",
        "https://www.instagram.com/stories/someone/123/" to "instagram_reel",
        "https://www.instagram.com/share/p/AbC123/" to "instagram_reel",
        "https://www.instagram.com/p/" to "instagram_reel",
        "https://example.com/p/AbC123/" to "other",
        "https://instagram.com.example.org/p/AbC123/" to "other",
        "ftp://youtube.com/x" to "other",
        "not a link" to "other",
        "" to "other",
    )

    @Test
    fun kinds() {
        for ((url, kind) in cases) assertEquals(url, kind, LinkKind.of(url).wire)
    }

    @Test
    fun instagramShortcode() {
        assertEquals("p" to "AbC123_-x", LinkKind.instagramMedia("https://www.instagram.com/p/AbC123_-x/?img_index=2"))
        assertEquals("reel" to "AbC", LinkKind.instagramMedia("https://instagram.com/someone/reel/AbC#x"))
        assertNull(LinkKind.instagramMedia("https://www.instagram.com/someone/"))
        assertNull(LinkKind.instagramMedia("https://example.com/p/AbC"))
    }

    @Test
    fun videoKeys() {
        assertEquals("instagram", LinkKind.INSTAGRAM_POST.videoKey)
        assertEquals("instagram", LinkKind.INSTAGRAM_REEL.videoKey)
        assertEquals(
            listOf("youtube", "tiktok", "instagram", "other"),
            LinkKind.entries.map { it.videoKey }.distinct(),
        )
    }

    // ---- settings per kind (what FlutterPrefs.settings reads) ----

    private fun settings(url: String, prefs: Map<String, String>, keep: Boolean? = null) =
        DownloadSettings.forKind(LinkKind.of(url), prefs::get, keep)

    @Test
    fun settingsPerKind() {
        val prefs = mapOf(
            "format.youtube" to "webm", "quality.youtube" to "max",
            "format.tiktok" to "m4a", "quality.tiktok" to "720",
            "format.instagram" to "mp4", "quality.instagram" to "smallest",
            "format.other" to "mp3", "quality.other" to "1080",
            "imageFormat" to "png",
        )
        assertEquals(DownloadSettings("webm", "max", false, "png"), settings("https://youtu.be/a", prefs))
        // Audio sends "best".
        assertEquals(DownloadSettings("m4a", "best", true, "png"), settings("https://vm.tiktok.com/a/", prefs, true))
        assertEquals(DownloadSettings("mp4", "smallest", false, "png"), settings("https://www.instagram.com/reel/a/", prefs))
        assertEquals(DownloadSettings("mp4", "smallest", false, "png"), settings("https://www.instagram.com/p/a/", prefs))
        assertEquals(DownloadSettings("mp3", "best", false, "png"), settings("https://vimeo.com/1", prefs))
    }

    @Test
    fun settingsMigrateFromTheSingleDefault() {
        // Before per-kind defaults: only "format"/"quality". Every video kind starts with them.
        val old = mapOf("format" to "webm", "quality" to "720")
        for (url in listOf("https://youtu.be/a", "https://www.tiktok.com/@a/video/1",
            "https://www.instagram.com/p/a/", "https://example.com/v")) {
            assertEquals(url, DownloadSettings("webm", "720", false, "jpg"), settings(url, old))
        }
        // A kind with its own value wins; the others keep the old default.
        val mixed = old + mapOf("format.youtube" to "mp4", "quality.youtube" to "max")
        assertEquals(DownloadSettings("mp4", "max", false, "jpg"), settings("https://youtu.be/a", mixed))
        assertEquals(DownloadSettings("webm", "720", false, "jpg"), settings("https://vimeo.com/1", mixed))
    }

    @Test
    fun settingsFallbacks() {
        assertEquals(DownloadSettings("mp4", "best", false, "jpg"), settings("https://youtu.be/a", emptyMap()))
        val bad = mapOf("format.youtube" to "avi", "quality.youtube" to "8k", "imageFormat" to "gif")
        assertEquals(DownloadSettings("mp4", "best", false, "jpg"), settings("https://youtu.be/a", bad))
        assertEquals("webp", DownloadSettings.imageFormatOf("webp"))
        assertEquals("jpg", DownloadSettings.imageFormatOf(null))
    }
}
