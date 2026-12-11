package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorsTest {
    private fun assertCode(expected: String, vararg messages: String) {
        for (m in messages) assertEquals(m, expected, Errors.code(m))
    }

    @Test
    fun unavailable() = assertCode(
        "unavailable",
        "ERROR: [youtube] abc: Video unavailable",
        "ERROR: [youtube] abc: Video unavailable. This video has been removed by the uploader",
        "ERROR: [youtube] abc: This video is no longer available because the YouTube account " +
            "associated with this video has been terminated.",
        "ERROR: [TikTok] 123: Video not available, status code 10204; the video does not exist",
        "ERROR: [generic] Unable to download webpage: HTTP Error 404: Not Found (caused by <HTTPError 404: Not Found>)",
        "ERROR: [vimeo] 1: HTTP Error 410: Gone",
        "ERROR: [youtube] abc: This video isn't available anymore",
        "ERROR: The post has been deleted",
    )

    @Test
    fun storage() = assertCode(
        "storage",
        "ERROR: unable to write data: [Errno 28] No space left on device",
        "OSError: [Errno 28] No space left on device: '/data/user/0/x/f.mp4.part'",
        "ERROR: Postprocessing: Error writing trailer: No space left on device",
        "write failed: ENOSPC (No space left on device)",
        // Even when the same output mentions something else.
        "WARNING: unable to connect\nERROR: [Errno 28] No space left on device",
    )

    @Test
    fun privateBeatsUnavailable() = assertCode(
        "private",
        "ERROR: [youtube] abc: Private video. Sign in if you've been granted access to this video",
        "ERROR: [youtube] abc: Video unavailable. This video is private",
        "ERROR: [Instagram] x: This account is private",
    )

    @Test
    fun loginBeatsUnavailable() = assertCode(
        "login_required",
        "ERROR: [Instagram] x: Requested content is not available, rate-limit reached or login required. " +
            "Use --cookies, --cookies-from-browser",
        "ERROR: [youtube] abc: Sign in to confirm your age. This video may be inappropriate for some users.",
    )

    @Test
    fun network() = assertCode(
        "network",
        "ERROR: Unable to download webpage: <urlopen error [Errno 7] No address associated with hostname>",
        "ERROR: [youtube] abc: Unable to download API page: The read operation timed out",
    )

    @Test
    fun unsupported() = assertCode(
        "unsupported",
        "ERROR: Unsupported URL: https://example.com/",
        "ERROR: [Instagram] x: There is no video in this post",
        "ERROR: [generic] 'foo' is not a valid URL",
    )

    @Test
    fun unknown() = assertCode(
        "unknown",
        "ERROR: something odd happened",
        "",
        // A wrong format selection or a geo block is not a deleted video.
        "ERROR: [youtube] abc: Requested format is not available. Use --list-formats",
        "ERROR: [youtube] abc: Video unavailable. The uploader has not made this video available in your country",
    )

    @Test
    fun postprocessingFailures() {
        assertTrue(Errors.isPostprocessing("ERROR: Postprocessing: Conversion failed!"))
        assertTrue(Errors.isPostprocessing("WARNING: x\nERROR: ffmpeg exited with code 1"))
        assertFalse(Errors.isPostprocessing("ERROR: Unsupported URL: https://example.com/"))
        // A warning that mentions ffmpeg is not the error.
        assertFalse(Errors.isPostprocessing("WARNING: ffmpeg is old\nERROR: Video unavailable"))
        // Out of space while merging: retrying as mkv would not help.
        assertFalse(Errors.isPostprocessing("ERROR: Postprocessing: No space left on device"))
    }

    @Test
    fun detailsKeepsTheErrorLines() {
        assertEquals(
            "ERROR: one\nERROR: two",
            Errors.details("[youtube] Extracting\nERROR: one\nWARNING: w\n  ERROR: two \n"),
        )
        assertEquals("b\nc\nd", Errors.details("a\nb\nc\nd"))
    }
}
