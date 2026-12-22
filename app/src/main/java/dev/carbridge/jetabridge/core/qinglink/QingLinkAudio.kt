package dev.carbridge.jetabridge.core.qinglink

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import com.qinggan.qinglink.api.OnConnectListener
import com.qinggan.qinglink.api.OnInitListener
import com.qinggan.qinglink.api.md.AudioListener
import com.qinggan.qinglink.api.md.AudioManager
import dev.carbridge.jetabridge.core.diagnostics.Diag
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional mirror audio path: captures Android media playback and sends PCM through the
 * QingLink AudioManager (channel 6 / media). The working Jetta Link 0.7.3 uses the same
 * AudioManager for Android Auto audio; mirror audio is an extension and is best-effort.
 */
object QingLinkAudio {
    private const val TAG = "QingLinkAudio"
    private const val SAMPLE_RATE = 48_000
    private const val CHANNELS = 2

    private var manager: AudioManager? = null
    private var appContext: Context? = null
    @Volatile private var ready = false
    @Volatile private var connected = false
    @Volatile private var capturing = false
    @Volatile private var pendingProjection: MediaProjection? = null
    private var captureThread: Thread? = null
    @Volatile private var mediaInitAck = CountDownLatch(1)
    private val started = AtomicBoolean(false)

    private val listener = object : AudioListener {
        override fun onConnect(z: Boolean) {
            connected = z
            Diag.log.info(TAG, "AUDIO_CHANNEL connected=$z")
            if (z) maybeStart()
        }

        override fun onMediaInitDone() {
            mediaInitAck.countDown()
            Diag.log.info(TAG, "AUDIO_MEDIA_INIT_DONE")
        }

        override fun onStopMedia() {
            Diag.log.info(TAG, "AUDIO_STOP_MEDIA")
        }

        override fun onResumeMedia() {
            Diag.log.info(TAG, "AUDIO_RESUME_MEDIA")
        }

        override fun onNaviTTSInitDone() = Unit
        override fun onNotificationInitDone() = Unit
        override fun onVRTTSInitDone() = Unit
        override fun onExtraInitDone(i: Int) = Unit
        override fun onStopExtra(i: Int) = Unit
        override fun onStopNaviTTS() = Unit
        override fun onStopNotification() = Unit
        override fun onStopVRTTS() = Unit
    }

    fun attach(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        runCatching {
            val m = AudioManager.getInstance(
                app,
                OnInitListener { z ->
                    ready = z
                    Diag.log.info(TAG, "AUDIO_MANAGER ready=$z")
                    if (z) maybeStart()
                },
                OnConnectListener { z ->
                    connected = z
                    Diag.log.info(TAG, "AUDIO_MANAGER connect=$z")
                    if (z) maybeStart()
                },
            )
            manager = m
            val registered = m.registerListener(listener)
            Diag.log.info(TAG, "AUDIO_LISTENER registered=$registered")
        }.onFailure { t ->
            Diag.log.warn(TAG, "AUDIO_INIT_FAILED ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun startCapture(projection: MediaProjection) {
        pendingProjection = projection
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Diag.log.warn(TAG, "AUDIO_UNAVAILABLE api=${Build.VERSION.SDK_INT}")
            return
        }
        maybeStart()
    }

    fun stopCapture() {
        pendingProjection = null
        capturing = false
        val managerCopy = manager
        runCatching { captureThread?.interrupt() }
        captureThread = null
        if (managerCopy != null) runCatching { managerCopy.sendMediaPause() }
    }

    private fun maybeStart() {
        if (!ready || !connected) return
        val projection = pendingProjection ?: return
        if (captureThread?.isAlive == true) return
        val app = appContext ?: return
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Diag.log.warn(TAG, "AUDIO_PERMISSION_MISSING RECORD_AUDIO")
            return
        }
        val m = manager ?: return

        val thread = Thread({
            var record: AudioRecord? = null
            try {
                // sendMediaInit is async; wait for onMediaInitDone after issuing it.
                mediaInitAck = CountDownLatch(1)
                if (!m.sendMediaInit(SAMPLE_RATE, CHANNELS, 16)) {
                    Diag.log.warn(TAG, "AUDIO_SEND INIT rejected")
                }
                val acknowledged = mediaInitAck.await(2, TimeUnit.SECONDS)
                Diag.log.info(TAG, "AUDIO_INIT_ACK acknowledged=$acknowledged")
                if (!m.sendMediaPlay()) {
                    Diag.log.warn(TAG, "AUDIO_SEND PLAY rejected")
                }

                val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .build()
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val minBuffer = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                val bufferSize = maxOf(minBuffer * 2, 8192)
                record = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Diag.log.warn(TAG, "AUDIO_RECORD_STATE state=${record.state}")
                    return@Thread
                }
                capturing = true
                record.startRecording()
                Diag.log.info(
                    TAG,
                    "AUDIO_CAPTURE_START sampleRate=$SAMPLE_RATE channels=$CHANNELS encoding=pcm16",
                )
                val buffer = ByteArray(maxOf(4096, minBuffer))
                var frames = 0L
                var lastLog = System.currentTimeMillis()
                var lastSendFailed = false
                while (capturing) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val ok = m.sendMediaPcm(buffer, 0, read)
                        frames += read
                        if (!ok && !lastSendFailed) {
                            Diag.log.warn(TAG, "AUDIO_SEND ok=false")
                        }
                        lastSendFailed = !ok
                        val now = System.currentTimeMillis()
                        if (now - lastLog >= 1_000L) {
                            Diag.log.info(TAG, "AUDIO_FRAME bytes_per_sec=$frames send_ok=${!lastSendFailed}")
                            frames = 0
                            lastLog = now
                        }
                    } else if (read < 0) {
                        Diag.log.warn(TAG, "AUDIO_READ_ERROR code=$read")
                        break
                    }
                }
            } catch (t: Throwable) {
                Diag.log.error(TAG, "AUDIO_ERROR ${t.javaClass.simpleName}: ${t.message}")
                if (t !is InterruptedException) {
                    t.stackTraceToString().lineSequence().take(20).forEach { line ->
                        Diag.log.error(TAG, "  $line")
                    }
                }
            } finally {
                capturing = false
                runCatching { record?.stop() }
                runCatching { record?.release() }
                Diag.log.info(TAG, "AUDIO_CAPTURE_STOP")
            }
        }, "qinglink-audio-capture").apply { isDaemon = true }
        captureThread = thread
        thread.start()
    }
}
