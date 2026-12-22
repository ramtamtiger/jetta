package dev.carbridge.jetabridge.core.link

import dev.carbridge.jetabridge.core.protocol.Channel
import dev.carbridge.jetabridge.core.protocol.Frame
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Routes frames to per-channel handlers.
 *
 * One transport carries every channel, so the dispatcher is the only place that knows the
 * channel id space. Handlers register for exactly one [Channel]; a frame with no handler is
 * counted in [unhandled] rather than dropped silently, because an unexplained gap in a
 * vehicle bus is a bug worth seeing.
 */
class ChannelDispatcher {

    fun interface Handler {
        /** Called on the dispatcher's single consumer coroutine; must not block. */
        suspend fun onFrame(frame: Frame)
    }

    private val handlers = ConcurrentHashMap<Channel, MutableList<Handler>>()
    private val counters = ConcurrentHashMap<Channel, AtomicLong>()

    val unhandled = AtomicLong(0)
    val total = AtomicLong(0)

    fun register(channel: Channel, handler: Handler) {
        handlers.computeIfAbsent(channel) { mutableListOf() }.add(handler)
    }

    fun unregister(channel: Channel, handler: Handler) {
        handlers[channel]?.remove(handler)
    }

    /** Number of frames seen for [channel]; exposed for the diagnostics screen. */
    fun countFor(channel: Channel): Long = counters[channel]?.get() ?: 0L

    suspend fun dispatch(frame: Frame) {
        total.incrementAndGet()
        counters.computeIfAbsent(frame.channel) { AtomicLong() }.incrementAndGet()

        val registered = handlers[frame.channel]
        if (registered.isNullOrEmpty()) {
            if (frame.channel != Channel.UNKNOWN) unhandled.incrementAndGet()
            return
        }
        // Copy to a local list so a handler may unregister itself during dispatch.
        for (handler in registered.toList()) {
            handler.onFrame(frame)
        }
    }

    fun resetCounters() {
        counters.clear()
        unhandled.set(0)
        total.set(0)
    }
}
