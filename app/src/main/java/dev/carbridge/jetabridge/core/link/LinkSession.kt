package dev.carbridge.jetabridge.core.link

import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.mirror.MirrorTouchService
import dev.carbridge.jetabridge.core.protocol.Channel
import dev.carbridge.jetabridge.core.protocol.Frame
import dev.carbridge.jetabridge.core.protocol.ProtocolVersion
import dev.carbridge.jetabridge.core.transport.PeerInfo
import dev.carbridge.jetabridge.core.transport.TransportManager
import dev.carbridge.jetabridge.core.transport.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Ties the transport, the channel dispatcher and the feature handlers together.
 *
 * This is the only class that knows about *all* channels. Each feature registers a handler
 * here and receives typed callbacks, so a new channel means a new small handler rather than
 * another branch in a growing `when`.
 */
class LinkSession(
    private val scope: CoroutineScope,
    private val transportManager: TransportManager,
    private val localBuildId: String = "unknown",
) {
    private val dispatcher = ChannelDispatcher()

    private val _vehicleState = MutableStateFlow(VehicleState())
    val vehicleState: StateFlow<VehicleState> = _vehicleState.asStateFlow()

    private val _peer = MutableStateFlow<PeerInfo?>(null)
    val peer: StateFlow<PeerInfo?> = _peer.asStateFlow()

    private val _touchBridgeActive = MutableStateFlow(MirrorTouchService.isEnabled)
    val touchBridgeActive: StateFlow<Boolean> = _touchBridgeActive.asStateFlow()

    val connectionState: StateFlow<TransportState> get() = transportManager.state

    private var started = false
    private var heartbeatJob: kotlinx.coroutines.Job? = null
    private var handshakeFallback: kotlinx.coroutines.Job? = null
    private val heartbeatCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /** Counts failed video sends so a dead link logs once, not once per frame. */
    private val videoFailures = java.util.concurrent.atomic.AtomicInteger(0)

    fun start() {
        if (started) return
        started = true

        registerHandlers()

        scope.launch {
            transportManager.frames.collect { frame ->
                dispatcher.dispatch(frame)
            }
        }

        scope.launch {
            transportManager.state.collect { state ->
                when (state) {
                    is TransportState.Handshaking -> {
                        // Send HELLO once per handshake and arm a fallback: a peer that does
                        // not implement HELLO_ACK but still streams frames must not stay stuck
                        // in Handshaking, or every Ready-gated feature stays off.
                        linkSessionHelloSent()
                        scheduleHandshakeFallback()
                    }
                    is TransportState.Ready -> {
                        Diag.log.info(TAG, "Link ready: ${state.peer.buildId}")
                        _peer.value = state.peer
                        startHeartbeat()
                    }
                    is TransportState.Degraded -> {
                        Diag.log.warn(TAG, "Link degraded: ${state.reason}")
                        stopHeartbeat()
                    }
                    is TransportState.Failed -> {
                        Diag.log.error(TAG, "Link failed: ${state.reason}")
                        _peer.value = null
                        stopHeartbeat()
                    }
                    else -> Unit
                }
            }
        }
    }

    /**
     * Sends a PING every few seconds while the link is up.
     *
     * Without it the connection is silent whenever nothing is being mirrored, and a peer with
     * an idle timeout drops the socket — visible in a real log as a connect/close loop every
     * 30 seconds. The heartbeat also proves the link is alive in the direction the video does
     * not cover.
     */
    private fun startHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(HEARTBEAT_INTERVAL_MS)
                val nonce = heartbeatCounter.incrementAndGet()
                val payload = ControlMessage.encode(ControlMessage.Ping(nonce))
                val sent = transportManager.send(Channel.CONTROL, payload)
                if (sent.isFailure) {
                    Diag.log.warn(TAG, "HEARTBEAT send failed: ${sent.exceptionOrNull()?.message}")
                }
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private var helloJob: kotlinx.coroutines.Job? = null

    /** Sends HELLO once per handshake. */
    private fun linkSessionHelloSent() {
        if (helloJob?.isActive == true) return
        helloJob = scope.launch {
            val payload = ControlMessage.encode(ControlMessage.localHello(localBuildId))
            val sent = transportManager.send(Channel.CONTROL, payload)
            if (sent.isFailure) {
                Diag.log.warn(TAG, "HELLO send failed: ${sent.exceptionOrNull()?.message}")
            } else {
                Diag.log.info(TAG, "HELLO sent")
            }
        }
    }

    /**
     * Promotes the link to Ready if the peer streams frames without answering HELLO.
     *
     * Some implementations skip the handshake entirely. Waiting for an ACK that will never
     * come would leave the link permanently half-open, so after a grace period a peer that is
     * demonstrably sending frames is treated as connected.
     */
    private fun scheduleHandshakeFallback() {
        if (handshakeFallback?.isActive == true) return
        handshakeFallback = scope.launch {
            kotlinx.coroutines.delay(HANDSHAKE_FALLBACK_MS)
            val current = transportManager.state.value
            if (current is TransportState.Handshaking) {
                Diag.log.warn(TAG, "No HELLO_ACK after ${HANDSHAKE_FALLBACK_MS}ms, assuming ready")
                transportManager.markReady(
                    PeerInfo(
                        protocolMajor = ProtocolVersion.MAJOR,
                        protocolMinor = ProtocolVersion.MINOR,
                        buildId = "unknown",
                        role = "unknown",
                    ),
                )
            }
        }
    }

    private fun registerHandlers() {
        dispatcher.register(Channel.CONTROL) { frame ->
            val message = ControlMessage.decode(frame.payload)
            if (message == null) {
                Diag.log.warn(TAG, "Undecodable control message (${frame.payload.size} bytes)")
                return@register
            }
            when (message) {
                is ControlMessage.HelloAck -> {
                    if (!ProtocolVersion.isCompatible(message.protocolMajor)) {
                        Diag.log.error(
                            TAG,
                            "Peer speaks protocol ${message.protocolMajor}.${message.protocolMinor}",
                        )
                        return@register
                    }
                    val info = PeerInfo(
                        protocolMajor = message.protocolMajor,
                        protocolMinor = message.protocolMinor,
                        buildId = message.buildId,
                        role = message.role,
                    )
                    Diag.log.info(TAG, "HELLO_ACK from ${info.buildId} (${info.role})")
                    _peer.value = info
                    // The transport cannot promote itself: only the session knows the peer
                    // answered. Without this the state stays Handshaking and the heartbeat
                    // never starts, which was the cause of the 30-second reconnect loop.
                    transportManager.markReady(info)
                }
                is ControlMessage.Ping -> {
                    transportManager.send(Channel.CONTROL, ControlMessage.encode(ControlMessage.Pong(message.nonce)))
                }
                is ControlMessage.Error -> {
                    Diag.log.warn(TAG, "Peer error ${message.code}: ${message.text}")
                }
                else -> Unit
            }
        }

        dispatcher.register(Channel.TOUCH) { frame ->
            val event = TouchEvent.decode(frame.payload)
            if (event == null) {
                Diag.log.warn(TAG, "Undecodable touch event (${frame.payload.size} bytes)")
                return@register
            }
            val delivered = MirrorTouchService.dispatch(event)
            if (!delivered) {
                _touchBridgeActive.value = false
                Diag.log.warn(TAG, "Touch dropped: accessibility service is not enabled")
            } else {
                _touchBridgeActive.value = true
            }
        }

        dispatcher.register(Channel.CANBUS) { frame ->
            val state = VehicleState.decode(frame.payload)
            if (state == null) {
                Diag.log.warn(TAG, "Undecodable CAN state (${frame.payload.size} bytes)")
                return@register
            }
            _vehicleState.value = state
        }

        dispatcher.register(Channel.SYSTEM) { frame ->
            Diag.log.info(TAG, "System event: ${frame.payload.size} bytes")
        }
    }

    /** Sends one encoded video access unit to the head unit. */
    suspend fun sendVideo(accessUnit: ByteArray, isKeyFrame: Boolean) {
        val flags = if (isKeyFrame) Frame.FLAG_KEY_FRAME else 0
        val result = transportManager.send(Channel.VIDEO, accessUnit, flags)
        if (result.isFailure) {
            // A dropped link fails every frame; log the first few and then stay quiet so the
            // diagnostics buffer is not filled with one repeating line.
            val count = videoFailures.incrementAndGet()
            if (count <= 3 || count % 100 == 0) {
                Diag.log.warn(TAG, "VIDEO send failed (#$count): ${result.exceptionOrNull()?.message}")
            }
        } else if (videoFailures.get() > 0) {
            videoFailures.set(0)
        }
    }

    suspend fun sendHello(buildId: String) {
        val payload = ControlMessage.encode(ControlMessage.localHello(buildId))
        transportManager.send(Channel.CONTROL, payload)
    }

    fun channelCounts(): Map<Channel, Long> =
        Channel.entries.filter { it != Channel.UNKNOWN }.associateWith { dispatcher.countFor(it) }

    fun unhandledFrames(): Long = dispatcher.unhandled.get()

    companion object {
        private const val TAG = "LinkSession"

        /** Must stay well under a typical 30-second idle timeout on the peer. */
        const val HEARTBEAT_INTERVAL_MS = 5_000L

        /** How long to wait for HELLO_ACK before treating a streaming peer as ready. */
        const val HANDSHAKE_FALLBACK_MS = 4_000L
    }
}
