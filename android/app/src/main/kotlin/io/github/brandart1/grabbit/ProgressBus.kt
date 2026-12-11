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

    fun emit(event: Map<String, Any?>) {
        val taskId = event["taskId"] as String
        when (event["state"]) {
            "done", "error", "cancelled" -> latest.remove(taskId)
            else -> latest[taskId] = event
        }
        main.post { sinks.toList().forEach { it.success(event) } }
    }
}
