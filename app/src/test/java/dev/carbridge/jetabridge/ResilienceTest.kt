package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.diagnostics.DiagLog
import dev.carbridge.jetabridge.core.diagnostics.HealthSnapshot
import dev.carbridge.jetabridge.core.transport.BackoffPolicy
import dev.carbridge.jetabridge.core.transport.WriteGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ResilienceTest {

    @Test
    fun `write guard returns success for a fast write`() {
        val guard = WriteGuard("test", timeoutMs = 2_000)
        try {
            var ran = false
            val result = guard.write { ran = true }
            assertTrue(result.isSuccess)
            assertTrue(ran)
            assertFalse(guard.stalled)
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun `write guard reports a stalled write and marks the link unusable`() {
        val guard = WriteGuard("test", timeoutMs = 150)
        try {
            val release = CountDownLatch(1)
            val result = guard.write {
                // Simulates a blocking write that never returns.
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(result.isFailure)
            assertTrue(guard.stalled)
            release.countDown()
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun `write guard refuses further writes once stalled`() {
        val guard = WriteGuard("test", timeoutMs = 100)
        try {
            val release = CountDownLatch(1)
            guard.write { release.await(5, TimeUnit.SECONDS) }
            release.countDown()

            val second = guard.write { /* would otherwise succeed */ }
            assertTrue(second.isFailure)
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun `write guard surfaces the underlying exception`() {
        val guard = WriteGuard("test", timeoutMs = 2_000)
        try {
            val result = guard.write { throw IOException("socket closed") }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals("socket closed", result.exceptionOrNull()?.message)
        } finally {
            guard.shutdown()
        }
    }

    @Test
    fun `backoff grows, caps and then refuses more attempts`() {
        val policy = BackoffPolicy(initialDelayMs = 100, multiplier = 2.0, maxDelayMs = 1_000, maxAttempts = 5)
        val noJitter = { 0.5 }  // 0.5 means zero jitter

        assertEquals(100L, policy.delayFor(1, noJitter))
        assertEquals(200L, policy.delayFor(2, noJitter))
        assertEquals(400L, policy.delayFor(3, noJitter))
        assertEquals(800L, policy.delayFor(4, noJitter))
        assertEquals(1_000L, policy.delayFor(5, noJitter))  // capped
        assertNull(policy.delayFor(6, noJitter))
    }

    @Test
    fun `backoff never returns a delay below the initial value`() {
        val policy = BackoffPolicy(initialDelayMs = 500, maxDelayMs = 30_000, maxAttempts = 3)
        repeat(20) {
            val delay = policy.delayFor(1) { Math.random() }
            assertNotNull(delay)
            assertTrue("delay=$delay", delay!! >= 500)
        }
    }

    @Test
    fun `backoff attempt ceiling is respected`() {
        val policy = BackoffPolicy(maxAttempts = 3)
        assertTrue(policy.hasAttemptsLeft(3))
        assertFalse(policy.hasAttemptsLeft(4))
    }

    @Test
    fun `health snapshot renders every field`() {
        val snapshot = HealthSnapshot(
            heapUsedMb = 42,
            heapMaxMb = 256,
            backgroundRestricted = true,
            batteryOptimisationIgnored = false,
            powerSaveMode = true,
            linkIdleMs = 1234,
        )
        val text = snapshot.format()
        assertTrue(text.contains("heapMb=42/256"))
        assertTrue(text.contains("backgroundRestricted=true"))
        assertTrue(text.contains("batteryExempt=false"))
        assertTrue(text.contains("powerSave=true"))
        assertTrue(text.contains("linkIdleMs=1234"))
    }

    @Test
    fun `diagnostics masks a token embedded in a frame log line`() {
        val masked = DiagLog.maskSecrets("frame auth=Bearer abc.def.ghi sent")
        assertFalse(masked.contains("abc.def.ghi"))
        assertTrue(masked.contains("[redacted]"))
    }
}
