package io.github.brandart1.grabbit

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * Fans progress events out to every attached Flutter engine (MainActivity and
 * ShareActivity each have their own EventChannel sink).
 */
object ProgressBus {
    private val main = Handler(Looper.getMainLooper())
    private val sinks = LinkedHashSet<EventChannel.EventSink>() // main thread only
    private val latest = ConcurrentHashMap<String, Map<String, Any?>>() // unfinished tasks
    // The last event of recently finished tasks, for a UI that attaches late
    // (the share pop-up's Flutter engine starts after the native download).
    private val finished = LinkedHashMap<String, Map<String, Any?>>()
    private const val KEEP_FINISHED = 16

    @Volatile
    var hasListeners = false
        private set

    /** Main thread. A new listener gets the latest event of each unfinished task. */
    fun add(sink: EventChannel.EventSink) {
        sinks.add(sink)
        hasListeners = true
        latest.values.forEach { sink.success(it) }
    }

    /** Main thread. */
    fun remove(sink: EventChannel.EventSink) {
        sinks.remove(sink)
        hasListeners = sinks.isNotEmpty()
    }

    /** The newest event of [taskId], also after it finished; null if unknown. */
    fun snapshot(taskId: String): Map<String, Any?>? =
        latest[taskId] ?: synchronized(finished) { finished[taskId] }

    fun emit(event: Map<String, Any?>) {
        val taskId = event["taskId"] as String
        when (event["state"]) {
            "done", "error", "cancelled" -> {
                // Into `finished` first, so snapshot() never sees a gap.
                synchronized(finished) {
                    finished[taskId] = event
                    while (finished.size > KEEP_FINISHED) finished.remove(finished.keys.first())
                }
                latest.remove(taskId)
            }
            else -> latest[taskId] = event
        }
        main.post { sinks.toList().forEach { it.success(event) } }
    }
}
