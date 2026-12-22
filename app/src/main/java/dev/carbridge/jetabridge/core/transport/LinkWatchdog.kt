package dev.carbridge.jetabridge.core.transport

import dev.carbridge.jetabridge.core.diagnostics.Diag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Detects a link that is open but dead.
 *
 * A socket stays "connected" long after the peer stops answering: the head unit reboots, the
 * car cuts accessory power, or Wi-Fi drops without a FIN. Without a watchdog the app shows
 * "Connected" forever and every frame vanishes.
 *
 * The watchdog watches *incoming traffic*, not a keepalive the peer may ignore: a healthy
 * link always carries something (video acks, CAN frames, heartbeats). Silence past the
 * deadline is treated as a dead link and the manager reconnects.
 */
class LinkWatchdog(
    private val scope: CoroutineScope,
    private val silentTimeoutMs: Long = 15_000,
    private val checkIntervalMs: Long = 1_000,
) {
    private val lastInboundAt = AtomicLong(0)
    private var job: Job? = null

    /**
     * Runs on a background dispatcher, not the caller's.
     *
     * The watchdog must fire even when the caller's thread is busy: a stalled main thread was
     * measured delaying this check by over a minute, which defeats its purpose.
     */
    private val watchdogScope = CoroutineScope(scope.coroutineContext + kotlinx.coroutines.Dispatchers.Default)

    /** Records that the peer sent something. Cheap enough to call per frame. */
    fun onInbound() {
        lastInboundAt.set(System.currentTimeMillis())
    }

    /** Starts watching; [onSilent] fires once per silence period. */
    fun start(onSilent: () -> Unit) {
        if (job?.isActive == true) return
        lastInboundAt.set(System.currentTimeMillis())
        job = watchdogScope.launch {
            var reported = false
            while (isActive) {
                delay(checkIntervalMs)
                val idle = System.currentTimeMillis() - lastInboundAt.get()
                if (idle >= silentTimeoutMs) {
                    if (!reported) {
                        reported = true
                        Diag.log.warn(TAG, "LINK_SILENT no frames for ${idle}ms")
                        onSilent()
                    }
                } else if (reported) {
                    reported = false
                    Diag.log.info(TAG, "LINK_ALIVE frames resumed")
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun idleMs(): Long =
        if (lastInboundAt.get() == 0L) 0L else System.currentTimeMillis() - lastInboundAt.get()

    private companion object {
        const val TAG = "LinkWatchdog"
    }
}
