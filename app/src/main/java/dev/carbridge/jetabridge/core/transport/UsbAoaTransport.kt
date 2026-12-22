package dev.carbridge.jetabridge.core.transport

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * USB accessory (AOA) transport.
 *
 * The head unit enumerates as a USB *accessory*, so the phone is the device host in
 * Android's terms: `UsbManager.openAccessory` hands back one duplex pipe. Read and write
 * therefore share the same file descriptor and must not be interleaved on two threads
 * without locking, which is why writes are serialised behind [writeLock].
 */
class UsbAoaTransport(
    private val context: Context,
    private val accessoryProvider: () -> UsbAccessory?,
) : Transport {

    override val id: String = "usb-aoa"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<TransportState>(TransportState.Idle)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<Frame>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val incoming: Flow<Frame> = _incoming.asSharedFlow()

    private val writeLock = Any()
    private var descriptor: ParcelFileDescriptor? = null
    private var output: FileOutputStream? = null
    private var readJob: kotlinx.coroutines.Job? = null
    private val writeGuard = WriteGuard("usb")

    override suspend fun open(): Result<Unit> = withContext(Dispatchers.IO) {
        _state.value = TransportState.Opening
        val accessory = accessoryProvider()
            ?: return@withContext Result.failure(IOException("No USB accessory attached"))

        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!manager.hasPermission(accessory)) {
            return@withContext Result.failure(IOException("USB accessory permission not granted"))
        }

        try {
            val pfd = manager.openAccessory(accessory)
                ?: return@withContext Result.failure(IOException("openAccessory returned null"))
            descriptor = pfd
            output = FileOutputStream(pfd.fileDescriptor)
            _state.value = TransportState.Handshaking
            startReader(FileInputStream(pfd.fileDescriptor))
            Result.success(Unit)
        } catch (error: Exception) {
            _state.value = TransportState.Failed(error.message ?: "USB open failed")
            Result.failure(error)
        }
    }

    private fun startReader(input: FileInputStream) {
        readJob = scope.launch {
            try {
                while (true) {
                    val frame = FrameCodec.readFrame(input)
                    _incoming.emit(frame)
                }
            } catch (error: Exception) {
                // A closed descriptor on purpose is not a failure worth surfacing as Failed.
                if (_state.value !is TransportState.Closing) {
                    _state.value = TransportState.Degraded(1, error.message ?: "USB read ended")
                }
            }
        }
    }

    override suspend fun send(frame: Frame): Result<Unit> = withContext(Dispatchers.IO) {
        val stream = output ?: return@withContext Result.failure(IOException("Transport is not open"))
        // The accessory pipe blocks when the head unit stops draining it. Bound the wait and
        // let the manager tear the link down rather than freezing every caller.
        val result = writeGuard.write {
            synchronized(writeLock) {
                FrameCodec.writeFrame(stream, frame)
            }
        }
        if (result.isFailure && writeGuard.stalled) {
            _state.value = TransportState.Degraded(1, "USB write stalled")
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
        runCatching { descriptor?.close() }
        descriptor = null
        _state.value = TransportState.Idle
        scope.cancel()
    }

    companion object {
        const val ACTION_USB_PERMISSION: String = "dev.carbridge.jetabridge.USB_PERMISSION"

        fun permissionIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
