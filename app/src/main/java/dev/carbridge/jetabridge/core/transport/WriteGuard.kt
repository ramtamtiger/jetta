package dev.carbridge.jetabridge.core.transport

import dev.carbridge.jetabridge.core.diagnostics.Diag
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs blocking writes with a deadline.
 *
 * A USB accessory pipe or a TCP socket can accept a write that never completes: the peer
 * stops reading, the kernel buffer fills, and `write` blocks forever. A plain coroutine
 * `withTimeout` cannot interrupt that call, so the calling coroutine would hang with it.
 *
 * This helper puts the write on a single dedicated thread and waits for it with a deadline.
 * On timeout the caller gets an error, the transport is marked degraded and the manager
 * reconnects. The stuck thread is abandoned to the platform and reported once, which is the
 * only thing Java lets us do with a blocked native write.
 */
class WriteGuard(
    private val tag: String,
    private val timeoutMs: Long = 5_000,
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "$tag-writer").apply { isDaemon = true }
    }

    private val stallReported = AtomicBoolean(false)

    /** True once a write has timed out; the transport is no longer trustworthy. */
    val stalled: Boolean get() = stallReported.get()

    /**
     * Writes [block] on the writer thread and waits at most [timeoutMs].
     *
     * @return true when the write completed in time.
     */
    fun write(block: () -> Unit): Result<Unit> {
        if (stallReported.get()) {
            return Result.failure(TimeoutException("Writer already stalled"))
        }
        return try {
            val future = executor.submit(block)
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
            Result.success(Unit)
        } catch (timeout: TimeoutException) {
            if (stallReported.compareAndSet(false, true)) {
                Diag.log.error(tag, "WRITE_STALL no progress in ${timeoutMs}ms; marking link degraded")
            }
            Result.failure(TimeoutException("Write stalled for ${timeoutMs}ms"))
        } catch (error: Exception) {
            val cause = error.cause ?: error
            Result.failure(cause)
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        /** Default deadline for one frame write. A frame is small; five seconds is generous. */
        const val DEFAULT_TIMEOUT_MS = 5_000L
    }
}
