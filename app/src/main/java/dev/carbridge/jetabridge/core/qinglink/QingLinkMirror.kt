package dev.carbridge.jetabridge.core.qinglink

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import com.qinggan.qinglink.api.CastEvent
import com.qinggan.qinglink.api.md.CastListener
import com.qinggan.qinglink.api.md.CastManager
import com.qinggan.qinglink.api.md.TouchStreamListener
import com.qinggan.qinglink.api.md.TouchStreamManager
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.audio.AudioRouteMute
import dev.carbridge.jetabridge.core.audio.BluetoothAudioRoute
import dev.carbridge.jetabridge.core.sandbox.SandboxIsolation
import dev.carbridge.jetabridge.core.sandbox.SandboxStore
import dev.carbridge.jetabridge.core.link.TouchEvent
import dev.carbridge.jetabridge.core.mirror.MirrorTouchService
import kotlin.math.min

/**
 * Runs the QingLink video and touch channels after the link handshake has completed.
 *
 * Video path: the SDK's CastManager gives us a Surface (the head unit's decoder)
 * and reads the encoder configuration from the head unit. A MediaProjection
 * VirtualDisplay mirrors the phone screen straight into that Surface, so the SDK
 * does the H.264 encoding/transport and no local MediaCodec is needed.
 *
 * Touch path: the head unit sends MotionEvents through TouchStreamManager. We
 * convert them into the same normalised TouchEvents the app already uses for its
 * own protocol and hand them to the accessibility service.
 */
object QingLinkMirror {
    private const val TAG = "QingLinkMirror"
    private const val STREAM_ID = 0
    private const val DEFAULT_WIDTH = 1280
    private const val DEFAULT_HEIGHT = 720

    private val main = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var castManager: CastManager? = null
    private var touchManager: TouchStreamManager? = null
    private var statusSink: ((String) -> Unit)? = null

    // Never pass audio-only consent to createVirtualDisplay, even if isolation is lost.
    private var audioProjection: MediaProjection? = null
    val carAudioRequested: Boolean get() = audioProjection != null
    val activeCarDisplay: Int
        get() = if (mirroring && isolatedDisplayOwned && QingLinkClient.connected) SandboxIsolation.displayId else -1

    fun attachCarAudio(token: MediaProjection, display: Int) {
        if (display < 0 || display != activeCarDisplay) {
            runCatching { token.stop() }
            return
        }
        stopCarAudio()
        audioProjection = token
        runCatching {
            token.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (audioProjection !== token) return
                    audioProjection = null
                    QingLinkAudio.stopCapture()
                    trace("CAR_AUDIO_REVOKED display=$display")
                }
            }, main)
            QingLinkAudio.startCapture(token)
            trace("CAR_AUDIO_REQUEST display=$display")
            main.postDelayed({
                if (audioProjection === token && !QingLinkAudio.capturing) {
                    trace("CAR_AUDIO_START_TIMEOUT")
                    onCarAudioEnded(token)
                }
            }, 12_000L)
        }.onFailure {
            stopCarAudio()
            trace("CAR_AUDIO_ERROR type=${it.javaClass.simpleName}")
        }
    }

    internal fun onCarAudioEnded(token: MediaProjection) {
        if (audioProjection !== token) return
        stopCarAudio()
        status("Захват PCM остановлен. Проверьте подключение и разрешения.")
    }

    fun stopCarAudio() {
        val token = audioProjection ?: return
        audioProjection = null
        QingLinkAudio.stopCapture()
        runCatching { token.stop() }
    }

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    /** True when [virtualDisplay] is our own SandboxIsolation display, not a MediaProjection one. */
    @Volatile private var isolatedDisplayOwned = false
    private var castSurface: Surface? = null
    private var castStarted = false
    private var sawEncoderInit = false
    private var sawCastInit = false
    private var sawCastStart = false
    private var castRequestedByHu = false

    /** Diagnostic mode: draw directly to the SDK surface instead of creating a VirtualDisplay. */
    @Volatile var simpleSurfaceTest: Boolean = false

    @Volatile private var simpleSurfaceStop = false
    private var simpleSurfaceThread: Thread? = null

    @Volatile private var videoWidth = DEFAULT_WIDTH
    @Volatile private var videoHeight = DEFAULT_HEIGHT

    // Isolation-mode single-finger tracking for injection into the virtual display.
    private var isoDown = false
    private var isoMoved = false
    private var isoDownAt = 0L
    private var isoDownX = 0f
    private var isoDownY = 0f
    private var isoLastX = 0f
    private var isoLastY = 0f

    @Volatile var mirroring: Boolean = false
        private set

    private val touchDownAt = HashMap<Int, Long>()
    private var touchWarned = false

    private fun cameraEvent(event: String) {
        trace("CAMERA_CONTEXT event=$event ${dev.carbridge.jetabridge.core.diagnostics.processSample()}")
    }

    private fun trace(text: String) {
        Log.i(TAG, text)
        Diag.log.info(TAG, text)
    }

    private fun traceError(step: String, error: Throwable) {
        Log.e(TAG, step, error)
        Diag.log.error(TAG, "$step: ${error.javaClass.name}: ${error.message}")
        error.stackTraceToString().lineSequence().take(25).forEach { line ->
            Diag.log.error(TAG, "  $line")
        }
    }

    private val castListener = object : CastListener {
        override fun OnCastEvent(streamId: Int, event: CastEvent?, arg2: Int, arg3: Int) {
            val name = event?.name ?: "null"
            trace("CAST_EVENT stream=$streamId event=$name arg2=$arg2 arg3=$arg3")
            if (streamId != STREAM_ID) return
            status("Событие видео QingLink: $name ($arg2, $arg3)")
            when (event) {
                CastEvent.CAST_EVENT_REQUEST_CAST_START -> {
                    castRequestedByHu = true
                    if (projection == null && !simpleSurfaceTest && !isolationCastAvailable()) {
                        status("Магнитола запросила видео. Нажмите «Начать трансляцию QingLink».")
                    } else if (sawCastInit) {
                        startCastIfNeeded()
                    }
                }
                CastEvent.CAST_EVENT_HU_DEVICE_CHANGED -> {
                    status("Магнитола изменила параметры видео")
                }
                CastEvent.CAST_EVENT_MEDIACODEC_START_FAIL,
                CastEvent.CAST_EVENT_MEDIACODEC_ABORT_ERROR,
                CastEvent.CAST_EVENT_CREATE_VIRTUALDISPLAY_FAIL -> {
                    status("Ошибка видео QingLink: $name")
                }
                else -> Unit
            }
        }

        override fun onCastInit(surface: Surface?, streamId: Int) {
            trace("CAST_INIT stream=$streamId surface=${surface != null} valid=${surface?.isValid}")
            if (streamId != STREAM_ID) return
            sawCastInit = true
            if (surface != null && surface.isValid) {
                castSurface = surface
                readVideoConfiguration()
            }
            // Match 0.7.3: onCastInit only remembers the surface. If the HU already sent
            // REQUEST_CAST_START, this is the point where startCast(0) is issued; the
            // VirtualDisplay is still created only after onCastStart.
            if (castRequestedByHu) startCastIfNeeded()
            if (sawCastStart) attachVirtualDisplayIfReady()
            status("SDK передал поверхность видео (surface=${surface != null})")
        }

    override fun onCastPause(streamId: Int, reason: String?) {
        val pm = appContext?.getSystemService(PowerManager::class.java)
        val interactive = pm?.isInteractive
        val screenOn = runCatching { pm?.isScreenOn }.getOrNull()
        val powerSave = pm?.isPowerSaveMode
        trace("CAST_PAUSE stream=$streamId reason=${reason ?: "null"} interactive=$interactive screenOn=$screenOn powerSave=$powerSave")
        cameraEvent("VIDEO_PAUSE reason=${reason ?: "null"} interactive=$interactive possibleCameraOrHuSwitch=true")
            if (streamId != STREAM_ID) return
            // Match 0.7.3: pause only suspends the stream. Keep the isolated display and the
            // surface alive; keep castRequestedByHu/sawCastInit so resume does not depend on
            // the head unit resending every event.
            castStarted = false
            sawCastStart = false
            trace("CAST_FLAGS_RESET reason=cast-pause mirroring=$mirroring isolated=$isolatedDisplayOwned")
            status("Видео QingLink на паузе: ${reason ?: "без причины"}")
        }

    override fun onCastStart(streamId: Int) {
        cameraEvent("VIDEO_START stream=$streamId")
            trace("CAST_START stream=$streamId")
            if (streamId != STREAM_ID) return
            sawCastStart = true
            status("Видео QingLink запущено магнитолой")
            readVideoConfiguration()
            val fromSdk = runCatching { castManager?.getSurfaceWithStreamID(STREAM_ID) }.getOrNull()
            if (fromSdk != null && fromSdk.isValid) {
                castSurface = fromSdk
                trace("CAST_SURFACE_FROM_SDK valid=true")
            } else {
                trace("CAST_SURFACE_FROM_SDK valid=false fallback=${castSurface != null}")
            }
            attachVirtualDisplayIfReady()
            // Do NOT call startCastIfNeeded() here: onCastStart is the SDK's answer to
            // startCast(0), so calling startCast from this callback would deadlock.
        }

    override fun onCastStop(streamId: Int) {
        trace("CAST_STOP stream=$streamId mirroring=$mirroring isolated=$isolatedDisplayOwned")
        cameraEvent("VIDEO_STOP stream=$streamId interactive=${appContext?.getSystemService(PowerManager::class.java)?.isInteractive}")
            if (streamId != STREAM_ID) return
            val keepIsolated = isolatedDisplayOwned && SandboxIsolation.isActive()
            if (keepIsolated) {
                // The head unit can stop/restart the cast when the phone screen turns on or the
                // user opens the app. The isolated display is ours (not MediaProjection's), so
                // keep it and all sandbox apps alive and only detach the old HU surface. A new
                // surface arrives via onCastInit and is reattached by attachVirtualDisplayIfReady().
                runCatching { virtualDisplay?.setSurface(null) }
                    .onFailure { traceError("CAST_STOP_DETACH_SURFACE", it) }
                trace(
                    "CAST_STOP_KEEP_ISOLATED displayId=${SandboxIsolation.displayId} " +
                        "virtualDisplay=${virtualDisplay != null} mirroring=$mirroring",
                )
                status("Магнитола остановила видео; экран песочницы остаётся на ГУ")
            } else {
                releaseVirtualDisplay()
                status("Магнитола остановила видео QingLink")
            }
            castSurface = null
            castStarted = false
            sawEncoderInit = false
            sawCastInit = false
            sawCastStart = false
            castRequestedByHu = false
            trace("CAST_FLAGS_RESET reason=cast-stop")
        }

        override fun onEncoderInit(streamId: Int, width: Int, height: Int, extra: String?) {
            trace("ENCODER_INIT stream=$streamId width=$width height=$height extra=${extra ?: "null"}")
            if (streamId != STREAM_ID) return
            if (width in 16..8192 && height in 16..8192) {
                sawEncoderInit = true
                videoWidth = width
                videoHeight = height
                status("Видео согласовано: ${width}x${height}")
                resizeVirtualDisplayIfNeeded()
            }
        }
    }

    private val touchListener = object : TouchStreamListener {
        override fun onTouchEvent(motionEvent: MotionEvent?) {
            val event = motionEvent ?: return
            val copy = MotionEvent.obtain(event)
            main.post {
                try {
                    handleTouch(copy)
                } finally {
                    copy.recycle()
                }
            }
        }
    }

    /** Binds the SDK managers once, during SDK initialisation. */
    fun attach(
        context: Context,
        cast: CastManager,
        touch: TouchStreamManager,
        status: (String) -> Unit,
    ) {
        appContext = context.applicationContext
        castManager = cast
        touchManager = touch
        statusSink = status
        val castRegistration = runCatching { cast.registerListener(STREAM_ID, castListener) }
        castRegistration
            .onSuccess { trace("CAST_LISTENER_REGISTERED result=$it") }
            .onFailure { traceError("CAST_LISTENER_REGISTER", it) }
        if (castRegistration.getOrDefault(false)) {
            Diag.log.info(TAG, "Cast listener registered")
        } else {
            Diag.log.warn(TAG, "Cast listener was not registered")
        }
        val touchRegistration = runCatching { touch.registerListener(touchListener) }
        touchRegistration
            .onSuccess { trace("TOUCH_LISTENER_REGISTERED result=$it") }
            .onFailure { traceError("TOUCH_LISTENER_REGISTER", it) }
        if (touchRegistration.getOrDefault(false)) {
            Diag.log.info(TAG, "Touch stream listener registered")
        } else {
            Diag.log.warn(TAG, "Touch stream listener was not registered")
        }
    }

    /** Called after the user allowed screen capture. Starts the cast request and waits for the surface. */
    fun attachProjection(context: Context, mediaProjection: MediaProjection) {
        appContext = context.applicationContext
        // Drop any previous projection first.
        releaseProjection(stopSystemProjection = true)
        projection = mediaProjection
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                main.post {
                    if (projection === mediaProjection) {
                        val interactive = appContext
                            ?.getSystemService(PowerManager::class.java)
                            ?.isInteractive
                        // Do not depend on the transient `mirroring` flag here: if our own
                        // isolated display is alive it must survive projection loss (screen
                        // off/on, lock/unlock, app switch).
                        val keepIsolatedDisplay = isolatedDisplayOwned && SandboxIsolation.isActive()
                        trace(
                            "PROJECTION_STOPPED_BY_SYSTEM interactive=$interactive " +
                                "keepIsolatedDisplay=$keepIsolatedDisplay mirroring=$mirroring",
                        )
                        QingLinkAudio.stopCapture()
                        appContext?.let { AudioRouteMute.restore(it) }
                        projection = null
                        projectionCallback = null
                        if (keepIsolatedDisplay) {
                            // The isolated display is our own VirtualDisplay on the head-unit
                            // surface; it does not depend on MediaProjection. Losing the
                            // projection (screen turned off/on/locked) only stops audio capture.
                            if (virtualDisplay != null) mirroring = true
                            trace(
                                "PROJECTION_LOST_KEEP_ISOLATED_DISPLAY displayId=${SandboxIsolation.displayId} " +
                                    "castStarted=$castStarted mirroring=$mirroring",
                            )
                            status("Звук остановлен; видео песочницы на ГУ продолжает работать")
                        } else {
                            status("Захват экрана остановлен системой")
                            releaseVirtualDisplay()
                            mirroring = false
                            castStarted = false
                            sawCastStart = false
                            sawCastInit = false
                            sawEncoderInit = false
                            castRequestedByHu = false
                            trace("CAST_FLAGS_RESET reason=projection-stopped")
                        }
                    }
                }
            }
        }
        projectionCallback = callback
        runCatching { mediaProjection.registerCallback(callback, main) }
            .onFailure { traceError("PROJECTION_REGISTER_CALLBACK", it) }
        // 1.22.1: ALL sound goes through Bluetooth, never PCM and never muted phone.
        val btRoute = BluetoothAudioRoute.routeAllToBluetooth(context)
        trace("AUDIO_ROUTE_POLICY target=bluetooth legacy=true pcmCapture=false btConnected=$btRoute")
        // Do NOT reset the HU event flags here. On the real head unit ENCODER_INIT,
        // onCastInit and REQUEST_CAST_START arrive immediately after QingLink connects,
        // while the user is still looking at the screen-capture consent dialog. Resetting
        // them on projection attach loses the request and the cast never starts.
        trace(
            "PROJECTION_ATTACHED connected=${QingLinkClient.connected} castManager=${castManager != null} " +
                "sawCastInit=$sawCastInit requested=$castRequestedByHu sawEncoderInit=$sawEncoderInit",
        )
        status("Разрешение на захват экрана получено. Запускаю трансляцию QingLink…")
        // Real head unit (Wi-Fi Direct) uses the SDK's own sequence:
        // onCastInit + REQUEST_CAST_START -> startCast(0) -> onCastStart.
        // The events may have already arrived before projection was attached, so start
        // immediately if both are present. Otherwise wait for the remaining event.
        // The PC emulator does not send those HU events, so only there we keep a
        // TCP-only fallback that prepares the local cast object.
        if (castRequestedByHu && sawCastInit) {
            trace("PROJECTION_ATTACH_START_CAST reason=hu-events-already-received")
            startCastIfNeeded()
        } else if (!QingLinkClient.wifiDirectActive) {
            main.postDelayed({ tcpFallbackStart() }, 1_500L)
        } else {
            scheduleHuWaitLog()
        }
    }

    /**
     * 1.19.0 car-UI path: start/continue the QingLink cast WITHOUT MediaProjection.
     *
     * In isolation mode the video is rendered by our own VirtualDisplay created directly by
     * DisplayManager, so no screen capture consent is needed. Audio is NOT captured via
     * AudioPlaybackCapture in this mode: the phone keeps its normal media route (Bluetooth
     * A2DP to the head unit, or the phone speaker). We therefore neither call
     * AudioRouteMute.mute() nor start QingLinkAudio capture here.
     */
    fun attachIsolated(context: Context) {
        appContext = context.applicationContext
        trace("PROJECTION_ATTACH_SKIPPED reason=no-capture")
        trace("CAR_UI_MODE active=true noProjection=true")
        runCatching { appContext?.let { BluetoothAudioRoute.routeAllToBluetooth(it) } }
            .onFailure { trace("AUDIO_ROUTE_BT_ERROR ${it.javaClass.simpleName}: ${it.message}") }
        // If a legacy projection was active, stop it (also restores any muted media route).
        releaseProjection(stopSystemProjection = true)
        status("Car-UI: экран без захвата. Звук идёт через Bluetooth магнитолы или динамик телефона.")
        attachVirtualDisplayIfReady()
        if (castRequestedByHu && sawCastInit) {
            trace("ISOLATED_ATTACH_START_CAST reason=hu-events-already-received")
            startCastIfNeeded()
        } else if (!QingLinkClient.wifiDirectActive) {
            main.postDelayed({ tcpFallbackStart() }, 1_500L)
        } else {
            scheduleHuWaitLog()
        }
    }

    private fun scheduleHuWaitLog() {
        main.postDelayed({
            if (!castRequestedByHu && !castStarted) {
                trace("CAST_START_WAIT reason=REQUEST_CAST_START-not-yet waitedMs=5000")
            }
        }, 5_000L)
        main.postDelayed({
            if (!castRequestedByHu && !castStarted) {
                trace("CAST_START_WAIT reason=REQUEST_CAST_START-not-yet waitedMs=15000")
            }
        }, 15_000L)
    }

    private fun startCastIfNeeded() {
        if (castStarted) return
        if (!castRequestedByHu) {
            trace("CAST_START_WAIT reason=REQUEST_CAST_START-not-yet")
            return
        }
        val cast = castManager ?: run {
            status("CastManager ещё не готов")
            trace("CAST_START_SKIPPED reason=castManager-null")
            return
        }
        if (projection == null && !simpleSurfaceTest && !isolationCastAvailable()) {
            trace("CAST_START_SKIPPED reason=projection-null-isolation-unavailable")
            return
        }
        castStarted = true
        trace(
            "CAST_START_BEFORE stream=$STREAM_ID projection=${projection != null} " +
                "isolated=$isolatedDisplayOwned connected=${QingLinkClient.connected} " +
                "sawCastInit=$sawCastInit sawEncoderInit=$sawEncoderInit",
        )
        val attempt = runCatching { cast.startCast(STREAM_ID) }
        attempt
            .onSuccess { trace("CAST_START_RESULT startCast($STREAM_ID)=$it") }
            .onFailure { traceError("CAST_START_EXCEPTION", it) }
        trace("CAST_START_NOTE false is the normal CastStub return; waiting for onCastStart")
        status("Отправил запрос видео QingLink. Жду запуска видео магнитолой…")
    }

    /** TCP-only fallback for the PC emulator, which sends no HU cast events. */
    private fun tcpFallbackStart() {
        if (mirroring || castStarted) return
        if (projection == null && !simpleSurfaceTest && !isolationCastAvailable()) return
        if (QingLinkClient.wifiDirectActive) return
        castRequestedByHu = true
        if (sawCastInit) {
            startCastIfNeeded()
            return
        }
        val cast = castManager ?: return
        trace("TCP_CAST_INIT_BEGIN stream=$STREAM_ID")
        val attempt = runCatching { cast.init(STREAM_ID, 0, null) }
        attempt
            .onSuccess { trace("TCP_CAST_INIT cast.init($STREAM_ID,0,null)=$it") }
            .onFailure { traceError("TCP_CAST_INIT_EXCEPTION", it) }
        main.postDelayed({ startCastIfNeeded() }, 250L)
    }

    private fun readVideoConfiguration() {
        val cfgResult = runCatching { castManager?.getVideoConfiguration(STREAM_ID) }
        cfgResult.onFailure { traceError("READ_VIDEO_CONFIGURATION", it) }
        val cfg = cfgResult.getOrNull()
        if (cfg != null && cfg.size >= 2 && cfg[0] in 16..8192 && cfg[1] in 16..8192) {
            videoWidth = cfg[0]
            videoHeight = cfg[1]
        }
        trace("VIDEO_CONFIGURATION values=${cfg?.joinToString(",") ?: "null"}")
    }

    private fun isolationDensityFor(height: Int): Int =
        (160 * height / 480).coerceIn(160, 480)

    /**
     * True when the cast can run on our own isolated VirtualDisplay. That display is created by
     * DisplayManager and fed straight to the head-unit surface, so it does not need
     * MediaProjection at all (MediaProjection is only used for optional audio capture in this
     * mode). Keeping this independent of the projection is what lets the video survive a
     * projection revoke / screen on-off / lock cycle.
     */
    private fun isolationCastAvailable(): Boolean {
        if (isolatedDisplayOwned && SandboxIsolation.isActive()) return true
        val context = appContext ?: return false
        return runCatching {
            SandboxStore.isolation(context) && SandboxIsolation.isShizukuReady()
        }.getOrDefault(false)
    }

    private fun attachVirtualDisplayIfReady() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { attachVirtualDisplayIfReady() }
            return
        }
        val surface = castSurface
        val mediaProjection = projection
        if (surface == null || !surface.isValid) {
            trace(
                "CAPTURE_ATTACH_WAIT surface=${surface != null} valid=${surface?.isValid} " +
                    "projection=${mediaProjection != null}",
            )
            return
        }
        if (simpleSurfaceTest) {
            startSimpleSurface(surface)
            return
        }
        if (isolatedDisplayOwned && !SandboxIsolation.isActive()) {
            trace("CAPTURE_ISOLATED_DISPLAY_STALE")
            isolatedDisplayOwned = false
            virtualDisplay = null
        }
        val existing = virtualDisplay
        if (existing != null) {
            // The cast was restarted by the head unit (or recovered after projection loss):
            // reuse the isolated display and just attach the new HU surface.
            val attached = runCatching { existing.setSurface(surface) }
                .onFailure { traceError("CAPTURE_SET_SURFACE", it) }
                .isSuccess
            if (attached) mirroring = true
            trace(
                "CAPTURE_SURFACE_REATTACHED isolated=$isolatedDisplayOwned ok=$attached " +
                    "valid=${surface.isValid} mirroring=$mirroring",
            )
            return
        }
        val context = appContext
        val density = context?.resources?.displayMetrics?.densityDpi ?: 240
        val isolationEnabled = context != null && SandboxStore.isolation(context)
        val isolationUsable = isolationEnabled && isolationCastAvailable()
        if (mediaProjection == null && !isolationUsable) {
            trace(
                "CAPTURE_ATTACH_WAIT surface=true valid=true projection=false " +
                    "isolation=$isolationEnabled shizuku=${SandboxIsolation.isShizukuReady()}",
            )
            return
        }
        if (isolationEnabled) {
            if (isolationUsable && context != null) {
                trace("CAST_MODE=isolation")
                // Apps render natively on this display, so density must give a normal car-screen
                // logical size (~853x480dp for 1280x720), not the phone's 440dpi (which made the
                // UI huge and Yandex Navi mis-layout its landscape view).
                val isolationDensity = isolationDensityFor(videoHeight)
                val own = SandboxIsolation.createDisplay(
                    context,
                    surface,
                    videoWidth,
                    videoHeight,
                    isolationDensity,
                )
                if (own != null) {
                    virtualDisplay = own
                    isolatedDisplayOwned = true
                    mirroring = true
                    trace("CAPTURE_ATTACHED ${videoWidth}x${videoHeight} density=$isolationDensity mode=isolation")
                    status("Изоляция: панели приложений и док на ГУ (${videoWidth}x${videoHeight})")
                    // The old launcher Activity on the virtual display was removed: the dashboard
                    // uses freeform app windows plus the persistent bottom dock (CarDock).
                    return
                }
                trace("ISOLATION_FALLBACK reason=own-display-failed")
            } else {
                trace("ISOLATION_FALLBACK reason=shizuku-not-ready")
            }
        }
        if (mediaProjection == null) {
            trace(
                "CAPTURE_ATTACH_WAIT surface=true valid=true projection=false",
            )
            return
        }
        trace("CAST_MODE=projection")
        val display: VirtualDisplay? = try {
            mediaProjection.createVirtualDisplay(
                "Jetta-Qing-Mirror",
                videoWidth,
                videoHeight,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                main,
            )
        } catch (t: Throwable) {
            traceError("CAPTURE_CREATE_VIRTUAL_DISPLAY", t)
            null
        }
        if (display == null) {
            status("Не удалось создать виртуальный экран для трансляции")
            return
        }
        virtualDisplay = display
        isolatedDisplayOwned = false
        mirroring = true
        trace("CAPTURE_ATTACHED ${videoWidth}x${videoHeight} density=$density surface=$surface")
        status("Трансляция QingLink запущена (${videoWidth}x${videoHeight})")
    }

    private fun resizeVirtualDisplayIfNeeded() {
        val display = virtualDisplay ?: return
        val context = appContext ?: return
        val density = if (isolatedDisplayOwned) {
            isolationDensityFor(videoHeight)
        } else {
            context.resources.displayMetrics.densityDpi
        }
        runCatching { display.resize(videoWidth, videoHeight, density) }
            .onSuccess {
                if (isolatedDisplayOwned) {
                    SandboxIsolation.updateDisplayMetrics(videoWidth, videoHeight, density)
                }
                trace(
                    "CAPTURE_RESIZE width=$videoWidth height=$videoHeight density=$density " +
                        "isolated=$isolatedDisplayOwned",
                )
            }
            .onFailure { traceError("CAPTURE_RESIZE", it) }
    }

    private fun startSimpleSurface(surface: Surface) {
        if (simpleSurfaceThread?.isAlive == true) return
        if (!surface.isValid) {
            trace("SIMPLE_SURFACE_INVALID")
            return
        }
        simpleSurfaceStop = false
        mirroring = true
        trace("CAST_MODE=simple-surface")
        trace("CAPTURE_ATTACHED ${videoWidth}x${videoHeight} mode=simple-surface surface=$surface")
        status("Трансляция QingLink запущена (simple-surface ${videoWidth}x${videoHeight})")
        val thread = Thread({
            var frames = 0
            var lastLog = SystemClock.elapsedRealtime()
            try {
                while (!simpleSurfaceStop && surface.isValid) {
                    val canvas = surface.lockCanvas(null) ?: break
                    try {
                        drawSimpleFrame(canvas)
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                    frames++
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLog >= 1_000L) {
                        trace("SIMPLE_SURFACE_FRAME n=$frames")
                        frames = 0
                        lastLog = now
                    }
                    try {
                        Thread.sleep(66L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (t: Throwable) {
                traceError("SIMPLE_SURFACE_FRAME", t)
            } finally {
                trace("SIMPLE_SURFACE_STOPPED")
            }
        }, "jetta-simple-surface").apply { isDaemon = true }
        simpleSurfaceThread = thread
        thread.start()
    }

    private fun drawSimpleFrame(canvas: Canvas) {
        val w = canvas.width.coerceAtLeast(1)
        val h = canvas.height.coerceAtLeast(1)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(Color.rgb(20, 40, 90), Color.rgb(20, 140, 120), Color.rgb(200, 120, 30)),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        paint.shader = null
        paint.color = Color.WHITE
        paint.textSize = (min(w, h) / 7f).coerceAtLeast(24f)
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("JettaBridge TEST", w / 2f, h / 2f, paint)
        paint.textSize = (min(w, h) / 16f).coerceAtLeast(16f)
        canvas.drawText("${w}x${h}", w / 2f, h / 2f + paint.textSize * 1.5f, paint)
    }

    private fun stopSimpleSurface() {
        simpleSurfaceStop = true
        simpleSurfaceThread?.interrupt()
        simpleSurfaceThread = null
    }

    private fun releaseVirtualDisplay() {
        stopCarAudio()
        trace("CAPTURE_RELEASE mirroring=$mirroring isolated=$isolatedDisplayOwned")
        stopSimpleSurface()
        runCatching { virtualDisplay?.release() }
            .onFailure { traceError("CAPTURE_RELEASE", it) }
        virtualDisplay = null
        isolatedDisplayOwned = false
        mirroring = false
        SandboxIsolation.releaseExternal()
        isoDown = false
        isoMoved = false
    }

    private fun releaseProjection(stopSystemProjection: Boolean) {
        stopCarAudio()
        appContext?.let { AudioRouteMute.restore(it) }
        val p = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        if (p != null) {
            if (cb != null) runCatching { p.unregisterCallback(cb) }
            if (stopSystemProjection) runCatching { p.stop() }
        }
    }

    /** Called when the user stops the mirror or the QingLink session ends. */
    fun stopCasting() {
        status("Останавливаю трансляцию QingLink")
        castStarted = false
        castRequestedByHu = false
        sawCastStart = false
        sawCastInit = false
        sawEncoderInit = false
        runCatching { castManager?.stopCast(STREAM_ID) }
        releaseVirtualDisplay()
        castSurface = null
        releaseProjection(stopSystemProjection = true)
        Diag.log.info(TAG, "QingLink cast stopped")
    }

    /** Diagnostic mode: start without MediaProjection/VirtualDisplay and draw test frames. */
    fun beginSimpleSurfaceTest() {
        simpleSurfaceTest = true
        castStarted = false
        castRequestedByHu = false
        sawCastInit = false
        sawCastStart = false
        sawEncoderInit = false
        releaseVirtualDisplay()
        releaseProjection(stopSystemProjection = true)
        trace("CAST_MODE=simple-surface no-projection")
        status("Диагностика: простая заливка surface. Жду cast-события магнитолы…")
        scheduleHuWaitLog()
    }

    /** Called when the QingLink connection was closed by the head unit or user. */
    fun onConnectionLost() {
        castStarted = false
        castRequestedByHu = false
        sawCastStart = false
        sawCastInit = false
        sawEncoderInit = false
        releaseVirtualDisplay()
        castSurface = null
        releaseProjection(stopSystemProjection = true)
    }

    private fun handleTouch(event: MotionEvent) {
        if (!mirroring) return
        if (SandboxIsolation.isActive()) {
            handleIsolatedTouch(event)
            return
        }
        val screen = screenSize() ?: return
        val screenW = screen.x
        val screenH = screen.y
        if (screenW <= 0 || screenH <= 0) return
        val videoW = videoWidth
        val videoH = videoHeight
        if (videoW <= 0 || videoH <= 0) return

        val scale = min(videoW.toFloat() / screenW, videoH.toFloat() / screenH)
        if (scale <= 0f) return
        val offsetX = (videoW - screenW * scale) / 2f
        val offsetY = (videoH - screenH * scale) / 2f

        val now = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = if (event.actionMasked == MotionEvent.ACTION_DOWN) 0 else event.actionIndex
                val pointerId = event.getPointerId(index)
                touchDownAt[pointerId] = now
                sendTouch(pointerId, TouchEvent.Phase.DOWN, event.getX(index), event.getY(index), 0, offsetX, offsetY, scale, screenW, screenH)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val down = touchDownAt[id] ?: now
                    sendTouch(id, TouchEvent.Phase.MOVE, event.getX(i), event.getY(i), (now - down).toInt(), offsetX, offsetY, scale, screenW, screenH)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val index = if (event.actionMasked == MotionEvent.ACTION_UP) 0 else event.actionIndex
                val pointerId = event.getPointerId(index)
                val down = touchDownAt.remove(pointerId) ?: now
                sendTouch(pointerId, TouchEvent.Phase.UP, event.getX(index), event.getY(index), (now - down).toInt(), offsetX, offsetY, scale, screenW, screenH)
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until event.pointerCount) {
                    val pointerId = event.getPointerId(i)
                    touchDownAt.remove(pointerId)
                    sendTouch(pointerId, TouchEvent.Phase.CANCEL, event.getX(i), event.getY(i), 0, offsetX, offsetY, scale, screenW, screenH)
                }
            }
        }
    }

    /** Head-unit touches while the isolated VirtualDisplay is the video source. */
    private fun handleIsolatedTouch(event: MotionEvent) {
        val w = videoWidth.coerceAtLeast(1)
        val h = videoHeight.coerceAtLeast(1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isoDown = true
                isoMoved = false
                isoDownAt = SystemClock.uptimeMillis()
                isoDownX = event.x.coerceIn(0f, (w - 1).toFloat())
                isoDownY = event.y.coerceIn(0f, (h - 1).toFloat())
                isoLastX = isoDownX
                isoLastY = isoDownY
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isoDown) return
                val x = event.x.coerceIn(0f, (w - 1).toFloat())
                val y = event.y.coerceIn(0f, (h - 1).toFloat())
                isoLastX = x
                isoLastY = y
                if (kotlin.math.abs(x - isoDownX) > 14f || kotlin.math.abs(y - isoDownY) > 14f) {
                    isoMoved = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!isoDown) return
                isoDown = false
                val x = event.x.coerceIn(0f, (w - 1).toFloat())
                val y = event.y.coerceIn(0f, (h - 1).toFloat())
                val duration = (SystemClock.uptimeMillis() - isoDownAt).toInt()
                if (isoMoved) {
                    Diag.log.info(TAG, "QING_TOUCH_ISOLATED phase=SWIPE from=${isoDownX.toInt()},${isoDownY.toInt()} to=${x.toInt()},${y.toInt()} duration=$duration")
                    SandboxIsolation.injectSwipe(
                        isoDownX.toInt(), isoDownY.toInt(), x.toInt(), y.toInt(), duration,
                    )
                } else {
                    Diag.log.info(TAG, "QING_TOUCH_ISOLATED phase=TAP x=${x.toInt()} y=${y.toInt()} duration=$duration")
                    SandboxIsolation.injectTap(x.toInt(), y.toInt())
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                isoDown = false
                isoMoved = false
            }
        }
    }

    private fun sendTouch(
        pointerId: Int,
        phase: TouchEvent.Phase,
        videoX: Float,
        videoY: Float,
        durationMs: Int,
        offsetX: Float,
        offsetY: Float,
        scale: Float,
        screenW: Int,
        screenH: Int,
    ) {
        val px = (videoX - offsetX) / scale
        val py = (videoY - offsetY) / scale
        if (px < 0f || py < 0f || px >= screenW || py >= screenH) {
            Diag.log.debug(TAG, "Touch outside video: x=$videoX y=$videoY")
            return
        }
        val nx = (px / screenW).coerceIn(0f, 1f)
        val ny = (py / screenH).coerceIn(0f, 1f)
        val ok = MirrorTouchService.dispatch(
            TouchEvent(
                pointerId = pointerId,
                phase = phase,
                x = nx,
                y = ny,
                durationMs = durationMs.coerceAtLeast(0),
                gestureId = pointerId,
            ),
        )
        if (!ok && !touchWarned) {
            touchWarned = true
            status("Касания с магнитолы приходят, но служба спец. возможностей не включена — тач работать не будет")
        }
        if (phase == TouchEvent.Phase.DOWN || phase == TouchEvent.Phase.UP) {
            Diag.log.info(TAG, "QING_TOUCH p=$pointerId phase=${phase.name} video=$videoX,$videoY")
            Diag.log.info(TAG, "TOUCH_DISPATCH ok=$ok p=$pointerId phase=${phase.name}")
        }
    }

    private fun screenSize(): Point? {
        val context = appContext ?: return null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
        val point = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(point)
        return point
    }

    private fun status(text: String) {
        Diag.markStep("QingLinkMirror: $text")
        Log.i(TAG, text)
        Diag.log.info(TAG, text)
        statusSink?.invoke(text)
    }
}
