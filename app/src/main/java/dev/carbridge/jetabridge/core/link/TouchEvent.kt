package dev.carbridge.jetabridge.core.link

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One touch sample sent by the head unit.
 *
 * Coordinates are normalised to 0..1 of the head unit's display, so the phone can map them
 * onto its own screen whatever the two resolutions and aspect ratios are. Sending pixels
 * would force both sides to agree on a layout, which breaks the moment a car shows a
 * different tile geometry.
 */
data class TouchEvent(
    val pointerId: Int,
    val phase: Phase,
    val x: Float,
    val y: Float,
    /** Milliseconds the gesture has been held so far; drives swipe and long-press timing. */
    val durationMs: Int,
    /** Gesture id groups the samples of one finger down-to-up sequence. */
    val gestureId: Int,
) {
    enum class Phase(val code: Int) {
        DOWN(1),
        MOVE(2),
        UP(3),
        CANCEL(4),
        ;

        companion object {
            fun fromCode(code: Int): Phase? = entries.firstOrNull { it.code == code }
        }
    }

    init {
        require(x in 0f..1f) { "x must be normalised, was $x" }
        require(y in 0f..1f) { "y must be normalised, was $y" }
    }

    companion object {
        /** pointerId, phase, x, y, durationMs, gestureId */
        const val SIZE_BYTES: Int = 4 + 1 + 4 + 4 + 4 + 4

        fun decode(payload: ByteArray): TouchEvent? {
            if (payload.size < SIZE_BYTES) return null
            val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
            val pointerId = buffer.int
            val phase = Phase.fromCode(buffer.get().toInt() and 0xFF) ?: return null
            val x = buffer.float.coerceIn(0f, 1f)
            val y = buffer.float.coerceIn(0f, 1f)
            val duration = buffer.int.coerceAtLeast(0)
            val gestureId = buffer.int
            return TouchEvent(pointerId, phase, x, y, duration, gestureId)
        }

        fun encode(event: TouchEvent): ByteArray {
            val buffer = ByteBuffer.allocate(SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
            buffer.putInt(event.pointerId)
            buffer.put(event.phase.code.toByte())
            buffer.putFloat(event.x)
            buffer.putFloat(event.y)
            buffer.putInt(event.durationMs)
            buffer.putInt(event.gestureId)
            return buffer.array()
        }
    }
}
