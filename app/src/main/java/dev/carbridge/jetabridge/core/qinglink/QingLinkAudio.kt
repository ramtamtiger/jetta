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
    // 1.18.0: PCM channel recovery, adapted from Jetta Link 0.8.1 (AaAudioOutput /
    // MocoAudioOutput / MocoAaSound): re-init and re-play the media channel after a failed
    // send, drop stale capture, fade back in, and log spontaneous pauses up to 6 seconds.
    private const val MAX_RECOVERY_ATTEMPTS = 3
    private const val RECOVERY_WINDOW_MS = 30_000L
    private const val FADE_FRAMES = 24_000
    private const val SILENCE_PEAK = 24

    private var manager: AudioManager? = null
    private var appContext: Context? = null
    @Volatile private var ready = false
    @Volatile private var connected = false
    @Volatile var capturing = false
        private set
    @Volatile private var pendingProjection: MediaProjection? = null
    @Volatile private var captureThread: Thread? = null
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
            maybeStart()
        }.onFailure { t ->
            Diag.log.warn(TAG, "AUDIO_INIT_FAILED ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @Synchronized
    fun startCapture(projection: MediaProjection) {
        pendingProjection = projection
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Diag.log.warn(TAG, "AUDIO_UNAVAILABLE api=${Build.VERSION.SDK_INT}")
            return
        }
        maybeStart()
    }

    @Synchronized
    fun stopCapture() {
        pendingProjection = null
        capturing = false
        val managerCopy = manager
        runCatching { captureThread?.interrupt() }
        captureThread = null
        if (managerCopy != null) runCatching { managerCopy.sendMediaPause() }
    }

    @Synchronized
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
                val playing = startPcmChannel(
                    initAndAwait = {
                        if (Thread.currentThread() !== captureThread) throw InterruptedException()
                        mediaInitAck = CountDownLatch(1)
                        val accepted = m.sendMediaInit(SAMPLE_RATE, CHANNELS, 16)
                        val acknowledged = accepted && mediaInitAck.await(2, TimeUnit.SECONDS)
                        Diag.log.info(TAG, "AUDIO_INIT_ACK acknowledged=$acknowledged accepted=$accepted")
                        acknowledged
                    },
                    play = { Thread.currentThread() === captureThread && m.sendMediaPlay() },
                )
                if (!playing) {
                    Diag.log.warn(TAG, "AUDIO_SEND PLAY rejected")
                    return@Thread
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
                if (Thread.currentThread() !== captureThread) return@Thread
                record.startRecording()
                synchronized(this) {
                    if (Thread.currentThread() !== captureThread) return@Thread
                    capturing = true
                }
                Diag.log.info(
                    TAG,
                    "AUDIO_CAPTURE_START sampleRate=$SAMPLE_RATE channels=$CHANNELS encoding=pcm16",
                )
                val buffer = ByteArray(maxOf(4096, minBuffer))
                val discard = ByteArray(maxOf(4096, minBuffer))
                var frames = 0L
                var lastLog = System.currentTimeMillis()
                var lastSendFailed = false
                var recoveryAttempts = 0
                var recoveryWindowStart = 0L
                var nextRecoveryAt = 0L
                var rampFrames = 0
                var everAudio = false
                var silentSince = 0L
                var pause3Logged = false
                var pause6Logged = false
                var lastStaleLog = 0L
                while (capturing && Thread.currentThread() === captureThread) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val now = System.currentTimeMillis()

                        // Spontaneous-pause diagnostics (silence after real audio was flowing).
                        if (Thread.currentThread() !== captureThread) break
                        val peak = pcmPeak(buffer, read)
                        if (peak > SILENCE_PEAK) {
                            if (silentSince > 0L) {
                                val silentMs = now - silentSince
                                if (pause3Logged) {
                                    Diag.log.info(
                                        TAG,
                                        "AUDIO_SELF_PAUSE_END silentMs=$silentMs sendFailed=$lastSendFailed recoveryAttempts=$recoveryAttempts",
                                    )
                                }
                                silentSince = 0L
                                pause3Logged = false
                                pause6Logged = false
                            }
                            everAudio = true
                        } else if (everAudio) {
                            if (silentSince == 0L) silentSince = now
                            val silentMs = now - silentSince
                            if (!pause3Logged && silentMs >= 3_000L) {
                                pause3Logged = true
                                Diag.log.warn(
                                    TAG,
                                    "AUDIO_SELF_PAUSE silentMs=$silentMs sendFailed=$lastSendFailed recoveryAttempts=$recoveryAttempts",
                                )
                            }
                            if (!pause6Logged && silentMs >= 6_000L) {
                                pause6Logged = true
                                Diag.log.warn(
                                    TAG,
                                    "AUDIO_SELF_PAUSE_6S silentMs=$silentMs sendFailed=$lastSendFailed recoveryAttempts=$recoveryAttempts",
                                )
                            }
                        }

                        if (rampFrames > 0) {
                            rampFrames = pcmFade(buffer, read, rampFrames)
                        }
                        val sendStart = System.currentTimeMillis()
                        val ok = m.sendMediaPcm(buffer, 0, read)
                        val sendMs = System.currentTimeMillis() - sendStart
                        if (sendMs >= 120L) {
                            // A slow send means AudioRecord kept recording while the channel was
                            // congested. Discard that backlog: replaying it after the hiccup is
                            // the stale-audio effect fixed in Jetta Link 0.8.1.
                            val backlog = drainRecord(record, discard)
                            if (backlog > 0) {
                                val afterSend = System.currentTimeMillis()
                                if (afterSend - lastStaleLog >= 1_000L) {
                                    lastStaleLog = afterSend
                                    Diag.log.warn(
                                        TAG,
                                        "AUDIO_PCM_STALE_DROP bytes=$backlog sendMs=$sendMs sendOk=$ok",
                                    )
                                }
                            }
                        }
                        frames += read
                        if (ok) {
                            if (recoveryAttempts > 0) {
                                Diag.log.info(TAG, "AUDIO_PCM_RECOVERED attempts=$recoveryAttempts")
                                recoveryAttempts = 0
                                recoveryWindowStart = 0L
                            }
                            lastSendFailed = false
                        } else {
                            if (!lastSendFailed) Diag.log.warn(TAG, "AUDIO_SEND ok=false")
                            lastSendFailed = true
                            if (recoveryWindowStart == 0L || now - recoveryWindowStart > RECOVERY_WINDOW_MS) {
                                recoveryWindowStart = now
                                recoveryAttempts = 0
                                nextRecoveryAt = 0L
                            }
                            if (recoveryAttempts < MAX_RECOVERY_ATTEMPTS && now >= nextRecoveryAt) {
                                recoveryAttempts++
                                val delayMs = 1000L shl (recoveryAttempts - 1)
                                nextRecoveryAt = now + delayMs
                                Diag.log.warn(
                                    TAG,
                                    "AUDIO_PCM_RECOVERY attempt=$recoveryAttempts/$MAX_RECOVERY_ATTEMPTS " +
                                        "backoffMs=${if (recoveryAttempts < MAX_RECOVERY_ATTEMPTS) (1000L shl recoveryAttempts) else 0}",
                                )
                                recoveryWindowStart = if (recoveryWindowStart == 0L) now else recoveryWindowStart
                                mediaInitAck = CountDownLatch(1)
                                val initOk = m.sendMediaInit(SAMPLE_RATE, CHANNELS, 16)
                                val ack = mediaInitAck.await(2, TimeUnit.SECONDS)
                                val playOk = m.sendMediaPlay()
                                Diag.log.info(
                                    TAG,
                                    "AUDIO_PCM_RECOVERY_SENT attempt=$recoveryAttempts init=$initOk ack=$ack play=$playOk",
                                )
                                // Throw away the capture buffered during the failure/re-init:
                                // otherwise old fragments would be sent after the new Init/Play.
                                drainRecord(record, discard)
                                rampFrames = FADE_FRAMES
                            }
                        }
                        if (now - lastLog >= 1_000L) {
                            Diag.log.info(
                                TAG,
                                "AUDIO_FRAME bytes_per_sec=$frames send_ok=${!lastSendFailed} recoveryAttempts=$recoveryAttempts",
                            )
                            frames = 0
                            lastLog = now
                        }
                    } else if (read < 0) {
                        Diag.log.warn(TAG, "AUDIO_READ_ERROR code=$read")
                        break
                    }
                }
            } catch (t: Throwable) {
                if (Thread.currentThread() !== captureThread) return@Thread
                Diag.log.error(TAG, "AUDIO_ERROR ${t.javaClass.simpleName}: ${t.message}")
                if (t !is InterruptedException) {
                    t.stackTraceToString().lineSequence().take(20).forEach { line ->
                        Diag.log.error(TAG, "  $line")
                    }
                }
            } finally {
                synchronized(this) {
                    if (Thread.currentThread() === captureThread) {
                        capturing = false
                        pendingProjection = null
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            QingLinkMirror.onCarAudioEnded(projection)
                        }
                    }
                }
                runCatching { record?.stop() }
                runCatching { record?.release() }
                Diag.log.info(TAG, "AUDIO_CAPTURE_STOP")
            }
        }, "qinglink-audio-capture").apply { isDaemon = true }
        captureThread = thread
        thread.start()
    }

    /** Peak absolute 16-bit sample in the captured buffer. */
    private fun pcmPeak(buffer: ByteArray, bytes: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < bytes) {
            var sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            if (sample >= 0x8000) sample -= 0x10000
            val value = if (sample < 0) -sample else sample
            if (value > peak) peak = value
            i += 2
        }
        return peak
    }

    /** Linear fade-in for the first frames after a successful PCM channel recovery. */
    private fun pcmFade(buffer: ByteArray, bytes: Int, startRemaining: Int): Int {
        var remaining = startRemaining
        var i = 0
        while (i + 3 < bytes && remaining > 0) {
            val gain = 1f - remaining.toFloat() / FADE_FRAMES.toFloat()
            val left = ((buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)).toShort().toInt()
            val right = ((buffer[i + 2].toInt() and 0xFF) or (buffer[i + 3].toInt() shl 8)).toShort().toInt()
            val newLeft = (left * gain).toInt()
            val newRight = (right * gain).toInt()
            buffer[i] = (newLeft and 0xFF).toByte()
            buffer[i + 1] = ((newLeft shr 8) and 0xFF).toByte()
            buffer[i + 2] = (newRight and 0xFF).toByte()
            buffer[i + 3] = ((newRight shr 8) and 0xFF).toByte()
            remaining--
            i += 4
        }
        return remaining
    }

    /** Non-blocking disposal of audio captured while the channel was down. Returns bytes dropped. */
    private fun drainRecord(record: AudioRecord, sink: ByteArray): Int {
        var drained = 0
        runCatching {
            var guard = 0
            while (guard < 64) {
                val n = record.read(sink, 0, sink.size, AudioRecord.READ_NON_BLOCKING)
                if (n <= 0) break
                drained += n
                guard++
            }
        }.onFailure {
            Diag.log.warn(TAG, "AUDIO_PCM_DRAIN_FAILED ${it.javaClass.simpleName}: ${it.message}")
        }
        return drained
    }
}
