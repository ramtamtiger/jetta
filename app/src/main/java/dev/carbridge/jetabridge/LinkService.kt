package dev.carbridge.jetabridge

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.diagnostics.HealthSnapshot
import dev.carbridge.jetabridge.core.link.LinkMode
import dev.carbridge.jetabridge.core.link.LinkSession
import dev.carbridge.jetabridge.core.link.LinkStatus
import dev.carbridge.jetabridge.core.mirror.ScreenMirrorEngine
import dev.carbridge.jetabridge.core.transport.LinkWakeLock
import dev.carbridge.jetabridge.core.transport.TransportManager
import dev.carbridge.jetabridge.core.transport.TransportState
import dev.carbridge.jetabridge.core.transport.UsbAoaTransport
import dev.carbridge.jetabridge.core.transport.WifiTransport
import dev.carbridge.jetabridge.ui.MainActivity
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the live link.
 *
 * Everything that must outlive a screen rotation lives here: the transport manager, the link
 * session and the mirror engine. Activities observe [LinkStatus] instead of holding a
 * socket, which is why the connection survives the UI being recreated.
 */
class LinkService : LifecycleService() {

    private lateinit var transportManager: TransportManager
    private lateinit var linkSession: LinkSession
    private lateinit var wakeLock: LinkWakeLock
    private var mirrorEngine: ScreenMirrorEngine? = null
    private var screenReceiver: BroadcastReceiver? = null

    /** Set when the OS revoked capture because the screen turned off. */
    private var mirrorStoppedByScreen = false

    /** True while the app's own JB transport is up; used to share one wake lock. */
    private var ownLinkWakeNeeded = false

    /** True while a QingLink session (not just the cast) is active. */
    private var qingLinkSessionActive = false

    override fun onCreate() {
        super.onCreate()
        Diag.log.info(TAG, "Service created")
        createNotificationChannel()
        // 1.23.2: log real screen-off/on transitions to verify car-UI survives with the panel off.
        try {
            val rec = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val pm = c.getSystemService(android.os.PowerManager::class.java)
                    val km = c.getSystemService(android.app.KeyguardManager::class.java)
                    Diag.log.info(
                        "PowerState",
                        "SCREEN_STATE action=${i.action?.substringAfterLast('.')} interactive=${pm?.isInteractive} " +
                            "keyguard=${km?.isKeyguardLocked} powerSave=${pm?.isPowerSaveMode}",
                    )
                    Diag.log.info(
                        "CameraContext",
                        "CAMERA_CONTEXT event=${i.action?.substringAfterLast('.')} interactive=${pm?.isInteractive} " +
                            "keyguard=${km?.isKeyguardLocked} qingLinkSession=$qingLinkSessionActive " +
                            dev.carbridge.jetabridge.core.diagnostics.processSample(),
                    )
                }
            }
            registerReceiver(rec, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            })
            screenReceiver = rec
        } catch (t: Throwable) {
            Diag.log.warn(TAG, "SCREEN_RECEIVER_FAILED ${t.javaClass.simpleName}: ${t.message}")
        }

        transportManager = TransportManager(lifecycleScope, Diag.log)
        linkSession = LinkSession(lifecycleScope, transportManager, BuildConfig.VERSION_NAME)
        wakeLock = LinkWakeLock(applicationContext)
        linkSession.start()

        lifecycleScope.launch {
            linkSession.connectionState.collect { state ->
                // Hold the CPU exactly as long as the link is up. This is what keeps the
                // socket alive when the screen turns off.
                ownLinkWakeNeeded = state is TransportState.Ready || state is TransportState.Handshaking
                updateWakeLock()
                LinkStatus.update {
                    it.copy(
                        connected = state is TransportState.Ready,
                        lastError = (state as? TransportState.Failed)?.reason ?: it.lastError,
                    )
                }
            }
        }
        lifecycleScope.launch {
            linkSession.peer.collect { peer ->
                LinkStatus.update { it.copy(peerBuild = peer?.buildId) }
            }
        }

        // The health loop only makes sense while the service is alive; a throw here must not
        // take the whole service down, so each tick is guarded.
        lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(HEALTH_INTERVAL_MS)
                runCatching {
                    val health = HealthSnapshot.capture(applicationContext, transportManager.linkIdleMs())
                    Diag.log.info(TAG, health.format())
                }
            }
        }

        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // A crash here restarts the service in the background, where Android may refuse a
        // foreground start and crash again in a loop. Report and stop instead of dying.
        return try {
            handleCommand(intent)
            START_NOT_STICKY
        } catch (error: Throwable) {
            Diag.log.error(TAG, "Command failed: ${error.javaClass.name}: ${error.message}")
            error.stackTraceToString().lineSequence().take(30).forEach { line ->
                Diag.log.error(TAG, "  $line")
            }
            LinkStatus.update { it.copy(lastError = error.message) }
            START_NOT_STICKY
        }
    }

    private fun handleCommand(intent: Intent?) {
        when (intent?.action) {
            ACTION_CONNECT_USB -> connectUsb()
            ACTION_CONNECT_WIFI -> {
                val host = intent.getStringExtra(EXTRA_HOST)
                val port = intent.getIntExtra(EXTRA_PORT, 0)
                if (host != null && port > 0) connectWifi(host, port)
            }
            ACTION_DISCONNECT -> lifecycleScope.launch {
                stopMirror()
                dev.carbridge.jetabridge.core.qinglink.QingLinkClient.disconnect()
                transportManager.disconnect()
                LinkStatus.reset()
            }
            ACTION_START_MIRROR -> {
                val token: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_TOKEN, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_TOKEN)
                }
                if (token != null) startMirror(token)
            }
            ACTION_STOP_MIRROR -> stopMirror()
            ACTION_START_QINGLINK_MIRROR -> {
                val token: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_TOKEN, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_TOKEN)
                }
                if (token != null) startQingLinkMirror(token, intent.getIntExtra(EXTRA_PCM_DISPLAY, -1))
            }
            ACTION_STOP_QINGLINK_MIRROR -> {
                dev.carbridge.jetabridge.core.qinglink.QingLinkClient.stopCasting()
            }
            ACTION_START_QINGLINK_ISOLATED -> startQingLinkIsolated()
            ACTION_START_QINGLINK_SESSION -> startQingLinkSessionInternal()
            ACTION_STOP_QINGLINK_SESSION -> stopQingLinkSessionInternal()
            ACTION_REFRESH_POWER -> updateWakeLock()
            else -> Unit
        }
    }

    private fun startQingLinkSessionInternal() {
        qingLinkSessionActive = true
        qingLinkSessionRunning = true
        updateWakeLock()
        Diag.log.info(TAG, "QINGLINK_SESSION started")
    }

    private fun stopQingLinkSessionInternal() {
        qingLinkSessionActive = false
        qingLinkSessionRunning = false
        updateWakeLock()
        Diag.log.info(TAG, "QINGLINK_SESSION stopped")
        if (!ownLinkWakeNeeded) maybeStopIdleService()
    }

    private fun updateWakeLock() {
        ownLinkRunning = ownLinkWakeNeeded
        if (ownLinkWakeNeeded || qingLinkSessionActive) {
            // 1.24.1: the real HyperOS screen-off stops VirtualDisplay rendering even though
            // QingLink stays connected. The "Не гасить экран" switch (dimScreen) is now honoured
            // in car-UI too: ON = bright wake lock, OFF = real screen-off (video may freeze).
            val wantBright = qingLinkSessionActive &&
                dev.carbridge.jetabridge.core.sandbox.SandboxStore.dimScreen(this)
            if (qingLinkSessionActive) {
                Diag.log.info(TAG, "SCREEN_WAKE_LOCK_POLICY carUi=${dev.carbridge.jetabridge.core.sandbox.SandboxStore.isolation(this)} keepScreenOn=$wantBright")
            }
            runCatching {
                wakeLock.acquire(
                    wifi = qingLinkSessionActive,
                    dimScreen = wantBright,
                )
            }.onFailure { Diag.log.warn(TAG, "WAKE_LOCK_UPDATE_FAILED ${it.javaClass.simpleName}: ${it.message}") }
        } else {
            runCatching { wakeLock.release() }
        }
    }

    private fun maybeStopIdleService() {
        // Nothing else is using this service; remove the foreground notification and stop.
        if (ownLinkWakeNeeded) return
        val state = linkSession.connectionState.value
        if (state is TransportState.Idle || state is TransportState.Failed) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }


    private fun connectUsb() {
        Diag.log.info(TAG, "Connecting over USB")
        val accessory = UsbAccessoryProvider.current
        if (accessory == null) {
            LinkStatus.update { it.copy(lastError = getString(R.string.error_transport_closed)) }
            return
        }
        transportManager.connect { UsbAoaTransport(applicationContext) { accessory } }
        LinkStatus.update { it.copy(mode = LinkMode.USB, lastError = null) }
    }

    private fun connectWifi(host: String, port: Int) {
        Diag.log.info(TAG, "Connecting over Wi-Fi to $host:$port")
        transportManager.connect { WifiTransport(WifiTransport.Endpoint(host, port)) }
        LinkStatus.update { it.copy(mode = LinkMode.WIFI, lastError = null) }
    }

    private fun startMirror(projectionData: Intent) {
        if (!promoteProjectionForeground("JB_MIRROR")) return

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection: MediaProjection? = try {
            manager.getMediaProjection(Activity.RESULT_OK, projectionData)
        } catch (error: Throwable) {
            Diag.log.error(TAG, "getMediaProjection failed: ${error.javaClass.name}: ${error.message}")
            error.stackTraceToString().lineSequence().take(20).forEach { line ->
                Diag.log.error(TAG, "  $line")
            }
            LinkStatus.update { it.copy(lastError = error.message) }
            null
        }
        if (projection == null) {
            Diag.log.error(TAG, "MediaProjection could not be created")
            LinkStatus.update { it.copy(lastError = getString(R.string.mirror_permission_denied)) }
            return
        }

        val engine = ScreenMirrorEngine(
            context = applicationContext,
            config = ScreenMirrorEngine.MirrorConfig(),
            onAccessUnit = { accessUnit, isKeyFrame, _ ->
                lifecycleScope.launch { linkSession.sendVideo(accessUnit, isKeyFrame) }
            },
            onProjectionRevoked = {
                // The screen went off or the user stopped capture. Mirroring cannot continue
                // without the projection, but the link must: report it and stay connected.
                mirrorStoppedByScreen = true
                mirrorEngine = null
                LinkStatus.update {
                    it.copy(
                        mirroring = false,
                        mirrorStoppedByScreen = true,
                        lastError = null,
                    )
                }
                Diag.log.info(TAG, "Mirror stopped by the system; link kept alive")
            },
        )

        engine.start(projection)
            .onSuccess {
                mirrorEngine = engine
                mirrorStoppedByScreen = false
                LinkStatus.update { it.copy(mirroring = true, mirrorStoppedByScreen = false) }
            }
            .onFailure { error ->
                LinkStatus.update { it.copy(lastError = error.message) }
            }
    }

    private fun stopMirror() {
        mirrorEngine?.stop()
        mirrorEngine = null
        mirrorStoppedByScreen = false
        LinkStatus.update { it.copy(mirroring = false, mirrorStoppedByScreen = false) }
    }

    /**
     * Creates the MediaProjection for the QingLink cast. The screen frame is not
     * encoded locally: it is mirrored into the Surface the QingLink SDK gives us.
     */
    private fun startQingLinkMirror(projectionData: Intent, pcmDisplay: Int) {
        if (!promoteProjectionForeground("QINGLINK_MIRROR")) return

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        Diag.log.info(TAG, "QINGLINK_PROJECTION_REQUEST api=${Build.VERSION.SDK_INT}")
        val projection: MediaProjection? = try {
            manager.getMediaProjection(Activity.RESULT_OK, projectionData)
        } catch (error: Throwable) {
            Diag.log.error(TAG, "QingLink getMediaProjection failed: ${error.javaClass.name}: ${error.message}")
            error.stackTraceToString().lineSequence().take(20).forEach { line ->
                Diag.log.error(TAG, "  $line")
            }
            LinkStatus.update { it.copy(lastError = error.message) }
            null
        }
        if (projection == null) {
            Diag.log.error(TAG, "QingLink MediaProjection could not be created")
            LinkStatus.update { it.copy(lastError = getString(R.string.mirror_permission_denied)) }
            return
        }
        Diag.log.info(TAG, "QINGLINK_PROJECTION_ACQUIRED")
        if (pcmDisplay >= 0) {
            dev.carbridge.jetabridge.core.qinglink.QingLinkMirror.attachCarAudio(projection, pcmDisplay)
            return
        }
        dev.carbridge.jetabridge.core.qinglink.QingLinkClient.attachProjection(projection)
        Diag.log.info(TAG, "QINGLINK_PROJECTION_ATTACHED")
    }

    /**
     * 1.19.0 car-UI start: NO MediaProjection, NO screen-capture consent, NO AudioRouteMute.
     * Foreground notification is promoted with the connectedDevice type only.
     */
    private fun startQingLinkIsolated() {
        val ctx = applicationContext
        val isolation = dev.carbridge.jetabridge.core.sandbox.SandboxStore.isolation(ctx)
        val shizuku = dev.carbridge.jetabridge.core.sandbox.SandboxIsolation.isShizukuReady()
        Diag.log.info(TAG, "QINGLINK_ISOLATED_START isolation=$isolation shizuku=$shizuku api=${Build.VERSION.SDK_INT}")
        if (!isolation || !shizuku) {
            Diag.log.warn(TAG, "QINGLINK_ISOLATED_REFUSED isolation=$isolation shizuku=$shizuku")
            LinkStatus.update { it.copy(lastError = "Car-UI недоступен: включите изоляцию и разрешите Shizuku") }
            return
        }
        startForegroundCompat()
        dev.carbridge.jetabridge.core.qinglink.QingLinkClient.attachIsolated(ctx)
    }

    /**
     * The mediaProjection foreground type must already be active when getMediaProjection()
     * and createVirtualDisplay() are called. Android 10+ enforces the service type, and
     * Android 14 additionally requires FOREGROUND_SERVICE_MEDIA_PROJECTION.
     */
    private fun promoteProjectionForeground(step: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        Diag.log.info(TAG, "FOREGROUND_PROMOTE_BEGIN step=$step api=${Build.VERSION.SDK_INT}")
        val result = runCatching {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        }
        return result.fold(
            onSuccess = {
                Diag.log.info(TAG, "FOREGROUND_PROMOTE_OK step=$step")
                true
            },
            onFailure = { error ->
                Diag.log.error(
                    TAG,
                    "FOREGROUND_PROMOTE_FAILED step=$step ${error.javaClass.name}: ${error.message}",
                )
                error.stackTraceToString().lineSequence().take(20).forEach { line ->
                    Diag.log.error(TAG, "  $line")
                }
                LinkStatus.update { it.copy(lastError = error.message) }
                false
            },
        )
    }

    override fun onDestroy() {
        Diag.log.info(TAG, "Service destroyed")
        runCatching { screenReceiver?.let { unregisterReceiver(it) } }
        screenReceiver = null
        mirrorEngine?.stop()
        mirrorEngine = null
        runCatching { dev.carbridge.jetabridge.core.qinglink.QingLinkClient.stopCasting() }
        runCatching { wakeLock.release() }
        qingLinkSessionRunning = false
        ownLinkRunning = false
        lifecycleScope.launch { transportManager.disconnect() }
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (error: Exception) {
            // Android 12+ refuses a foreground start from the background, and Android 14
            // refuses a type the app does not qualify for. Crashing here would take the
            // whole app down on the next launch, so report and stop the service instead.
            Diag.log.error(
                TAG,
                "startForeground refused: ${error.javaClass.simpleName}: ${error.message}",
            )
            LinkStatus.update { it.copy(lastError = error.message) }
            stopSelf()
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.transport_ready))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.app_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.transport_ready)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "LinkService"
        private const val CHANNEL_ID = "jetta_bridge_link"
        private const val NOTIFICATION_ID = 42
        private const val HEALTH_INTERVAL_MS = 60_000L

        const val ACTION_CONNECT_USB = "dev.carbridge.jetabridge.CONNECT_USB"
        const val ACTION_CONNECT_WIFI = "dev.carbridge.jetabridge.CONNECT_WIFI"
        const val ACTION_DISCONNECT = "dev.carbridge.jetabridge.DISCONNECT"
        const val ACTION_START_MIRROR = "dev.carbridge.jetabridge.START_MIRROR"
        const val ACTION_STOP_MIRROR = "dev.carbridge.jetabridge.STOP_MIRROR"
        const val ACTION_START_QINGLINK_MIRROR = "dev.carbridge.jetabridge.START_QINGLINK_MIRROR"
        const val ACTION_STOP_QINGLINK_MIRROR = "dev.carbridge.jetabridge.STOP_QINGLINK_MIRROR"
        const val ACTION_START_QINGLINK_ISOLATED = "dev.carbridge.jetabridge.START_QINGLINK_ISOLATED"
        const val ACTION_START_QINGLINK_SESSION = "dev.carbridge.jetabridge.START_QINGLINK_SESSION"
        const val ACTION_STOP_QINGLINK_SESSION = "dev.carbridge.jetabridge.STOP_QINGLINK_SESSION"
        const val ACTION_REFRESH_POWER = "dev.carbridge.jetabridge.REFRESH_POWER"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_PROJECTION_TOKEN = "projection_token"

        /** Read by the companion stop helper; same process as the service. */
        @Volatile private var qingLinkSessionRunning = false
        @Volatile private var ownLinkRunning = false

        fun connectUsb(context: Context) {
            start(context, Intent(context, LinkService::class.java).setAction(ACTION_CONNECT_USB))
        }

        fun connectWifi(context: Context, host: String, port: Int) {
            start(
                context,
                Intent(context, LinkService::class.java)
                    .setAction(ACTION_CONNECT_WIFI)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_PORT, port),
            )
        }

        fun disconnect(context: Context) {
            start(context, Intent(context, LinkService::class.java).setAction(ACTION_DISCONNECT))
        }

        fun startMirror(context: Context, projectionData: Intent) {
            start(
                context,
                Intent(context, LinkService::class.java)
                    .setAction(ACTION_START_MIRROR)
                    .putExtra(EXTRA_PROJECTION_TOKEN, projectionData),
            )
        }

        fun stopMirror(context: Context) {
            start(context, Intent(context, LinkService::class.java).setAction(ACTION_STOP_MIRROR))
        }

        private const val EXTRA_PCM_DISPLAY = "pcm_display"

        fun startQingLinkMirror(context: Context, projectionData: Intent, pcmDisplay: Int = -1) {
            start(
                context,
                Intent(context, LinkService::class.java)
                    .setAction(ACTION_START_QINGLINK_MIRROR)
                    .putExtra(EXTRA_PCM_DISPLAY, pcmDisplay)
                    .putExtra(EXTRA_PROJECTION_TOKEN, projectionData),
            )
        }

        fun stopQingLinkMirror(context: Context) {
            start(
                context,
                Intent(context, LinkService::class.java).setAction(ACTION_STOP_QINGLINK_MIRROR),
            )
        }

        /** 1.19.0: starts car-UI (isolation VirtualDisplay) without MediaProjection consent. */
        fun startQingLinkIsolated(context: Context) {
            start(
                context,
                Intent(context, LinkService::class.java).setAction(ACTION_START_QINGLINK_ISOLATED),
            )
        }

        /** Keeps the process foreground and the CPU awake while a QingLink session is live. */
        fun startQingLinkSession(context: Context) {
            start(
                context,
                Intent(context, LinkService::class.java).setAction(ACTION_START_QINGLINK_SESSION),
            )
        }

        fun refreshPowerPolicy(context: Context) {
            start(
                context,
                Intent(context, LinkService::class.java).setAction(ACTION_REFRESH_POWER),
            )
        }

        fun stopQingLinkSession(context: Context) {            // If only the QingLink session is using the service, stopService is allowed
            // even when the app is in the background. Starting a foreground service just
            // to stop it throws ForegroundServiceStartNotAllowedException on Android 12+.
            if (qingLinkSessionRunning && !ownLinkRunning) {
                val stopped = runCatching {
                    context.stopService(Intent(context, LinkService::class.java))
                }.getOrDefault(false)
                Diag.log.info(TAG, "QINGLINK_SESSION stopService=$stopped")
                return
            }
            start(
                context,
                Intent(context, LinkService::class.java).setAction(ACTION_STOP_QINGLINK_SESSION),
            )
        }

        /**
         * Starts the service, surviving the two ways Android refuses a foreground start.
         *
         * On Android 12+ [Context.startForegroundService] throws
         * `ForegroundServiceStartNotAllowedException` when the app is not in a state that
         * permits it (for example the user backgrounded the app right before tapping
         * Connect). That exception is unchecked and would otherwise crash the process, which
         * is exactly the "it crashes when I press connect" symptom.
         */
        private fun start(context: Context, intent: Intent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (error: Exception) {
                Diag.log.error(
                    TAG,
                    "Service start refused: ${error.javaClass.simpleName}: ${error.message}",
                )
                LinkStatus.update {
                    it.copy(lastError = "Could not start the link service: ${error.message}")
                }
                // Last resort: a plain startService is allowed in more situations and the
                // service promotes itself to foreground in onCreate.
                runCatching { context.startService(intent) }
            }
        }
    }
}

/** Holds the currently attached USB accessory; set by the activity that receives the intent. */
object UsbAccessoryProvider {
    @Volatile
    var current: android.hardware.usb.UsbAccessory? = null
}
