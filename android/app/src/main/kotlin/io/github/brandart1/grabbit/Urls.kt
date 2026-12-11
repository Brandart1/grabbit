package io.github.brandart1.grabbit

/**
 * Finds the link in shared text. Must give the same result as Dart's `extractUrl`
 * (lib/models.dart); both are tested with the same cases.
 */
object Urls {
    // What Dart's (ECMAScript) \s matches, spelled out: Java's \s is ASCII-only on
    // the JVM and a different Unicode set on Android.
    private const val SPACE =
        "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
    private val link = Regex("https?://[^$SPACE<>\"]+", RegexOption.IGNORE_CASE)
    private val trailing = Regex("[.,;:!?)\\]}>'\"…]+$")

    /** First http(s) URL in [text] with trailing punctuation removed, or null. */
    fun extract(text: String?): String? {
        if (text == null) return null
        val match = link.find(text) ?: return null
        val url = trailing.replaceFirst(match.value, "")
        return if (url.length > "https://".length) url else null
    }

    /** Host without "www.", or "" (same as Dart's `hostOf`). */
    fun host(url: String): String {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: ""
        return if (host.startsWith("www.")) host.substring(4) else host
    }
}
