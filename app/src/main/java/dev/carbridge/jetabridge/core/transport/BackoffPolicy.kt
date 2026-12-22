package dev.carbridge.jetabridge.core.transport

import kotlin.math.min

/**
 * Exponential backoff with a hard attempt ceiling and jitter.
 *
 * A transport that flaps must not turn into a wake-lock loop, so the delay grows and the
 * caller stops retrying once [maxAttempts] is exhausted.
 */
class BackoffPolicy(
    private val initialDelayMs: Long = 500L,
    private val multiplier: Double = 2.0,
    private val maxDelayMs: Long = 30_000L,
    val maxAttempts: Int = 6,
    private val jitterFraction: Double = 0.2,
) {
    /** Delay to wait before attempt [attempt] (1-based). Returns null when out of attempts. */
    fun delayFor(attempt: Int, random: () -> Double = { Math.random() }): Long? {
        if (attempt > maxAttempts) return null
        val base = initialDelayMs * Math.pow(multiplier, (attempt - 1).toDouble())
        val capped = min(base.toLong(), maxDelayMs)
        val jitter = (capped * jitterFraction * (random() - 0.5) * 2).toLong()
        return (capped + jitter).coerceAtLeast(initialDelayMs)
    }

    fun hasAttemptsLeft(attempt: Int): Boolean = attempt <= maxAttempts
}
