package io.github.brandart1.grabbit

import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * ETA from bytes: the speed is an exponential moving average (time constant
 * [tauMs]) of the speed between updates at least [minIntervalMs] apart, so a burst
 * of finished segments or a slow one doesn't swing it. No ETA during the first
 * [warmupMs] (the first speeds are mostly connection setup). Pure; times in ms.
 */
class EtaEstimator(
    private val tauMs: Double = 4000.0,
    private val warmupMs: Long = 3000,
    private val minIntervalMs: Long = 500,
) {
    private var startMs = -1L
    private var lastMs = -1L
    private var lastBytes = 0L
    private var speed = -1.0 // bytes per ms

    /** Smoothed speed in bytes per second, or -1 before the first measurement. */
    val bytesPerSecond: Double get() = if (speed < 0) -1.0 else speed * 1000

    /** Seconds left for [total] − [done] bytes, or -1 while unknown. */
    fun update(nowMs: Long, done: Long, total: Long): Int {
        if (startMs < 0) {
            startMs = nowMs
            lastMs = nowMs
            lastBytes = done
            return -1
        }
        val dt = nowMs - lastMs
        if (dt >= minIntervalMs) {
            val inst = (done - lastBytes).coerceAtLeast(0).toDouble() / dt
            speed = if (speed < 0) inst else speed + (1 - exp(-dt / tauMs)) * (inst - speed)
            lastMs = nowMs
            lastBytes = done
        }
        if (nowMs - startMs < warmupMs || speed <= 0 || total <= 0) return -1
        val left = (total - done).coerceAtLeast(0)
        return (left / speed / 1000).roundToInt()
    }
}

/**
 * Steadies the ETA yt-dlp prints (it jumps, e.g. between a minute and an hour while
 * ffmpeg fetches a section): the median of the last [window] values drops single
 * spikes, then an exponential moving average (time constant [tauMs]) that counts the
 * previous estimate down between updates. Nothing during the first [warmupMs] after a
 * [reset] (yt-dlp's first estimates are the wildest). Pure; times in ms.
 */
class EtaSmoother(
    private val tauMs: Double = 5000.0,
    private val warmupMs: Long = 3000,
    private val window: Int = 5,
) {
    private val recent = ArrayDeque<Int>()
    private var startMs = -1L
    private var lastMs = -1L
    private var smoothed = -1.0

    /** Call when a new stream starts (yt-dlp's progress goes back to 0). */
    fun reset() {
        recent.clear()
        startMs = -1L
        lastMs = -1L
        smoothed = -1.0
    }

    /** [rawSeconds] < 0 = unknown. Returns the ETA to show, or -1. */
    fun update(nowMs: Long, rawSeconds: Int): Int {
        if (startMs < 0) startMs = nowMs
        if (rawSeconds >= 0) {
            recent.addLast(rawSeconds)
            while (recent.size > window) recent.removeFirst()
            val median = recent.sorted()[recent.size / 2].toDouble()
            smoothed = if (smoothed < 0 || lastMs < 0) median else {
                val dt = (nowMs - lastMs).coerceAtLeast(0)
                val predicted = (smoothed - dt / 1000.0).coerceAtLeast(0.0)
                predicted + (1 - exp(-dt / tauMs)) * (median - predicted)
            }
            lastMs = nowMs
        }
        if (smoothed < 0 || nowMs - startMs < warmupMs) return -1
        val sinceLast = if (lastMs < 0) 0.0 else (nowMs - lastMs) / 1000.0
        return (smoothed - sinceLast).coerceAtLeast(0.0).roundToInt()
    }
}

/**
 * Total bytes of a segmented download while it runs. [expected] per segment: a size
 * hint (e.g. YouTube's byte ranges in the segment URL) or duration × bitrate, 0 if
 * unknown; [group] per segment (video / audio), whose hints are corrected by the
 * ratio of actual to expected bytes of that group's finished segments. Not
 * thread-safe; callers synchronize.
 */
class SizeEstimate(private val expected: LongArray, private val group: IntArray) {
    private val actual = LongArray(expected.size) { -1L }
    private val received = LongArray(expected.size)

    init {
        require(expected.size == group.size)
    }

    /** Bytes received so far for segment [i] (also while it is still downloading). */
    fun progress(i: Int, bytes: Long) {
        received[i] = bytes
    }

    /** Segment [i] finished with [bytes]. */
    fun finished(i: Int, bytes: Long) {
        actual[i] = bytes
        received[i] = bytes
    }

    /** A retry starts segment [i] again. */
    fun restart(i: Int) {
        received[i] = 0
    }

    val done: Long get() = received.sum()

    /** Estimated total; never below [done]. 0 when nothing is known yet. */
    val total: Long
        get() {
            val ratio = DoubleArray((group.maxOrNull() ?: 0) + 1) { g ->
                var a = 0L
                var e = 0L
                for (i in expected.indices) if (group[i] == g && actual[i] >= 0 && expected[i] > 0) {
                    a += actual[i]
                    e += expected[i]
                }
                if (e > 0) a.toDouble() / e else 1.0
            }
            // Mean actual size per group, for segments without a hint.
            val mean = DoubleArray(ratio.size) { g ->
                val sizes = expected.indices.filter { group[it] == g && actual[it] >= 0 }.map { actual[it] }
                if (sizes.isEmpty()) 0.0 else sizes.average()
            }
            var t = 0.0
            for (i in expected.indices) {
                t += when {
                    actual[i] >= 0 -> actual[i].toDouble()
                    expected[i] > 0 -> maxOf(expected[i] * ratio[group[i]], received[i].toDouble())
                    else -> maxOf(mean[group[i]], received[i].toDouble())
                }
            }
            return maxOf(t.toLong(), done)
        }
}

/** A percentage that never goes backwards and stays below 100 until [finish]. */
class MonotonicPercent {
    var value = 0.0
        private set

    fun update(done: Long, total: Long): Double {
        if (total > 0) value = maxOf(value, minOf(99.9, done * 100.0 / total))
        return value
    }
}
