package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The same cases as the `extractUrl` group in test/logic_test.dart; keep them in step. */
class UrlsTest {
    @Test
    fun shareTexts() {
        assertEquals(
            "https://vm.tiktok.com/ZMabc123/",
            Urls.extract("Check out this video! https://vm.tiktok.com/ZMabc123/ #fyp"),
        )
        assertEquals(
            "https://www.instagram.com/reel/Cxyz/?igsh=abc=",
            Urls.extract("Look at this reel https://www.instagram.com/reel/Cxyz/?igsh=abc=."),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            Urls.extract("Cool video - YouTube\nhttps://www.youtube.com/watch?v=dQw4w9WgXcQ"),
        )
    }

    @Test
    fun trailingPunctuation() {
        assertEquals("https://youtu.be/dQw4w9WgXcQ?si=x", Urls.extract("(see https://youtu.be/dQw4w9WgXcQ?si=x), ok"))
        assertEquals("https://youtu.be/abc", Urls.extract("wow https://youtu.be/abc!"))
        assertEquals("https://youtu.be/abc", Urls.extract("\"https://youtu.be/abc\""))
        assertEquals("https://youtu.be/abc", Urls.extract("<https://youtu.be/abc>"))
        assertEquals("https://youtu.be/abc", Urls.extract("https://youtu.be/abc…"))
        assertEquals("https://youtu.be/abc", Urls.extract("[link: https://youtu.be/abc]}'"))
    }

    @Test
    fun firstLinkAndCase() {
        assertEquals("http://a.com/x", Urls.extract("http://a.com/x https://b.com/y"))
        assertEquals("HTTPS://YouTu.be/Abc", Urls.extract("see HTTPS://YouTu.be/Abc"))
    }

    @Test
    fun unicodeSpacesEndTheLink() {
        assertEquals("https://youtu.be/abc", Urls.extract("https://youtu.be/abc more"))
        assertEquals("https://youtu.be/abc", Urls.extract("https://youtu.be/abc more"))
        assertEquals("https://youtu.be/abc", Urls.extract("https://youtu.be/abc　more"))
        assertEquals("https://youtu.be/abc", Urls.extract("https://youtu.be/abc\tmore"))
    }

    @Test
    fun noUrl() {
        assertNull(Urls.extract("just words"))
        assertNull(Urls.extract(""))
        assertNull(Urls.extract(null))
        assertNull(Urls.extract("https://"))
        assertNull(Urls.extract("https://..."))
        assertNull(Urls.extract("ftp://a.com/x"))
        // Same quirk as Dart: the result must be longer than "https://".
        assertNull(Urls.extract("http://a"))
        assertEquals("http://ab", Urls.extract("http://ab"))
    }

    @Test
    fun host() {
        assertEquals("youtube.com", Urls.host("https://www.youtube.com/watch?v=1"))
        assertEquals("vm.tiktok.com", Urls.host("https://vm.tiktok.com/x"))
        assertEquals("", Urls.host("not a url"))
    }
}
