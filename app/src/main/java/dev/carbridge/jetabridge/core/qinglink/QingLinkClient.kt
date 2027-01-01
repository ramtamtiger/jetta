package dev.carbridge.jetabridge.core.qinglink

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.qinggan.qinglink.QingLinkServiceBase
import com.qinggan.qinglink.Tools
import com.qinggan.qinglink.api.LinkControlListener
import com.qinggan.qinglink.api.LinkControlManager
import com.qinggan.qinglink.api.OnConnectListener
import com.qinggan.qinglink.api.OnInitListener
import com.qinggan.qinglink.api.P2PDevice
import com.qinggan.qinglink.api.QingLinkConfig
import com.qinggan.qinglink.api.QingLinkRequestListener
import com.qinggan.qinglink.api.QingLinkRequestManager
import com.qinggan.qinglink.api.md.CastManager
import com.qinggan.qinglink.api.md.TouchStreamManager
import com.qinggan.qinglink.platform.Platform
import com.qinggan.qinglink.sender.WifiSender
import dev.carbridge.jetabridge.LinkService
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.link.WifiQrTarget
import dev.carbridge.jettalink.licensetest.NativeWifiTransport
import dev.carbridge.jettalink.licensetest.QingWifiConfig
import java.net.InetAddress

/**
 * Thin wrapper around the QingLink SDK (the same SDK the working Jetta Link app uses).
 *
 * Two ways to get a TCP transport to the head unit:
 *  - [connectWifiDirect] joins the head unit's Wi-Fi Direct group from its QR code and
 *    then opens the relay to the group owner on port 31313 — this is how the real
 *    head unit is used;
 *  - [connect] talks to an explicit host:port — this is used with the PC emulator.
 *
 * The SDK needs all four managers bound and QingLinkServiceBase.onPostCreate() called
 * before a transport is registered; otherwise its channel callbacks never report a
 * connection even though the raw relay starts exchanging QingLink frames.
 */
object QingLinkClient {
    private const val TAG = "QingLink"
    private const val DEFAULT_PORT = 31313

    private val main = Handler(Looper.getMainLooper())

    private enum class Manager(val wireName: String) {
        REQUEST("request"),
        LINK("link"),
        CAST("cast"),
        TOUCH("touch"),
    }

    @Volatile private var core: QingLinkServiceBase? = null
    @Volatile private var requests: QingLinkRequestManager? = null
    @Volatile private var link: LinkControlManager? = null
    @Volatile private var cast: CastManager? = null
    @Volatile private var touch: TouchStreamManager? = null
    @Volatile private var transport: NativeWifiTransport? = null
    @Volatile private var wifiConnector: WifiDirectConnector? = null
    private var trafficTicker: Runnable? = null

    @Volatile private var connectGeneration = 0
    @Volatile private var initializing = false
    @Volatile private var appContext: Context? = null

    @Volatile private var readyRequest = false
    @Volatile private var readyLink = false
    @Volatile private var readyCast = false
    @Volatile private var readyTouch = false
    @Volatile private var providerRegistered = false
    @Volatile private var coreStarted = false
    @Volatile private var everConnected = false
    @Volatile private var linkReportedTrue = false

    /** Connect action waiting for all SDK managers to become ready. Main thread only. */
    private var pendingConnect: (() -> Unit)? = null

    @Volatile var initialized: Boolean = false
        private set
    @Volatile var connected: Boolean = false
        private set
    /** True from connectWifiDirect() until success, failure or stop. */
    @Volatile var attemptInProgress: Boolean = false
        private set
    /** True when the current relay was opened through Wi-Fi Direct (real head unit). */
    @Volatile var wifiDirectActive: Boolean = false
        private set
    @Volatile var lastStatus: String = "не инициализировано"
        private set

    /** True while a QingLink video stream is being fed from the phone screen. */
    val mirroring: Boolean get() = QingLinkMirror.mirroring

    fun serviceCore(): QingLinkServiceBase? = core

    private fun logEvent(text: String) {
        Log.i(TAG, text)
        Diag.log.info(TAG, text)
    }

    private fun status(text: String) {
        lastStatus = text
        Diag.markStep("QingLink: $text")
        logEvent(text)
    }

    private fun allManagersReady(): Boolean =
        readyRequest && readyLink && readyCast && readyTouch && providerRegistered

    private val mobileInfoProvider = object : QingLinkRequestListener {
        override fun onRequest(requestId: String?, data: String?): String {
            logEvent("QING_REQUEST MobileInfo_FULL data=${data?.take(120)}")
            return ""
        }
    }

    /**
     * QingLinkRequestManager.registerListener is a remote call: before the manager binder
     * is connected it silently fails and removes the provider. The working 0.7.3/0.7.5
     * apps register MobileInfo_FULL only after the request manager reports ready; the HU
     * then proceeds to identification/cast. Register it at that moment (not at init time).
     */
    private fun registerMobileInfoProvider() {
        if (providerRegistered) return
        val manager = requests ?: return
        if (!readyRequest) {
            logEvent("QING_REQUEST_BIND ready=false provider=false")
            return
        }
        val result = runCatching {
            manager.registerListener("MobileInfo_FULL", mobileInfoProvider)
        }.getOrDefault(false)
        providerRegistered = result
        logEvent("QING_REQUEST_BIND ready=$readyRequest provider=$result")
        if (!result) {
            status("MobileInfo провайдер не зарегистрирован")
        } else if (allManagersReady()) {
            status("SDK готов (request, link, cast, touch)")
            maybeStartPendingConnect()
        }
    }

    private fun stopTrafficTicker() {
        trafficTicker?.let { main.removeCallbacks(it) }
        trafficTicker = null
    }

    /**
     * The SDK owns the encoder Surface, so a per-frame callback is not available. Byte
     * deltas still show whether the H.264 stream is actually moving: if tx_bps stays at
     * zero while the cast is "started", the HU is receiving no video.
     */
    private fun startTrafficTicker(t: NativeWifiTransport, generation: Int) {
        stopTrafficTicker()
        var lastTx = t.txBytes()
        var lastRx = t.rxBytes()
        val ticker = object : Runnable {
            override fun run() {
                if (generation != connectGeneration) return
                val tx = t.txBytes()
                val rx = t.rxBytes()
                Diag.log.info(
                    TAG,
                    "CAST_IO tx_bps=${tx - lastTx} rx_bps=${rx - lastRx} total_tx=$tx total_rx=$rx",
                )
                lastTx = tx
                lastRx = rx
                main.postDelayed(this, 1_000L)
            }
        }
        trafficTicker = ticker
        main.postDelayed(ticker, 1_000L)
    }

    private fun stopSessionService() {
        attemptInProgress = false
        appContext?.let { LinkService.stopQingLinkSession(it) }
    }

    /** Loads the SDK and creates its service core. Safe to call more than once. */
    @Synchronized
    fun initialize(context: Context) {
        if (initialized || initializing) return
        initializing = true
        val app = context.applicationContext
        appContext = app
        try {
            System.loadLibrary("transportcore_md")
            System.loadLibrary("qinglink_md")
            QingLinkConfig.MD_PKG_NAME = app.packageName

            val c = QingLinkServiceBase()
            c.onCreate(app, app)
            core = c

            runCatching { QingWifiConfig.enable(app) }
                .onFailure { status("QingWifiConfig: ${it.message}") }

            Platform.getInstance().init(app, Tools.getConnectorStatusProvider())

            requests = QingLinkRequestManager.getInstance(
                app,
                OnInitListener { ready -> onManagerReady(Manager.REQUEST, ready) },
                null,
            )
            // Registration must happen after request-manager ready; see
            // registerMobileInfoProvider(). Do not call registerListener here — the
            // remote binder is not connected yet and the provider would be dropped.
            val linkManager = LinkControlManager.getInstance(
                app,
                OnInitListener { ready -> onManagerReady(Manager.LINK, ready) },
                OnConnectListener { ok -> onLinkConnect("onConnect", ok) },
            )
            link = linkManager
            runCatching { linkManager.registerListener(linkControlListener) }
                .onSuccess { logEvent("link listener registered=$it") }
                .onFailure { logEvent("link listener register failed: ${it.message}") }

            val castManager = CastManager.getInstance(
                app,
                OnInitListener { ready -> onManagerReady(Manager.CAST, ready) },
                OnConnectListener { ok -> onChannelConnect("cast", ok) },
            )
            cast = castManager

            val touchManager = TouchStreamManager.getInstance(
                app,
                OnInitListener { ready -> onManagerReady(Manager.TOUCH, ready) },
                OnConnectListener { ok -> onChannelConnect("touch", ok) },
            )
            touch = touchManager

            QingLinkMirror.attach(app, castManager, touchManager) { status(it) }
            QingLinkAudio.attach(app)
            if (readyRequest) registerMobileInfoProvider()
            initialized = true
            status("SDK инициализирован")
        } catch (t: Throwable) {
            status("Ошибка инициализации SDK: $t")
        } finally {
            initializing = false
        }
    }

    private fun onManagerReady(manager: Manager, ready: Boolean) {
        when (manager) {
            Manager.REQUEST -> {
                readyRequest = ready
                if (ready) registerMobileInfoProvider()
            }
            Manager.LINK -> readyLink = ready
            Manager.CAST -> readyCast = ready
            Manager.TOUCH -> readyTouch = ready
        }
        status("${manager.wireName} manager ready=$ready")
        if (ready && allManagersReady()) {
            status("SDK готов (request, link, cast, touch)")
            maybeStartPendingConnect()
        }
    }

    private fun ensureCorePostCreate() {
        if (coreStarted) return
        val c = core
        if (c == null) {
            status("SDK core ещё не создан")
            return
        }
        coreStarted = true
        runCatching { c.onPostCreate() }
            .onSuccess { status("SDK transport started (onPostCreate)") }
            .onFailure { status("onPostCreate failed: ${it.message}") }
    }

    /** Runs the connection only once all four SDK managers have reported ready. */
    private fun scheduleConnect(action: () -> Unit) {
        main.post {
            if (allManagersReady()) {
                pendingConnect = null
                ensureCorePostCreate()
                action()
            } else {
                pendingConnect = action
                status("Жду готовности SDK… request=$readyRequest link=$readyLink cast=$readyCast touch=$readyTouch")
            }
        }
    }

    private fun maybeStartPendingConnect() {
        main.post {
            if (!allManagersReady()) return@post
            val action = pendingConnect ?: return@post
            pendingConnect = null
            ensureCorePostCreate()
            action()
        }
    }

    private fun onLinkConnect(source: String, ok: Boolean) {
        logEvent("QingLink link connect=$ok ($source)")
        if (ok) {
            everConnected = true
            linkReportedTrue = true
            if (!connected) {
                connected = true
                attemptInProgress = false
                status("QingLink подключён. Разрешите захват экрана для трансляции.")
            }
        } else if (linkReportedTrue && connected) {
            linkReportedTrue = false
            connected = false
            attemptInProgress = false
            status("QingLink отключён")
            QingLinkMirror.onConnectionLost()
            stopSessionService()
        }
    }

    /**
     * Fallback for the case when the head-unit connects the raw transport but its channel
     * state notification is late or missing. Cast/touch channel connect=true is enough to
     * treat the session as connected.
     */
    private fun onChannelConnect(channel: String, ok: Boolean) {
        logEvent("$channel manager connect=$ok")
        if (ok) {
            everConnected = true
            if (!connected) {
                connected = true
                status("QingLink подключён ($channel channel). Разрешите захват экрана для трансляции.")
            }
        }
    }

    private fun markConnectedFromRelay() {
        if (connected) return
        everConnected = true
        connected = true
        status("QingLink подключён (данные от магнитолы получены). Разрешите захват экрана для трансляции.")
    }

    private val linkControlListener = object : LinkControlListener {
        override fun onConnect(ok: Boolean) {
            onLinkConnect("LinkControlListener", ok)
        }

        override fun onBtSocketConnected(name: String?, address: String?) {
            logEvent("BT socket connected name=$name address=$address")
        }

        override fun onBtSocketDisconnected() {
            logEvent("BT socket disconnected")
        }

        override fun onSocketConnected() {
            logEvent("link socket connected")
        }

        override fun onSocketPreConnected() {
            logEvent("link socket pre-connected")
        }

        override fun onP2PDeviceAvailable(device: P2PDevice?) {
            logEvent("P2P device available name=${device?.name}")
        }

        override fun onP2PDisoveryStateUpdate(state: Boolean): Boolean {
            logEvent("P2P discovery state=$state")
            return false
        }

        override fun onP2PError(code: Int) {
            logEvent("P2P error=$code")
        }

        override fun onSavedWifiDevice(name: String?, address: String?) {
            logEvent("saved WiFi device name=$name address=$address")
        }

        override fun onUserRejected(code: Int, reason: String?) {
            logEvent("user rejected code=$code reason=$reason")
        }

        override fun onWaitingUserConfirm(code: Int) {
            logEvent("waiting user confirm code=$code")
        }
    }

    /**
     * Real head-unit path: join the Wi-Fi Direct group described by the QR target,
     * then connect to the group owner on port 31313.
     */
    fun connectWifiDirect(context: Context, target: WifiQrTarget) {
        initialize(context)
        val app = context.applicationContext
        attemptInProgress = true
        LinkService.startQingLinkSession(app)
        scheduleConnect {
            connectGeneration++
            linkReportedTrue = false
            stopCurrent(announce = false)
            val gen = connectGeneration
            val connector = WifiDirectConnector(
                context = app,
                targetName = target.name,
                targetAddress = target.address,
                main = main,
                events = object : WifiDirectConnector.Events {
                    override fun status(text: String) {
                        if (gen == connectGeneration) this@QingLinkClient.status(text)
                    }

                    override fun failed(reason: String) {
                        if (gen == connectGeneration) {
                            attemptInProgress = false
                            this@QingLinkClient.status("Wi-Fi Direct: $reason")
                            LinkService.stopQingLinkSession(app)
                        }
                    }

                    override fun ready(owner: InetAddress, local: InetAddress) {
                        if (gen != connectGeneration) return
                        openTransport(app, owner, local, gen)
                    }
                },
            )
            wifiConnector = connector
            connector.start()
        }
    }

    /** Retries the last scanned QR target without rescanning the code. */
    fun connectWifiDirectStored(context: Context) {
        val target = WifiTargetStore.load(context)
        if (target == null) {
            status("Сначала отсканируйте QR-код магнитолы")
            return
        }
        connectWifiDirect(context, target)
    }

    /**
     * Opens the relay and hands it to the SDK. Waits until the previous native Wi-Fi
     * channel has finished closing; otherwise the second reconnect fails with
     * "Previous Wi-Fi channel is still closing".
     */
    private fun registerTransport(
        app: Context,
        t: NativeWifiTransport,
        generation: Int,
        host: String,
        port: Int,
        wifiDirect: Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + 6_000L

        fun attempt() {
            if (generation != connectGeneration) {
                t.disconnect()
                return
            }
            val sender = runCatching { WifiSender.getInstance(app, null) }.getOrNull()
            if (sender != null && !sender.idle()) {
                if (SystemClock.elapsedRealtime() < deadline) {
                    main.postDelayed({ attempt() }, 50L)
                    return
                }
                t.disconnect()
                status("Предыдущий Wi-Fi канал ещё закрывается — повторите подключение")
                LinkService.stopQingLinkSession(app)
                return
            }
            try {
                val bridge = Platform.getInstance().platformBridge
                    ?: throw IllegalStateException("SDK bridge не готов")
                wifiDirectActive = wifiDirect
                transport = t
                bridge.registerWifiSenderImpl(t)
                startTrafficTicker(t, generation)
                if (wifiDirect) {
                    status("Подключено к магнитоле ($host). Выполняю рукопожатие QingLink…")
                } else {
                    status("relay 127.0.0.1:${t.port()} -> $host:$port, ждём рукопожатие")
                }
            } catch (e: Throwable) {
                t.disconnect()
                status("Не удалось подключиться: $e")
                LinkService.stopQingLinkSession(app)
            }
        }

        attempt()
    }

    private fun openTransport(app: Context, owner: InetAddress, local: InetAddress, generation: Int) {
        val host = owner.hostAddress
        if (host == null) {
            status("Wi-Fi Direct: ГУ не передало адрес")
            LinkService.stopQingLinkSession(app)
            return
        }
        Thread({
            var last: Throwable? = null
            val deadline = SystemClock.elapsedRealtime() + 20_000L
            while (generation == connectGeneration && SystemClock.elapsedRealtime() < deadline) {
                try {
                    val t = NativeWifiTransport.prepare(host, local, DEFAULT_PORT) {
                        handleRelayClosed(generation)
                    }
                    t.setInboundListener {
                        main.post {
                            if (generation == connectGeneration) markConnectedFromRelay()
                        }
                    }
                    t.connect(2000)
                    if (generation != connectGeneration) {
                        t.disconnect()
                        return@Thread
                    }
                    main.post {
                        registerTransport(app, t, generation, host, DEFAULT_PORT, wifiDirect = true)
                    }
                    return@Thread
                } catch (e: Throwable) {
                    last = e
                    try {
                        Thread.sleep(1000)
                    } catch (ie: InterruptedException) {
                        return@Thread
                    }
                }
            }
            if (generation == connectGeneration) {
                main.post {
                    status("Не удалось открыть канал J-Link на магнитоле: ${last?.message ?: "нет ответа"}")
                    LinkService.stopQingLinkSession(app)
                }
            }
        }, "qinglink-wifi-connect").start()
    }

    /**
     * Emulator path: connects directly to an address reachable from the phone.
     * Not used against the real head unit (there the address only exists inside
     * the Wi-Fi Direct group).
     */
    fun connect(context: Context, host: String, port: Int = DEFAULT_PORT) {
        initialize(context)
        val app = context.applicationContext
        LinkService.startQingLinkSession(app)
        scheduleConnect {
            connectGeneration++
            linkReportedTrue = false
            stopCurrent(announce = false)
            val gen = connectGeneration
            status("Подключаюсь к $host:$port…")
            // NativeWifiTransport.connect() does blocking socket I/O; doing it on the
            // main thread throws NetworkOnMainThreadException.
            Thread({
                try {
                    val t = NativeWifiTransport.prepare(host, null, port) {
                        handleRelayClosed(gen)
                    }
                    t.setInboundListener {
                        main.post {
                            if (gen == connectGeneration) markConnectedFromRelay()
                        }
                    }
                    t.connect(6000)
                    main.post {
                        if (gen != connectGeneration) {
                            t.disconnect()
                            return@post
                        }
                        registerTransport(app, t, gen, host, port, wifiDirect = false)
                    }
                } catch (e: Throwable) {
                    main.post {
                        if (gen == connectGeneration) {
                            status("Не удалось подключиться: $e")
                            LinkService.stopQingLinkSession(app)
                        }
                    }
                }
            }, "qinglink-tcp-connect").start()
        }
    }

    private fun handleRelayClosed(generation: Int) {
        main.post {
            if (generation != connectGeneration) return@post
            stopTrafficTicker()
            status("Канал QingLink закрыт")
            linkReportedTrue = false
            if (connected) {
                connected = false
                status("QingLink отключён")
            }
            QingLinkMirror.onConnectionLost()
            LinkService.stopQingLinkSession(appContext ?: return@post)
        }
    }

    /** Starts QingLink video using the screen-capture consent obtained by the UI. */
    fun attachProjection(projection: MediaProjection?) {
        if (projection == null) return
        if (!connected) {
            status("Сначала подключитесь к QingLink")
            runCatching { projection.stop() }
            return
        }
        val context = appContext ?: return
        runCatching { QingLinkMirror.attachProjection(context, projection) }
            .onFailure { error ->
                status("Не удалось привязать MediaProjection: ${error.javaClass.simpleName}: ${error.message}")
                Diag.log.error(TAG, "QINGLINK_ATTACH_PROJECTION_FAILED ${error.javaClass.name}: ${error.message}")
                error.stackTraceToString().lineSequence().take(25).forEach { line ->
                    Diag.log.error(TAG, "  $line")
                }
                runCatching { projection.stop() }
            }
    }

    /** Stops the QingLink cast when the user taps the button again. */
    fun stopCasting() {
        QingLinkMirror.stopCasting()
    }

    fun reportProjectionDenied() {
        status("Разрешение на захват экрана не выдано")
    }

    fun reportNotConnected() {
        status("Сначала подключитесь к QingLink")
    }

    private fun stopCurrent(announce: Boolean) {
        attemptInProgress = false
        stopTrafficTicker()
        runCatching { wifiConnector?.close() }
        wifiConnector = null
        runCatching { QingLinkMirror.onConnectionLost() }
        runCatching { Platform.getInstance().platformBridge?.unregisterWifiSenderImpl() }
        runCatching { transport?.disconnect() }
        transport = null
        connected = false
        wifiDirectActive = false
        if (announce) status("отключено")
    }

    fun disconnect() {
        connectGeneration++
        val app = appContext
        main.post {
            QingLinkMirror.stopCasting()
            stopCurrent(announce = true)
            if (app != null) LinkService.stopQingLinkSession(app)
        }
    }

    /** 1.19.0: car-UI / isolation cast start that never creates a MediaProjection. */
    fun attachIsolated(context: Context) {
        if (!connected) {
            status("Сначала подключитесь к QingLink")
            return
        }
        val ctx = context.applicationContext
        appContext = ctx
        runCatching { QingLinkMirror.attachIsolated(ctx) }
            .onFailure { error ->
                status("Не удалось запустить Car-UI: ${error.javaClass.simpleName}: ${error.message}")
                Diag.log.error(TAG, "QINGLINK_ATTACH_ISOLATED_FAILED ${error.javaClass.name}: ${error.message}")
                error.stackTraceToString().lineSequence().take(20).forEach { line ->
                    Diag.log.error(TAG, "  $line")
                }
            }
    }
}
