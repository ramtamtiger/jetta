package dev.carbridge.jetabridge.core.transport

import dev.carbridge.jetabridge.core.protocol.Frame
import dev.carbridge.jetabridge.core.protocol.FrameCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * TCP transport used after Wi-Fi pairing.
 *
 * The phone is the client: the head unit listens and advertises its address. Connect and
 * read have separate deadlines so a silent peer cannot hang the service forever.
 */
class WifiTransport(
    private val endpoint: Endpoint,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 30_000,
) : Transport {

    override val id: String = "wifi-tcp"

    data class Endpoint(val host: String, val port: Int) {
        override fun toString(): String = "$host:$port"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<TransportState>(TransportState.Idle)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<Frame>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val incoming: Flow<Frame> = _incoming.asSharedFlow()

    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var readJob: kotlinx.coroutines.Job? = null
    private val writeGuard = WriteGuard("wifi")

    override suspend fun open(): Result<Unit> = withContext(Dispatchers.IO) {
        _state.value = TransportState.Opening
        try {
            val created = Socket()
            withTimeout(connectTimeoutMs.toLong()) {
                created.tcpNoDelay = true
                created.connect(InetSocketAddress(endpoint.host, endpoint.port), connectTimeoutMs)
            }
            created.soTimeout = readTimeoutMs
            socket = created
            output = created.getOutputStream()

            val input: InputStream = created.getInputStream()
            readJob = scope.launch {
                try {
                    while (true) {
                        _incoming.emit(FrameCodec.readFrame(input))
                    }
                } catch (error: Exception) {
                    if (_state.value !is TransportState.Closing) {
                        _state.value = TransportState.Degraded(1, error.message ?: "TCP read ended")
                    }
                }
            }

            _state.value = TransportState.Handshaking
            Result.success(Unit)
        } catch (error: Exception) {
            _state.value = TransportState.Failed(error.message ?: "Wi-Fi connect failed")
            runCatching { socket?.close() }
            socket = null
            Result.failure(IOException("Could not connect to $endpoint", error))
        }
    }

    override suspend fun send(frame: Frame): Result<Unit> = withContext(Dispatchers.IO) {
        val stream = output ?: return@withContext Result.failure(IOException("Transport is not open"))
        // A TCP peer that stops reading blocks write() forever; fail the frame and let the
        // manager reconnect instead of hanging the sender.
        val result = writeGuard.write { FrameCodec.writeFrame(stream, frame) }
        if (result.isFailure && writeGuard.stalled) {
            _state.value = TransportState.Degraded(1, "TCP write stalled")
        }
        result
    }

    override fun markReady(peer: PeerInfo) {
        _state.value = TransportState.Ready(peer)
    }

    override fun markSilent() {
        _state.value = TransportState.Degraded(1, "No traffic from head unit")
    }

    override suspend fun close() {
        _state.value = TransportState.Closing
        readJob?.cancel()
        readJob = null
        writeGuard.shutdown()
        runCatching { output?.close() }
        output = null
        runCatching { socket?.close() }
        socket = null
        _state.value = TransportState.Idle
        scope.cancel()
    }
}
