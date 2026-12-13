package io.github.brandart1.grabbit

import android.util.Log

/**
 * Phase timings for diagnosing slow downloads on a phone with
 * `adb logcat -s GrabbitTiming`. Lines hold only durations, sizes, counts, format ids
 * and path names: never a link, title or file name.
 */
object Timing {
    const val TAG = "GrabbitTiming"

    fun now(): Long = System.nanoTime()

    fun ms(sinceNanos: Long): Long = (System.nanoTime() - sinceNanos) / 1_000_000

    /** Logs "<phase> <ms> ms <details>". */
    fun log(phase: String, sinceNanos: Long, details: String = "") {
        val line = "$phase ${ms(sinceNanos)} ms" + if (details.isEmpty()) "" else " $details"
        // android.util.Log is a stub in JVM unit tests: print there instead.
        runCatching { Log.i(TAG, line) }.onFailure { println("$TAG $line") }
    }

    fun note(message: String) {
        runCatching { Log.i(TAG, message) }
    }
}
