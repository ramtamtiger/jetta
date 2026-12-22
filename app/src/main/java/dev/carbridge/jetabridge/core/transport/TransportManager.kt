package dev.carbridge.jetabridge.core.transport

import dev.carbridge.jetabridge.core.diagnostics.DiagLog
import dev.carbridge.jetabridge.core.protocol.Channel
import dev.carbridge.jetabridge.core.protocol.Frame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns the active [Transport] and its retry loop.
 *
 * Transport implementations are deliberately dumb: they open, read, write and report.
 * Everything about *when* to reconnect lives here, so both USB and Wi-Fi get the same
 * behaviour and one place to reason about it.
 */
class TransportManager(
    private val scope: CoroutineScope,
    private val log: DiagLog,
    private val backoff: BackoffPolicy = BackoffPolicy(),
) {
    private val _state = MutableStateFlow<TransportState>(TransportState.Idle)
    val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _frames = MutableSharedFlow<Frame>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** Every frame from the peer, after the transport decoded and checksummed it. */
    val frames: SharedFlow<Frame> = _frames.asSharedFlow()

    private val outSequence = AtomicInteger(0)
    private var active: Transport? = null
    private var connectJob: Job? = null
    private var userWantsConnection = false
    private val watchdog = LinkWatchdog(scope)

    /**
     * Opens [factory]'s transport and keeps it open until [disconnect] or attempt exhaustion.
     *
     * A second call replaces the running attempt instead of being ignored: the user may be
     * correcting a mistyped address, and silently continuing to retry the old one looks like
     * the app ignoring the button.
     */
    fun connect(factory: () -> Transport) {
        userWantsConnection = true
        val previous = connectJob
        previous?.cancel()
        connectJob = scope.launch {
            // Let the previous loop release its transport before this one claims `active`.
            runCatching { previous?.join() }
            runConnectionLoop(factory)
        }
    }

    private suspend fun runConnectionLoop(factory: () -> Transport) {
        var attempt = 0
        while (userWantsConnection) {
            attempt++
            val transport = factory()
            active = transport
            log.info(TAG, "Opening ${transport.id}, attempt $attempt")

            val opened = transport.open()
            if (opened.isFailure) {
                val reason = opened.exceptionOrNull()?.message ?: "open failed"
                log.warn(TAG, "Open failed: $reason")
                val next = backoff.delayFor(attempt)
                if (next == null || !backoff.hasAttemptsLeft(attempt + 1)) {
                    _state.value = TransportState.Failed(reason)
                    log.error(TAG, "Giving up after $attempt attempts")
                    userWantsConnection = false
                    break
                }
                _state.value = TransportState.Degraded(attempt, reason)
                delay(next)
                continue
            }

            _state.value = transport.state.value
            val pump = scope.launch {
                transport.incoming.collect { frame ->
                    watchdog.onInbound()
                    _frames.emit(frame)
                }
            }
            val watcher = scope.launch {
                transport.state.collect { _state.value = it }
            }

            // A socket can stay open long after the peer stops talking. Treat silence as
            // a dead link so the UI does not claim "Connected" to a car that is gone.
            watchdog.start {
                if (transport.state.value is TransportState.Ready) {
                    transport.markSilent()
                }
            }

            // Suspend until the transport reports a degraded or failed link. Using a flow
            // terminal operator instead of polling keeps this coroutine idle meanwhile.
            runCatching {
                transport.state.first { it is TransportState.Degraded || it is TransportState.Failed }
            }

            pump.cancel()
            watcher.cancel()
            watchdog.stop()
            transport.close()
            active = null

            if (!userWantsConnection) break

            val next = backoff.delayFor(attempt)
            if (next == null) {
                _state.value = TransportState.Failed("Reconnect attempts exhausted")
                userWantsConnection = false
                break
            }
            _state.value = TransportState.Degraded(attempt, "Reconnecting")
            log.warn(TAG, "Link dropped, retrying in ${next}ms")
            delay(next)
        }
        if (!userWantsConnection) _state.value = TransportState.Idle
    }

    suspend fun send(channel: Channel, payload: ByteArray, flags: Int = 0): Result<Unit> {
        // The caller may fire a frame the instant connect() returns, before the transport has
        // finished opening. Wait briefly for an open pipe instead of dropping the frame.
        if (active == null) {
            withTimeoutOrNull(SEND_WAIT_MS) {
                state.first { it is TransportState.Handshaking || it is TransportState.Ready }
            }
        }
        val transport = active ?: return Result.failure(IllegalStateException("No active transport"))
        val frame = Frame(
            channel = channel,
            payload = payload,
            sequence = outSequence.incrementAndGet(),
            flags = flags,
        )
        return transport.send(frame)
    }

    suspend fun disconnect() {
        userWantsConnection = false
        connectJob?.cancel()
        connectJob = null
        watchdog.stop()
        active?.close()
        active = null
        _state.value = TransportState.Idle
    }

    /** Milliseconds since the last inbound frame; 0 when no frame has ever arrived. */
    fun linkIdleMs(): Long = watchdog.idleMs()

    /**
     * Promotes the live transport to Ready once the session has seen the peer's handshake.
     *
     * The transport cannot detect this itself: HELLO/HELLO_ACK are protocol messages that the
     * dispatcher decodes. Without this call the state never leaves Handshaking.
     */
    fun markReady(peer: PeerInfo) {
        active?.markReady(peer)
        _state.value = TransportState.Ready(peer)
    }

    private companion object {
        const val TAG = "TransportManager"
        const val SEND_WAIT_MS = 3_000L
    }
}
