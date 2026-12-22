package dev.carbridge.jetabridge.core.mirror

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.view.Surface
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.protocol.Channel
import dev.carbridge.jetabridge.core.protocol.Frame
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures the phone screen and turns it into H.264 access units.
 *
 * The encoder writes into a [Surface], so no frame is ever copied through the CPU: the
 * virtual display renders straight into the codec input. Output buffers are drained on the
 * codec's own thread and handed to [onAccessUnit], which the link layer wraps in a VIDEO
 * frame.
 *
 * Lifecycle is strict: [start] needs a live [MediaProjection] obtained by the UI, and
 * [stop] must be called when the projection is revoked. Every exit path releases the codec,
 * the virtual display and the surface, because leaking a MediaCodec instance keeps a
 * hardware encoder busy until the process dies.
 */
class ScreenMirrorEngine(
    private val context: Context,
    private val config: MirrorConfig,
    private val onAccessUnit: (ByteArray, Boolean, Long) -> Unit,
    /**
     * Called when the OS revokes capture.
     *
     * The usual cause is the screen turning off or the user locking the phone: Android ends
     * MediaProjection and there is no way to keep mirroring without it. The link itself must
     * survive, so this is a separate signal rather than a disconnect.
     */
    private val onProjectionRevoked: () -> Unit = {},
) {
    data class MirrorConfig(
        val width: Int = 1280,
        val height: Int = 720,
        val bitrate: Int = 4_000_000,
        val frameRate: Int = 30,
        val keyFrameIntervalSeconds: Int = 2,
    )

    private val running = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var encoderThread: Thread? = null

    val isRunning: Boolean get() = running.get()

    fun start(mediaProjection: MediaProjection): Result<Unit> {
        if (!running.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("Mirror engine already running"))
        }

        return try {
            val format = MediaFormat.createVideoFormat(MIME_TYPE, config.width, config.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, config.keyFrameIntervalSeconds)
                // Without this the encoder reports SPS/PPS once in csd-0/csd-1 and then emits
                // bare slices. A receiver that never saw that out-of-band header cannot decode
                // a single frame, which is exactly the "video arrives but shows nothing" case.
                // Asking for the header in front of every sync frame makes the stream
                // self-contained and decodable from any key frame.
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }

            val encoder = MediaCodec.createEncoderByType(MIME_TYPE)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            codec = encoder
            surface = inputSurface
            projection = mediaProjection

            // The projection may be revoked at any time; stop cleanly instead of crashing.
            mediaProjection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Diag.log.warn(TAG, "MediaProjection revoked by the system (screen off or user stop)")
                        stop()
                        runCatching { onProjectionRevoked() }
                    }
                },
                null,
            )

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "JettaBridgeMirror",
                config.width,
                config.height,
                context.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                null,
            )

            startDrainLoop(encoder)
            Diag.log.info(TAG, "Mirror started ${config.width}x${config.height} @${config.bitrate}bps")
            Result.success(Unit)
        } catch (error: Exception) {
            Diag.log.error(TAG, "Mirror start failed: ${error.message}")
            running.set(false)
            releaseAll()
            Result.failure(error)
        }
    }

    private fun startDrainLoop(encoder: MediaCodec) {
        encoderThread = Thread({
            val info = MediaCodec.BufferInfo()
            try {
                while (running.get()) {
                    val index = encoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val format = encoder.outputFormat
                            Diag.log.info(TAG, "Encoder format: $format")
                            // Send the codec-specific header once, up front, as its own frame.
                            // KEY_PREPEND_HEADER_TO_SYNC_FRAMES makes later key frames
                            // self-contained, but the very first decoder setup still needs the
                            // SPS/PPS, and sending it explicitly costs two small frames.
                            val header = codecConfigOf(format)
                            if (header != null) {
                                Diag.log.info(TAG, "Sending codec config: ${header.size} bytes")
                                onAccessUnit(header, true, 0L)
                            }
                        }
                        index >= 0 -> {
                            val buffer: ByteBuffer? = encoder.getOutputBuffer(index)
                            if (buffer != null && info.size > 0) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                buffer.get(bytes)
                                val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                onAccessUnit(bytes, isKey, info.presentationTimeUs)
                            }
                            encoder.releaseOutputBuffer(index, false)
                        }
                    }
                }
            } catch (error: Exception) {
                if (running.get()) {
                    Diag.log.error(TAG, "Encoder drain failed: ${error.message}")
                }
            }
        }, "mirror-encoder").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        Diag.log.info(TAG, "Stopping mirror")
        // This is called from MediaProjection.Callback.onStop, which runs on the main thread.
        // Releasing a codec and joining the encoder thread there freezes the UI and every
        // main-thread coroutine — measured at 134 seconds on a real device. Teardown happens
        // on its own thread instead, and the caller returns immediately.
        Thread({ releaseAll() }, "mirror-teardown").apply {
            isDaemon = true
            start()
        }
    }

    private fun releaseAll() {
        // Interrupt the drain loop first: it blocks in dequeueOutputBuffer, and stopping the
        // codec underneath it throws there. A short join keeps teardown bounded.
        encoderThread?.interrupt()
        encoderThread?.join(ENCODER_JOIN_MS)
        encoderThread = null

        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { surface?.release() }
        surface = null

        runCatching { projection?.stop() }
        projection = null
        Diag.log.info(TAG, "Mirror released")
    }

    companion object {
        private const val TAG = "ScreenMirror"
        private const val MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val ENCODER_JOIN_MS = 500L

        /**
         * Concatenates csd-0 (SPS) and csd-1 (PPS) into one Annex-B buffer.
         *
         * The encoder hands these out as separate buffers, each already carrying a start code.
         * A decoder expects them in front of the first IDR, so they are joined into one
         * payload rather than sent as two unrelated frames.
         */
        fun codecConfigOf(format: MediaFormat): ByteArray? {
            val sps = format.getByteBuffer("csd-0") ?: return null
            val pps = format.getByteBuffer("csd-1")
            val out = java.io.ByteArrayOutputStream()
            runCatching {
                val spsBytes = ByteArray(sps.remaining())
                sps.get(spsBytes)
                out.write(spsBytes)
                if (pps != null) {
                    val ppsBytes = ByteArray(pps.remaining())
                    pps.get(ppsBytes)
                    out.write(ppsBytes)
                }
            }.onFailure { return null }
            val bytes = out.toByteArray()
            return if (bytes.isEmpty()) null else bytes
        }

        /** Wraps one encoded access unit in a VIDEO frame payload. */
        fun toFramePayload(bytes: ByteArray, isKey: Boolean): Frame {
            val flags = if (isKey) Frame.FLAG_KEY_FRAME else 0
            return Frame(channel = Channel.VIDEO, payload = bytes, flags = flags)
        }
    }
}
