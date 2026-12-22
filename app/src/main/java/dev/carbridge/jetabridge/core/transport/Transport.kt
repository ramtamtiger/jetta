package dev.carbridge.jetabridge.core.transport

import dev.carbridge.jetabridge.core.protocol.Frame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Connection lifecycle shared by every transport implementation. */
sealed interface TransportState {
    /** Nothing is open; no background work is running. */
    data object Idle : TransportState

    /** Opening the underlying channel (USB accessory, TCP socket, ...). */
    data object Opening : TransportState

    /** Channel is open, protocol handshake in progress. */
    data object Handshaking : TransportState

    /** Channel is open and the peer answered the handshake. */
    data class Ready(val peer: PeerInfo) : TransportState

    /** Channel is open but the link is failing; a reconnect is scheduled. */
    data class Degraded(val attempt: Int, val reason: String) : TransportState

    /** Shutting down on purpose. */
    data object Closing : TransportState

    /** Terminal failure that needs a user decision (permission, incompatible peer). */
    data class Failed(val reason: String) : TransportState
}

/** What the peer told us about itself during the handshake. */
data class PeerInfo(
    val protocolMajor: Int,
    val protocolMinor: Int,
    val buildId: String,
    val role: String,
)

/**
 * A bidirectional frame pipe to the head unit.
 *
 * Implementations must be safe to call from any coroutine: [open] and [send] are
 * suspending, [close] must be idempotent. The manager owns retry policy, so a transport
 * reports failures through [state] and by closing [incoming] rather than retrying itself.
 */
interface Transport {
    val id: String

    val state: StateFlow<TransportState>

    /** Frames from the peer. Completes when the underlying stream ends. */
    val incoming: Flow<Frame>

    suspend fun open(): Result<Unit>

    suspend fun send(frame: Frame): Result<Unit>

    /**
     * Marks the link as fully established after the protocol handshake.
     *
     * Opening a socket only reaches [TransportState.Handshaking]; a transport cannot know
     * when the peer answered HELLO, because that is a protocol concern owned by the session.
     * Without this call the state stays at Handshaking forever, which silently disables every
     * feature gated on [TransportState.Ready] — the heartbeat among them.
     */
    fun markReady(peer: PeerInfo)

    /**
     * Reports that the link has carried no traffic for too long.
     *
     * Called by the manager's watchdog. Implementations move to [TransportState.Degraded],
     * which makes the manager tear the connection down and reconnect.
     */
    fun markSilent()

    suspend fun close()
}
