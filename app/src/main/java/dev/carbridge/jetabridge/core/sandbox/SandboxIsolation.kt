package dev.carbridge.jetabridge.core.sandbox

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.mirror.MirrorTouchService
import dev.carbridge.jetabridge.ui.SandboxActivity
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Head-unit dashboard on our own virtual display.
 *
 * Layout (pixels of the virtual display, 1280x720 typical):
 *   - left 1/3: navigation app (freeform);
 *   - right 2/3: up to two other apps (freeform, stacked);
 *   - bottom dock (always-on-top application overlay, granted through Shizuku):
 *     scrollable icons of all sandbox apps plus compact music controls;
 *   - a music app that is actually playing is moved to a hidden VirtualDisplay when the
 *     user switches to another app, freeing its pane; the dock's media keys control it.
 *
 * All apps are started by the privileged shell (`am start --display ... --windowingMode 5`)
 * and positioned with `am task resize`, because Android rejects in-process launches onto a
 * virtual display from an app UID.
 */
object SandboxIsolation {
    private const val TAG = "SandboxIsolation"
    private const val AUDIO_DISPLAY_W = 540
    private const val AUDIO_DISPLAY_H = 960
    private const val AUDIO_DISPLAY_DENSITY = 240

    private val NAV_PACKAGES = setOf(
        "ru.yandex.yandexnavi",
        "ru.yandex.yandexmaps",
        "ru.doublegis.client",
        "com.google.android.apps.maps",
        "com.waze",
        "ru.navikey",
    )
    private val MUSIC_PACKAGES = setOf(
        "ru.yandex.music",
        "com.spotify.music",
        "com.google.android.apps.youtube.music",
        "com.soundcloud.android",
        "com.deezer.android.app",
        "com.aspiro.tidal",
        "com.apple.android.music",
        "ru.yandex.radio",
    )

    private data class TaskRef(
        val app: SandboxApp,
        val taskId: Int,
        val rootTaskId: Int,
        val fullscreen: Boolean = false,
    )

    private data class StackTask(
        val rootTaskId: Int,
        val taskId: Int,
        val displayId: Int,
        val component: String,
        val bounds: Rect? = null,
    )

    private const val WINDOWING_MODE_FREEFORM = 5
    private const val WINDOWING_MODE_MULTI_WINDOW = 6
    private const val RESIZE_MODE_FORCE_RESIZEABLE = 4

    @Volatile
    var displayId: Int = -1
        private set

    @Volatile
    var displayWidth: Int = 1280
        private set

    @Volatile
    var displayHeight: Int = 720
        private set

    @Volatile
    var displayDensity: Int = 240
        private set

    @Volatile
    private var sessionGen: Int = 0

    /** Windowing mode that produced working bounded panes in this session (5=freeform, 6=multi-window). */
    @Volatile
    private var preferredWindowMode: Int = 0
    private var paneModeProbed: Boolean = false
    private var paneFailureNotified: Boolean = false

    private var display: VirtualDisplay? = null
    private var hiddenDisplay: VirtualDisplay? = null
    private var hiddenReader: ImageReader? = null
    private var hiddenThread: HandlerThread? = null
    private var hiddenDisplayId: Int = -1
    private var appContext: Context? = null
    private var dock: CarDock? = null
    private var dockHeightPx: Int = 88

    private var navTask: TaskRef? = null
    private val otherSlots = arrayOfNulls<TaskRef>(2)
    private val otherUsedAt = LongArray(2)
    private var musicTask: TaskRef? = null
    private var musicHidden = false

    private val main = Handler(Looper.getMainLooper())
    private val touchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sandbox-touch").apply { isDaemon = true }
    }
    private val commandExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sandbox-dashboard").apply { isDaemon = true }
    }

    private fun trace(text: String) {
        Diag.log.info(TAG, text)
    }

    private fun warn(text: String) {
        Diag.log.warn(TAG, text)
    }

    fun isShizukuReady(): Boolean = ShizukuSupport.isAvailable() && ShizukuSupport.hasPermission()

    fun isActive(): Boolean = displayId >= 0

    fun isNavigationApp(app: SandboxApp): Boolean {
        if (app.packageName in NAV_PACKAGES) return true
        val l = app.label.lowercase()
        return l.contains("навигатор") || l.contains("navi") || l.contains("карты") ||
            l.contains("maps") || l.contains("2гис") || l.contains("2gis") || l.contains("waze")
    }

    fun isMusicApp(app: SandboxApp): Boolean {
        if (app.packageName in MUSIC_PACKAGES) return true
        val p = app.packageName.lowercase()
        if (p.contains("music") || p.contains("spotify") || p.contains("soundcloud") ||
            p.contains("deezer") || p.contains("tidal") || p.contains("shazam")
        ) return true
        val l = app.label.lowercase()
        return l.contains("музык") || l.contains("music") || l.contains("spotify") ||
            l.contains("soundcloud") || l.contains("радио")
    }

    /** Creates the isolated VirtualDisplay on the head-unit surface. Returns null on failure. */
    fun createDisplay(
        context: Context,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
    ): VirtualDisplay? {
        if (!isShizukuReady()) {
            trace("VIRTUAL_DISPLAY_CREATED ok=false reason=shizuku-not-ready")
            return null
        }
        releaseExternal()
        appContext = context.applicationContext
        return runCatching {
            val dm = context.getSystemService(DisplayManager::class.java)
                ?: throw IllegalStateException("no DisplayManager")
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            val vd = dm.createVirtualDisplay(
                "JettaBridge-Sandbox",
                width,
                height,
                densityDpi,
                surface,
                flags,
                null,
                main,
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            display = vd
            displayId = vd.display.displayId
            displayWidth = width
            displayHeight = height
            displayDensity = densityDpi
            sessionGen += 1
            val gen = sessionGen
            preferredWindowMode = 0
            paneModeProbed = false
            paneFailureNotified = false
            dockHeightPx = (60 * densityDpi / 160f).roundToInt().coerceAtLeast(72)
            trace(
                "VIRTUAL_DISPLAY_CREATED ok=true displayId=$displayId size=${width}x${height} " +
                    "density=$densityDpi flags=$flags mode=isolated",
            )
            // Shizuku shell calls can take hundreds of ms; never block the main thread (this
            // runs inside the QingLink cast callback). The same single commandExecutor also
            // runs app launches, so configuration is guaranteed to finish before the first
            // launch command.
            val appCtx = context.applicationContext
            val dockH = dockHeightPx
            commandExecutor.execute {
                if (gen != sessionGen) return@execute
            runCatching { configureFreeformAndOverlay(appCtx, gen) }
                .onFailure { warn("FREEFORM_CONFIG_ERROR ${it.javaClass.simpleName}: ${it.message}") }
            runCatching { dev.carbridge.jetabridge.core.audio.BluetoothAudioRoute.routeAllToBluetooth(appCtx) }
                .onFailure { warn("AUDIO_ROUTE_POLICY_ERROR ${it.javaClass.simpleName}: ${it.message}") }
                if (gen != sessionGen) return@execute
                runCatching { createHiddenDisplay(appCtx) }
                    .onFailure { warn("MUSIC_DISPLAY_ERROR ${it.javaClass.simpleName}: ${it.message}") }
                if (gen != sessionGen) return@execute
                main.post {
                    if (gen != sessionGen || displayId < 0) return@post
                    runCatching {
                        val appList = SandboxStore.load(appCtx)
                        val localDock = CarDock(
                            context = appCtx,
                            displayId = displayId,
                            dockHeightPx = dockH,
                            apps = appList,
                            onAppClick = { app -> onDockAppClick(app) },
                            onMediaKey = { keyCode -> onDockMediaKey(keyCode) },
                            onAppClose = { app ->
                                closeApp(appCtx, app.packageName)
                            },
                        )
                        dock = localDock
                        val shown = localDock.show()
                        trace("CAR_UI_DASHBOARD_SHOWN ok=$shown apps=${appList.size} display=$displayId")
                        trace("CAR_DOCK_CREATED ok=$shown apps=${appList.size} dockHeightPx=$dockH display=$displayId")
                        refreshDockRunning()
                        launchFaceOnDisplay(context, displayId, gen)
                        if (SandboxStore.autoStartNav(appCtx)) {
                            val navPkg = "ru.yandex.yandexnavi"
                            val navApp = appList.firstOrNull { it.packageName == navPkg } ?: runCatching {
                                if (appCtx.packageManager.getLaunchIntentForPackage(navPkg) != null) {
                                    val lbl = runCatching {
                                        appCtx.packageManager.getApplicationLabel(appCtx.packageManager.getApplicationInfo(navPkg, 0)).toString()
                                    }.getOrDefault("Яндекс.Навигатор")
                                    SandboxApp(navPkg, lbl, null)
                                } else null
                            }.getOrNull()
                            if (navApp != null) {
                                trace("CAR_AUTOSTART_NAV pkg=$navPkg display=$displayId")
                                launch(appCtx, navApp)
                            } else {
                                trace("CAR_AUTOSTART_NAV_SKIPPED reason=not-installed pkg=$navPkg")
                            }
                        }
                    }.onFailure {
                        trace("CAR_DOCK_CREATED ok=false reason=${it.javaClass.simpleName}: ${it.message}")
                    }
                }
            }
            vd
        }.onFailure {
            trace("VIRTUAL_DISPLAY_CREATED ok=false reason=${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    /** Keeps the pane layout metrics in sync when QingLink negotiates a new video size. */
    fun updateDisplayMetrics(width: Int, height: Int, densityDpi: Int) {
        if (!isActive()) return
        displayWidth = width
        displayHeight = height
        displayDensity = densityDpi
        dockHeightPx = (60 * densityDpi / 160f).roundToInt().coerceAtLeast(72)
        trace("DISPLAY_METRICS width=$width height=$height density=$densityDpi dockHeightPx=$dockHeightPx")
    }

    private fun configureFreeformAndOverlay(context: Context, gen: Int) {
        val pkg = context.packageName
        val appOp = ShizukuSupport.exec("appops set $pkg SYSTEM_ALERT_WINDOW allow")
        val canDraw = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        trace(
            "OVERLAY_APPOP pkg=$pkg exit=${appOp?.first} canDraw=$canDraw " +
                "output=${appOp?.second?.replace('\n', ' ')?.take(120)}",
        )
        // These flags are read by ActivityTaskManagerService only when system_server starts,
        // so writing them here makes freeform available after the next reboot. Runtime
        // availability is verified (and a multi-window fallback tried) in launchFreeform().
        val freeform = ShizukuSupport.exec("settings put global enable_freeform_support 1")
        val resizable = ShizukuSupport.exec("settings put global force_resizable_activities 1")
        val nonResizable = ShizukuSupport.exec("settings put global enable_non_resizable_multi_window 1")
        trace(
            "FREEFORM_ENABLE_CMD enable exit=${freeform?.first} output=${freeform?.second?.replace('\n', ' ')?.take(100)}; " +
                "resizable exit=${resizable?.first}; nonResizable exit=${nonResizable?.first}",
        )
        val current = runCatching {
            listOf(
                "enable_freeform_support" to Settings.Global.getInt(context.contentResolver, "enable_freeform_support", 0),
                "force_resizable_activities" to Settings.Global.getInt(context.contentResolver, "force_resizable_activities", 0),
                "enable_non_resizable_multi_window" to Settings.Global.getInt(context.contentResolver, "enable_non_resizable_multi_window", 0),
            ).joinToString(",") { "${it.first}=${it.second}" }
        }.getOrDefault("read-failed")
        if (gen == sessionGen) {
            trace(
                "FREEFORM_ENABLED enable=${freeform?.first == 0} resizable=${resizable?.first == 0} " +
                    "nonResizable=${nonResizable?.first == 0} out=${freeform?.second?.replace('\n', ' ')?.take(80)} " +
                    "current=$current note=atms-reads-at-boot",
            )
        }
    }

    /** 1.22.0: starts the real Jetta Face WebView home on our VirtualDisplay behind the dock. */
    private fun launchFaceOnDisplay(context: Context, display: Int, gen: Int) {
        val component = context.packageName + "/dev.carbridge.jetabridge.ui.CarFaceActivity"
        commandExecutor.execute {
            if (gen != sessionGen || displayId != display) return@execute
            val res = ShizukuSupport.exec(
                "am start --display $display --user 0 -a android.intent.action.MAIN " +
                    "-c android.intent.category.LAUNCHER -n $component",
            )
            trace(
                "CAR_FACE_START display=$display exit=${res?.first} ok=${res != null && res.first == 0 && !hasError(res.second)} " +
                    "output=${res?.second?.replace('\n', ' ')?.take(160)}",
            )
        }
    }

    private fun createHiddenDisplay(context: Context) {
        stopHiddenDisplay()
        runCatching {
            val reader = ImageReader.newInstance(AUDIO_DISPLAY_W, AUDIO_DISPLAY_H, PixelFormat.RGBA_8888, 2)
            val thread = HandlerThread("jetta-music-display").apply { start() }
            val handler = Handler(thread.looper)
            reader.setOnImageAvailableListener({ r ->
                runCatching { r.acquireLatestImage()?.close() }
            }, handler)
            val dm = context.getSystemService(DisplayManager::class.java)
                ?: throw IllegalStateException("no DisplayManager")
            val vd = dm.createVirtualDisplay(
                "JettaBridge-Music",
                AUDIO_DISPLAY_W,
                AUDIO_DISPLAY_H,
                AUDIO_DISPLAY_DENSITY,
                reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                null,
                main,
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            hiddenDisplay = vd
            hiddenReader = reader
            hiddenThread = thread
            hiddenDisplayId = vd.display.displayId
            trace("MUSIC_DISPLAY_CREATED ok=true displayId=$hiddenDisplayId size=${AUDIO_DISPLAY_W}x${AUDIO_DISPLAY_H}")
        }.onFailure {
            trace("MUSIC_DISPLAY_CREATED ok=false reason=${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun stopHiddenDisplay() {
        runCatching { hiddenDisplay?.release() }
        runCatching { hiddenReader?.close() }
        runCatching { hiddenThread?.quitSafely() }
        hiddenDisplay = null
        hiddenReader = null
        hiddenThread = null
        hiddenDisplayId = -1
    }

    /** Called by QingLinkMirror when it releases the surface: clean everything up. */
    fun releaseExternal() {
        val oldGen = sessionGen
        sessionGen += 1
        val oldId = displayId
        if (oldId >= 0) {
            trace("CAR_UI_MODE active=false reason=display-released")
            trace("VIRTUAL_DISPLAY_RELEASED displayId=$oldId gen=$oldGen")
            runCatching { dev.carbridge.jetabridge.ui.CarFaceActivity.finishInstance() }
        }
        val oldDock = dock
        dock = null
        if (oldDock != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) oldDock.remove() else main.post { oldDock.remove() }
        }
        displayId = -1
        val oldDisplay = display
        display = null
        // QingLinkMirror may already have released its reference; release() is idempotent.
        if (oldDisplay != null) {
            runCatching { oldDisplay.release() }
                .onFailure { trace("VIRTUAL_DISPLAY_RELEASE_ERROR ${it.javaClass.simpleName}: ${it.message}") }
        }
        preferredWindowMode = 0
        paneModeProbed = false
        paneFailureNotified = false
        navTask = null
        otherSlots[0] = null
        otherSlots[1] = null
        otherUsedAt[0] = 0L
        otherUsedAt[1] = 0L
        musicTask = null
        musicHidden = false
        stopHiddenDisplay()
        MirrorTouchService.setVirtualDisplayOverlay(null)
    }

    /** Legacy callback kept for compatibility with older code paths. */
    fun onVirtualHomeDestroyed() {
    }

    fun onOverlayFailure(reason: String) {
        trace("SANDBOX_HOME_OVERLAY_UNAVAILABLE reason=$reason")
    }

    /** Old floating-button entry point: now the always-visible dock is the app menu. */
    fun launchHome(context: Context) {
        trace("SANDBOX_HOME legacy-launchHome ignored: dock is always visible")
    }

    /** Called from the phone sandbox UI when the user taps an app tile. */
    fun launch(context: Context, app: SandboxApp): Boolean {
        if (!SandboxStore.isolation(context)) return false
        if (!ShizukuSupport.isAvailable()) {
            trace("SANDBOX_LAUNCH_ISOLATED pkg=${app.packageName} ok=false reason=shizuku-unavailable")
            return false
        }
        if (!ShizukuSupport.hasPermission()) {
            trace("SANDBOX_LAUNCH_ISOLATED pkg=${app.packageName} ok=false reason=shizuku-no-permission")
            return false
        }
        val id = displayId
        if (id < 0) {
            trace("SANDBOX_LAUNCH_ISOLATED pkg=${app.packageName} ok=false reason=no-virtual-display")
            return false
        }
        val ctx = appContext ?: context.applicationContext
        val gen = sessionGen
        commandExecutor.execute { routeLaunch(ctx, app, id, gen) }
        return true
    }

    private fun onDockAppClick(app: SandboxApp) {
        val id = displayId
        val gen = sessionGen
        if (id < 0) return
        val ctx = appContext ?: return
        commandExecutor.execute { routeLaunch(ctx, app, id, gen) }
    }

    private fun onDockMediaKey(keyCode: Int) {
        touchExecutor.execute {
            val name = when (keyCode) {
                88 -> "KEYCODE_MEDIA_PREVIOUS"
                87 -> "KEYCODE_MEDIA_NEXT"
                else -> "KEYCODE_MEDIA_PLAY_PAUSE"
            }
            val res = ShizukuSupport.exec("input keyevent $name")
            trace("CAR_MEDIA_KEY key=$name exit=${res?.first} ok=${res != null && res.first == 0} output=${res?.second?.take(80)}")
        }
    }

    /** Public bridge for the WebView car-UI media buttons. */
    fun sendMediaKey(keyCode: Int) = onDockMediaKey(keyCode)

    /** 1.23.9: dock shows × on every running app; tap such a tile closes that app. */
    private fun refreshDockRunning() {
        val running = LinkedHashSet<String>()
        navTask?.app?.packageName?.let { running.add(it) }
        otherSlots.forEach { it?.app?.packageName?.let { pkg -> running.add(pkg) } }
        musicTask?.app?.packageName?.let { running.add(it) }
        dock?.setRunningPackages(running)
        trace("CAR_DOCK_RUNNING pkg=${running.joinToString(",")}")
    }

    private fun routeLaunch(context: Context, app: SandboxApp, id: Int, gen: Int) {
        if (gen != sessionGen || displayId != id) {
            trace("CAR_LAUNCH_SKIP pkg=${app.packageName} reason=stale-session gen=$gen current=$sessionGen")
            return
        }
        val slot = when {
            isMusicApp(app) -> "music"
            isNavigationApp(app) -> "nav"
            else -> "second"
        }
        trace("CAR_ROUTE pkg=${app.packageName} label=${app.label} slot=$slot nav=${isNavigationApp(app)} music=${isMusicApp(app)}")
        appContext?.let { runCatching { dev.carbridge.jetabridge.core.audio.BluetoothAudioRoute.routeAllToBluetooth(it) } }
        runCatching { dev.carbridge.jetabridge.ui.CarFaceActivity.setFaceOccluded(true) }
        when {
            isMusicApp(app) -> handleMusic(context, app, id, gen)
            isNavigationApp(app) -> handleOther(context, app, id, gen, navSlot = true)
            else -> handleOther(context, app, id, gen, navSlot = false)
        }
        refreshDockRunning()
    }

    private fun handleOther(context: Context, app: SandboxApp, id: Int, gen: Int, navSlot: Boolean) {
        if (navSlot) {
            val current = navTask
            if (current != null && current.app.packageName == app.packageName) {
                focusTask(current.taskId)
                return
            }
            if (musicTask?.fullscreen == true) compressMusicIfPlaying(context, id, gen)
            if (gen != sessionGen) return
            current?.let { old ->
                stopPackage(old.app.packageName)
                navTask = null
            }
            val bounds = navBounds()
            val launched = launchFreeform(context, app, id, bounds, gen)
            if (launched != null && gen == sessionGen) {
                navTask = launched
                val second = otherSlots[0]
                if (second != null && !second.fullscreen) {
                    val t = findTask(second.app.packageName, id)
                    if (t != null) resizeTask(t.taskId, otherBounds(0), "reflow-second")
                }
            }
            return
        }

        // Non-navigation, non-music app: up to two panes on the right 2/3.
        val existingSecond = otherSlots[0]
        if (existingSecond != null && existingSecond.app.packageName == app.packageName && !existingSecond.fullscreen) {
            otherUsedAt[0] = System.currentTimeMillis()
            focusTask(existingSecond.taskId)
            return
        }
        compressMusicIfPlaying(context, id, gen)
        if (gen != sessionGen) return
        val slot = 0
        otherSlots[0]?.let { old ->
            trace("CAR_SLOT_REPLACE slot=second oldPkg=${old.app.packageName} newPkg=${app.packageName}")
            stopPackage(old.app.packageName)
            if (musicTask?.app?.packageName == old.app.packageName) {
                musicTask = null
                musicHidden = false
            }
            otherSlots[0] = null
        }
        if (gen != sessionGen) return
        val bounds = otherBounds(slot)
        val launched = launchFreeform(context, app, id, bounds, gen)
        if (launched != null && gen == sessionGen) {
            otherSlots[slot] = launched
            otherUsedAt[slot] = System.currentTimeMillis()
            val nav = navTask
            if (nav != null) {
                val t = findTask(nav.app.packageName, id)
                if (t != null) resizeTask(t.taskId, navBounds(), "reflow-nav")
            }
        }
    }

    private fun handleMusic(context: Context, app: SandboxApp, id: Int, gen: Int) {
        val existing = musicTask
        if (existing != null && existing.app.packageName == app.packageName) {
            if (!musicHidden) {
                focusTask(existing.taskId)
                return
            }
            // Expand the compressed music app back into an ordinary pane for browsing.
            val hiddenTasks = listTasks()
            val hiddenTask = hiddenTasks
                .filter { it.displayId == hiddenDisplayId && it.component.startsWith("${app.packageName}/") }
                .maxByOrNull { it.taskId }
            if (hiddenTask == null) {
                trace("MUSIC_EXPAND pkg=${app.packageName} ok=false reason=task-not-found-on-music-display")
                musicTask = null
                musicHidden = false
            } else {
                val move = ShizukuSupport.exec("am display move-stack ${hiddenTask.rootTaskId} $id")
                val ok = move != null && move.first == 0 && !hasError(move.second)
                trace("MUSIC_EXPAND pkg=${app.packageName} hiddenDisplay=$hiddenDisplayId mainDisplay=$id rootTask=${hiddenTask.rootTaskId} ok=$ok exit=${move?.first} output=${move?.second?.replace('\n', ' ')?.take(160)}")
                if (!ok) return
                musicHidden = false
                Thread.sleep(350)
                val mainTask = findTask(app.packageName, id)
                if (mainTask == null) {
                    trace("MUSIC_EXPAND pkg=${app.packageName} ok=false reason=moved-task-not-found-on-main")
                    musicTask = null
                    return
                }
                val slot = allocateSlot()
                val bounds = otherBounds(slot)
                resizeTask(mainTask.taskId, bounds, "music-expand")
                focusTask(mainTask.taskId)
                val ref = TaskRef(app, mainTask.taskId, mainTask.rootTaskId)
                musicTask = ref
                otherSlots[slot] = ref
                otherUsedAt[slot] = System.currentTimeMillis()
            }
            return
        }

        // Different music app (or first music launch): replace any previous one.
        compressMusicIfPlaying(context, id, gen)
        if (gen != sessionGen) return
        existing?.let { old ->
            stopPackage(old.app.packageName)
            if (!musicHidden) {
                for (i in 0..1) if (otherSlots[i]?.app?.packageName == old.app.packageName) otherSlots[i] = null
            }
            musicTask = null
            musicHidden = false
        }
        val slot = allocateSlot()
        val bounds = otherBounds(slot)
        val launched = launchFreeform(context, app, id, bounds, gen)
        if (launched != null && gen == sessionGen) {
            musicTask = launched
            musicHidden = false
            otherSlots[slot] = launched
            otherUsedAt[slot] = System.currentTimeMillis()
        }
    }

    private fun allocateSlot(): Int {
        val slot = 0
        otherSlots[0]?.let { old ->
            trace("CAR_SLOT_REPLACE slot=second oldPkg=${old.app.packageName} newPkg=music-expand")
            stopPackage(old.app.packageName)
            otherSlots[0] = null
        }
        return slot
    }

    /**
     * If a music app is actively playing and currently occupies a pane, move its task to the
     * hidden audio display so it keeps playing while the pane is reused. The dock media keys
     * remain as its compact controls.
     */
    private fun compressMusicIfPlaying(context: Context, id: Int, gen: Int) {
        val current = musicTask ?: return
        if (musicHidden) return
        val am = context.getSystemService(AudioManager::class.java)
        val playing = runCatching { am?.isMusicActive == true }.getOrDefault(false)
        if (!playing) return
        if (hiddenDisplayId < 0) {
            trace("MUSIC_COMPRESS pkg=${current.app.packageName} ok=false reason=no-music-display")
            return
        }
        val task = findTask(current.app.packageName, id)
        if (task == null) {
            trace("MUSIC_COMPRESS pkg=${current.app.packageName} ok=false reason=task-not-found")
            return
        }
        val move = ShizukuSupport.exec("am display move-stack ${task.rootTaskId} $hiddenDisplayId")
        val ok = move != null && move.first == 0 && !hasError(move.second)
        trace(
            "MUSIC_COMPRESS pkg=${current.app.packageName} rootTask=${task.rootTaskId} " +
                "toDisplay=$hiddenDisplayId ok=$ok exit=${move?.first} output=${move?.second?.replace('\n', ' ')?.take(160)}",
        )
        if (ok) {
            musicHidden = true
            for (i in 0..1) if (otherSlots[i]?.app?.packageName == current.app.packageName) otherSlots[i] = null
        }
    }

    private fun startAppInWindowingMode(app: SandboxApp, id: Int, windowingMode: Int): Boolean {
        val intent = appContext?.packageManager?.getLaunchIntentForPackage(app.packageName)
        val component = intent?.component?.flattenToShortString()
        if (component == null) {
            trace("CAR_LAUNCH pkg=${app.packageName} ok=false reason=no-launch-intent")
            return false
        }
        val cmd = "am start --display $id --user 0 --windowingMode $windowingMode " +
            "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $component"
        val res = ShizukuSupport.exec(cmd)
        val ok = res != null && res.first == 0 && !hasError(res.second)
        trace(
            "CAR_LAUNCH pkg=${app.packageName} display=$id windowingMode=$windowingMode ok=$ok exit=${res?.first} " +
                "output=${res?.second?.replace('\n', ' ')?.take(200)}",
        )
        return ok
    }

    /** 1.20.0: plain fullscreen launch on our own VD. Returns a focusable task or null. */
    private fun launchFullscreenFallback(app: SandboxApp, id: Int, gen: Int): TaskRef? {
        if (gen != sessionGen || displayId != id) return null
        val component = appContext?.packageManager?.getLaunchIntentForPackage(app.packageName)
            ?.component?.flattenToShortString()
        if (component == null) {
            trace("CAR_LAUNCH_FAILED pkg=${app.packageName} reason=no-launch-intent")
            return null
        }
        trace("CAR_LAUNCH_FALLBACK_FULLSCREEN pkg=${app.packageName} display=$id")
        val res = ShizukuSupport.exec(
            "am start --display $id --user 0 -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -n $component",
        )
        val ok = res != null && res.first == 0 && !hasError(res.second)
        trace(
            "CAR_LAUNCH pkg=${app.packageName} display=$id windowingMode=fullscreen ok=$ok exit=${res?.first} " +
                "output=${res?.second?.replace('\n', ' ')?.take(200)}",
        )
        if (!ok) {
            trace("CAR_LAUNCH_FAILED pkg=${app.packageName} display=$id reason=fullscreen-start-failed")
            return null
        }
        var task: StackTask? = null
        for (attempt in 1..12) {
            if (gen != sessionGen || displayId != id) return null
            Thread.sleep(500)
            task = findTask(app.packageName, id)
            if (task != null) break
        }
        if (task == null) {
            trace("CAR_LAUNCH_FAILED pkg=${app.packageName} display=$id reason=task-not-found-after-fullscreen")
            return null
        }
        trace(
            "CAR_TASK pkg=${app.packageName} taskId=${task.taskId} rootTaskId=${task.rootTaskId} display=$id " +
                "mode=fullscreen actual=${task.bounds?.toShortString() ?: "unknown"}",
        )
        focusTask(task.taskId)
        return TaskRef(app, task.taskId, task.rootTaskId, fullscreen = true)
    }

    /**
     * Launches [app] in a bounded pane and verifies that Android really gave us a resizable,
     * non-fullscreen task with the requested bounds.
     *
     * `am start --windowingMode 5` (freeform) is silently downgraded to fullscreen when ATMS
     * has no freeform support (e.g. the freeform setting was only written at runtime, because
     * ATMS reads it at boot). In that case we retry in WINDOWING_MODE_MULTI_WINDOW (6), which
     * is accepted whenever multi-window is supported and whose tasks can be resized too. If
     * neither yields bounded panes we report the failure instead of pretending the app is in
     * a slot (which used to stack fullscreen apps on top of each other).
     */
    private fun launchFreeform(context: Context, app: SandboxApp, id: Int, bounds: Rect, gen: Int): TaskRef? {
        // 1.20.0: windowingMode=6 (multi-window) is the proven mode on HyperOS Android 16.
        // freeform (5) is only a fallback (ATMS reads the freeform setting at boot).
        val modes = intArrayOf(WINDOWING_MODE_MULTI_WINDOW, WINDOWING_MODE_FREEFORM)
        for ((index, mode) in modes.withIndex()) {
            if (gen != sessionGen || displayId != id) return null
            if (index > 0) {
                stopPackage(app.packageName)
                Thread.sleep(300)
                if (gen != sessionGen || displayId != id) return null
            }
            val started = startAppInWindowingMode(app, id, mode)
            if (!started) continue
            var task = waitForTask(app.packageName, id, gen)
            if (task == null) {
                trace("CAR_LAUNCH pkg=${app.packageName} ok=false reason=task-not-found mode=$mode")
                stopPackage(app.packageName)
                continue
            }
            if (mode == WINDOWING_MODE_MULTI_WINDOW) {
                setTaskResizeable(task.taskId, RESIZE_MODE_FORCE_RESIZEABLE)
            }
            resizeTask(task.taskId, bounds, app.packageName)
            val verified = waitForPaneBounds(app.packageName, id, bounds, gen)
            if (verified != null) {
                preferredWindowMode = mode
                paneModeProbed = true
                val ref = TaskRef(app, verified.taskId, verified.rootTaskId)
                trace(
                    "CAR_TASK pkg=${app.packageName} taskId=${verified.taskId} rootTaskId=${verified.rootTaskId} " +
                        "display=$id mode=$mode requested=${bounds.toShortString()} " +
                        "actual=${verified.bounds?.toShortString() ?: "unknown"}",
                )
                focusTask(verified.taskId)
                return ref
            }
            val after = findTask(app.packageName, id)
            trace(
                "CAR_VERIFY_FAILED pkg=${app.packageName} mode=$mode display=$id " +
                    "requested=${bounds.toShortString()} actual=${after?.bounds?.toShortString() ?: "null"} " +
                    "taskId=${after?.taskId ?: -1}",
            )
            stopPackage(app.packageName)
            Thread.sleep(250)
        }
        trace(
            "CAR_LAUNCH_FAILED pkg=${app.packageName} display=$id reason=no-resizable-windowing-mode " +
                "requested=${bounds.toShortString()} probed=$paneModeProbed",
        )
        // The app may be unresizable (e.g. Yandex Music) or HyperOS may hide its task from
        // am stack list in multi-window mode. Last resort: normal fullscreen launch on our VD.
        val fullscreen = launchFullscreenFallback(app, id, gen)
        if (fullscreen == null) {
            notifyPaneFailure(app)
        }
        return fullscreen
    }

    private fun waitForTask(pkg: String, display: Int, gen: Int): StackTask? {
        for (attempt in 1..10) {
            if (gen != sessionGen || displayId != display) return null
            Thread.sleep(500)
            val task = findTask(pkg, display)
            if (task != null) return task
        }
        return null
    }

    private fun waitForPaneBounds(pkg: String, display: Int, bounds: Rect, gen: Int): StackTask? {
        for (attempt in 1..5) {
            if (gen != sessionGen || displayId != display) return null
            Thread.sleep(220)
            val task = findTask(pkg, display) ?: continue
            if (boundsMatch(task.bounds, bounds)) return task
        }
        return null
    }

    private fun boundsMatch(actual: Rect?, requested: Rect): Boolean {
        // Some OEM builds omit child task bounds in `am stack list`; in that case we cannot
        // disprove the resize and keep the old "exit code 0" behaviour.
        if (actual == null) return true
        if (actual.width() <= 0 || actual.height() <= 0) return false
        // A fullscreen/downgraded task fills the display; freeform clamps to a minimum size
        // (220dp) so allow a generous tolerance around the requested pane.
        if (actual.width() >= (displayWidth * 9) / 10 && actual.height() >= (displayHeight * 9) / 10) {
            return false
        }
        val tolW = maxOf(96, requested.width() / 5)
        val tolH = maxOf(96, requested.height() / 5)
        return kotlin.math.abs(actual.left - requested.left) <= tolW &&
            kotlin.math.abs(actual.top - requested.top) <= tolH &&
            kotlin.math.abs(actual.right - requested.right) <= tolW &&
            kotlin.math.abs(actual.bottom - requested.bottom) <= tolH
    }

    private fun setTaskResizeable(taskId: Int, mode: Int) {
        val res = ShizukuSupport.exec("am task resizeable $taskId $mode")
        val ok = res != null && res.first == 0 && !hasError(res.second)
        trace(
            "CAR_TASK_RESIZEABLE taskId=$taskId mode=$mode ok=$ok exit=${res?.first} " +
                "output=${res?.second?.replace('\n', ' ')?.take(120)}",
        )
    }

    private fun notifyPaneFailure(app: SandboxApp) {
        if (paneFailureNotified) return
        paneFailureNotified = true
        val ctx = appContext ?: return
        val message = "Не удалось открыть ${app.label} в отдельном окне: система не дала " +
            "разместить приложение рядом с другими. Окно не открыто, чтобы не перекрывать экран."
        diagStep(message)
        main.post {
            runCatching {
                android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_LONG).show()
            }.onFailure { warn("PANE_FAILURE_TOAST ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    private fun diagStep(text: String) {
        runCatching { dev.carbridge.jetabridge.core.diagnostics.Diag.markStep("SandboxIsolation: $text") }
    }

    private fun resizeTask(taskId: Int, bounds: Rect, tag: String): Boolean {
        val cmd = "am task resize $taskId ${bounds.left} ${bounds.top} ${bounds.right} ${bounds.bottom}"
        for (attempt in 1..3) {
            val res = ShizukuSupport.exec(cmd)
            val ok = res != null && res.first == 0 && !hasError(res.second)
            trace(
                "CAR_RESIZE tag=$tag taskId=$taskId bounds=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom} " +
                    "attempt=$attempt ok=$ok exit=${res?.first} output=${res?.second?.replace('\n', ' ')?.take(160)}",
            )
            if (ok) return true
            Thread.sleep(250)
        }
        return false
    }

    private fun focusTask(taskId: Int) {
        val res = ShizukuSupport.exec("am task focus $taskId")
        trace("CAR_FOCUS taskId=$taskId exit=${res?.first} ok=${res != null && res.first == 0} output=${res?.second?.replace('\n', ' ')?.take(120)}")
    }

    private fun stopPackage(pkg: String) {
        val res = ShizukuSupport.exec("am force-stop $pkg")
        trace("CAR_STOP pkg=$pkg exit=${res?.first}")
    }

    private fun listTasks(): List<StackTask> {
        val out = ShizukuSupport.exec("am stack list")?.second ?: return emptyList()
        return parseStacks(out)
    }

    private fun findTask(pkg: String, display: Int): StackTask? {
        return listTasks()
            .filter { it.displayId == display && it.component.startsWith("$pkg/") }
            .maxByOrNull { it.taskId }
    }

    private fun parseStacks(output: String): List<StackTask> {
        val result = ArrayList<StackTask>()
        var rootId = -1
        var rootDisplay = -1
        val rootRe = Regex("(?:RootTask|Stack|Task) id=(\\d+).*?displayId=(-?\\d+)")
        val taskRe = Regex(
            "taskId=(\\d+): ([^ ]+)(?: bounds=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\])?",
        )
        for (line in output.lineSequence()) {
            val rm = rootRe.find(line)
            if (rm != null) {
                rootId = rm.groupValues[1].toIntOrNull() ?: -1
                rootDisplay = rm.groupValues[2].toIntOrNull() ?: -1
                continue
            }
            val tm = taskRe.find(line)
            if (tm != null && rootDisplay >= 0) {
                val g = tm.groupValues
                val bounds = if (g[3].isNotEmpty()) {
                    val l = g[3].toIntOrNull()
                    val t = g[4].toIntOrNull()
                    val r = g[5].toIntOrNull()
                    val b = g[6].toIntOrNull()
                    if (l != null && t != null && r != null && b != null) Rect(l, t, r, b) else null
                } else {
                    null
                }
                result.add(
                    StackTask(
                        rootTaskId = rootId,
                        taskId = g[1].toIntOrNull() ?: continue,
                        displayId = rootDisplay,
                        component = g[2],
                        bounds = bounds,
                    ),
                )
            }
        }
        return result
    }

    private fun hasError(output: String): Boolean =
        output.contains("Error:") || output.contains("Exception") || output.contains("Permission Denial")

    private fun navBounds(): Rect {
        val w = displayWidth
        val workH = displayHeight - dockHeightPx
        val ctx = appContext ?: return Rect(0, 0, w, workH)
        // 1.23.0: a single app fills the whole work area; two apps split by the user slider
        // (default 3/4 for navigation/cards, 1/4 for the second app).
        val frac = if (otherSlots[0] != null) SandboxStore.navWidthFraction(ctx) else 1f
        val navW = (w * frac).toInt().coerceIn(1, w)
        val left = SandboxStore.navOnLeft(ctx)
        return if (left) Rect(0, 0, navW, workH) else Rect(w - navW, 0, w, workH)
    }

    private fun otherBounds(slot: Int): Rect {
        val w = displayWidth
        val workH = displayHeight - dockHeightPx
        val ctx = appContext ?: return Rect(0, 0, w, workH)
        val hasNav = navTask != null
        val left = SandboxStore.navOnLeft(ctx)
        if (!hasNav) return Rect(0, 0, w, workH)
        val navW = (w * SandboxStore.navWidthFraction(ctx)).toInt().coerceIn(1, w)
        return if (left) Rect(navW, 0, w, workH) else Rect(0, 0, w - navW, workH)
    }

    fun injectTap(x: Int, y: Int) {
        val id = displayId
        if (id < 0) return
        touchExecutor.execute {
            val result = ShizukuSupport.exec("input -d $id tap $x $y")
            if (result == null || result.first != 0) {
                trace("SANDBOX_TOUCH_DISPATCH display=$id method=tap x=$x y=$y ok=${result != null && result.first == 0} output=${result?.second?.replace('\n', ' ')?.take(120)}")
            }
        }
    }

    /** 1.20.0: close an app and free its slot. Logs CAR_CLOSE and CAR_SLOT_FREE. */
    fun closeApp(context: Context, pkg: String) {
        val id = displayId
        if (id < 0) return
        val gen = sessionGen
        commandExecutor.execute {
            if (gen != sessionGen) return@execute
            val task = findTask(pkg, id)
            val res = ShizukuSupport.exec("am force-stop $pkg")
            trace("CAR_CLOSE pkg=$pkg exit=${res?.first} output=${res?.second?.replace('\n', ' ')?.take(120)}")
            Thread.sleep(300)
            if (gen != sessionGen) return@execute
            val after = findTask(pkg, id)
            if (after != null) {
                val taskId = after.taskId
                val fb = ShizukuSupport.exec("am task remove $taskId")
                trace("CAR_CLOSE_FALLBACK pkg=$pkg taskId=$taskId exit=${fb?.first} output=${fb?.second?.replace('\n', ' ')?.take(120)}")
            }
            val closed = findTask(pkg, id) == null
            if (closed) {
                var freedNav = false
                var freedSecond = false
                when {
                    navTask?.app?.packageName == pkg -> { navTask = null; freedNav = true; trace("CAR_SLOT_FREE slot=nav pkg=$pkg") }
                    otherSlots[0]?.app?.packageName == pkg -> { otherSlots[0] = null; freedSecond = true; trace("CAR_SLOT_FREE slot=second pkg=$pkg") }
                }
                if (musicTask?.app?.packageName == pkg) {
                    musicTask = null
                    musicHidden = false
                    trace("CAR_SLOT_FREE slot=music pkg=$pkg")
                }
                // Reflow the remaining pane: one app always fills the whole work area.
                if (freedNav) otherSlots[0]?.let { ref ->
                    val t = findTask(ref.app.packageName, id); if (t != null) resizeTask(t.taskId, otherBounds(0), "expand-second")
                }
                if (freedSecond) navTask?.let { ref ->
                    val t = findTask(ref.app.packageName, id); if (t != null) resizeTask(t.taskId, navBounds(), "expand-nav")
                }
                if (navTask == null && otherSlots[0] == null && musicTask == null) {
                    runCatching { dev.carbridge.jetabridge.ui.CarFaceActivity.setFaceOccluded(false) }
                }
                refreshDockRunning()
            } else {
                trace("CAR_CLOSE_FAILED pkg=$pkg taskId=${task?.taskId ?: -1}")
            }
        }
    }

    /** Closes every tracked app slot (nav, second, music) and lets the user start fresh. */
    fun closeAllSlots(context: Context) {
        val pkgs = LinkedHashSet<String>()
        navTask?.app?.packageName?.let { pkgs.add(it) }
        otherSlots.forEach { it?.app?.packageName?.let { p -> pkgs.add(p) } }
        musicTask?.app?.packageName?.let { pkgs.add(it) }
        if (pkgs.isEmpty()) trace("CAR_CLOSE_ALL empty=true")
        pkgs.forEach { pkg -> closeApp(context, pkg) }
    }

    fun injectSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        val id = displayId
        if (id < 0) return
        val duration = durationMs.coerceIn(40, 3000)
        touchExecutor.execute {
            val result = ShizukuSupport.exec("input -d $id swipe $x1 $y1 $x2 $y2 $duration")
            if (result == null || result.first != 0) {
                trace("SANDBOX_TOUCH_DISPATCH display=$id method=swipe from=$x1,$y1 to=$x2,$y2 duration=$duration ok=false output=${result?.second?.replace('\n', ' ')?.take(120)}")
            }
        }
    }
}
