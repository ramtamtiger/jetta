package dev.carbridge.jetabridge.ui

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.LinearGradient
import android.graphics.Paint as AndroidPaint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.view.Surface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.core.content.ContextCompat
import dev.carbridge.jetabridge.LinkService
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.mirror.MirrorTouchService
import dev.carbridge.jetabridge.core.qinglink.QingLinkClient
import dev.carbridge.jetabridge.core.qinglink.QingLinkMirror
import dev.carbridge.jetabridge.core.qinglink.WifiTargetStore
import dev.carbridge.jetabridge.core.bluetooth.BluetoothTriggerReceiver
import dev.carbridge.jetabridge.core.sandbox.SandboxApp
import dev.carbridge.jetabridge.core.sandbox.SandboxIsolation
import dev.carbridge.jetabridge.core.sandbox.SandboxStore
import dev.carbridge.jetabridge.core.sandbox.ShizukuSupport
import rikka.shizuku.Shizuku
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class SandboxActivity : ComponentActivity() {
    private var autoMirrorPending = false
    private var mirrorConsentInFlight = false
    private var autoConnectReason = "startup"
    private var autoConnectAt = 0L
    private var autoConnectTimeoutLogged = false
    private var startupAutoConnectAttempted = false
    private var letterboxApplied: String? = null
    /** Auto-reconnect bookkeeping for the 1.17.0 recovery loop. */
    private var sawQingLinkConnection = false
    private var nextReconnectAt = 0L
    private var reconnectAttempts = 0
    private var wifiEnableInFlight = false
    /** Set by the red STOP button: blocks auto-reconnect and pending consent until a new Start. */
    private var userStopped = false
    /** True for the second SandboxActivity instance that runs on the isolated VirtualDisplay. */
    private var virtualInstance = false
    private val autoMirrorHandler = Handler(Looper.getMainLooper())
    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        Diag.log.info("Sandbox", "SHIZUKU_PERMISSION request=$requestCode grant=$grantResult")
        if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            applyShizukuLetterbox()
        }
    }

    private var pcmDisplay = -1
    private val audioConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val display = pcmDisplay
        pcmDisplay = -1
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null && display >= 0 &&
            display == QingLinkMirror.activeCarDisplay
        ) {
            LinkService.startQingLinkMirror(applicationContext, data, display)
        }
    }

    private val audioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) requestCarAudio()
        else Toast.makeText(this, "Для PCM нужен доступ к записи звука", Toast.LENGTH_LONG).show()
    }

    fun requestCarAudio() {
        val display = QingLinkMirror.activeCarDisplay
        if (display < 0 || virtualInstance || pcmDisplay >= 0 || Build.VERSION.SDK_INT < 29) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        pcmDisplay = display
        runCatching {
            audioConsent.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        }.onFailure {
            pcmDisplay = -1
            Toast.makeText(this, "Не удалось запросить захват звука", Toast.LENGTH_LONG).show()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        mirrorConsentInFlight = false
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null) {
            Diag.log.info("Sandbox", "MIRROR_CONSENT_OK")
            LinkService.startQingLinkMirror(applicationContext, result.data!!)
        } else {
            autoMirrorPending = false
            Diag.log.warn("Sandbox", "MIRROR_CONSENT_DENIED resultCode=${result.resultCode}")
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        result.forEach { (permission, granted) ->
            Diag.log.info("Permissions", "PERMISSION_RESULT $permission=$granted")
        }
        if (result.values.any { it }) runCatching { maybeAutoConnect("startup") }
            .onFailure { Diag.log.warn("Sandbox", "AUTO_CONNECT_START_ERROR ${it.javaClass.simpleName}: ${it.message}") }
    }

    private val autoMirrorCheck = object : Runnable {
        override fun run() {
            if (autoMirrorPending && QingLinkClient.mirroring) autoMirrorPending = false
            if (userStopped) {
                autoMirrorPending = false
                nextReconnectAt = 0L
                autoMirrorHandler.postDelayed(this, 500L)
                return
            }
            val connectedNow = QingLinkClient.connected
            val now = SystemClock.elapsedRealtime()
            if (connectedNow) {
                if (!sawQingLinkConnection) {
                    Diag.log.info("Sandbox", "CONNECTION_OBSERVED connected=true")
                }
                sawQingLinkConnection = true
                nextReconnectAt = 0L
                reconnectAttempts = 0
                wifiEnableInFlight = false
            } else {
                // An attempt is over (failed, timed out or was cancelled) when the QingLink
                // client says it is no longer connecting. Only thereafter may a retry be armed:
                // never restart Wi-Fi Direct while the previous 90 s discovery is still running.
                val attemptEnded = autoMirrorPending && !wifiEnableInFlight &&
                    !QingLinkClient.attemptInProgress && now - autoConnectAt > 3_000L
                if (attemptEnded) {
                    autoMirrorPending = false
                    if (sawQingLinkConnection &&
                        SandboxStore.autoConnect(this@SandboxActivity) &&
                        reconnectAttempts < MAX_RECONNECT_ATTEMPTS
                    ) {
                        nextReconnectAt = now + RECONNECT_RETRY_MS
                        Diag.log.info(
                            "Sandbox",
                            "RECONNECT_SCHEDULED afterMs=$RECONNECT_RETRY_MS attempts=$reconnectAttempts " +
                                "status=${QingLinkClient.lastStatus}",
                        )
                    } else if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
                        nextReconnectAt = 0L
                        Diag.log.info("Sandbox", "RECONNECT_GAVE_UP attempts=$reconnectAttempts")
                    }
                } else if (sawQingLinkConnection && !autoMirrorPending &&
                    nextReconnectAt == 0L &&
                    SandboxStore.autoConnect(this@SandboxActivity) &&
                    reconnectAttempts < MAX_RECONNECT_ATTEMPTS
                ) {
                    // Connection was just lost (first retry after RECONNECT_DELAY_MS).
                    nextReconnectAt = now + RECONNECT_DELAY_MS
                    Diag.log.info("Sandbox", "RECONNECT_SCHEDULED afterMs=$RECONNECT_DELAY_MS attempts=0")
                } else if (sawQingLinkConnection && !autoMirrorPending &&
                    nextReconnectAt != 0L && now >= nextReconnectAt &&
                    reconnectAttempts < MAX_RECONNECT_ATTEMPTS &&
                    SandboxStore.autoConnect(this@SandboxActivity)
                ) {
                    reconnectAttempts += 1
                    nextReconnectAt = 0L
                    autoConnectAt = now
                    Diag.log.info("Sandbox", "RECONNECT_ATTEMPT n=$reconnectAttempts")
                    runCatching { maybeAutoConnect("reconnect") }
                        .onFailure { Diag.log.warn("Sandbox", "RECONNECT_ERROR ${it.javaClass.simpleName}: ${it.message}") }
                }
            }
            if (autoMirrorPending && QingLinkClient.connected && !QingLinkClient.mirroring) {
                // Only ask for consent while this screen is actually in front; otherwise
                // MainActivity (or the backgrounded app) would pop a second dialog or launch
                // it from a paused activity.
                val resumed = lifecycle.currentState.isAtLeast(
                    androidx.lifecycle.Lifecycle.State.RESUMED,
                )
                if (resumed && !mirrorConsentInFlight) {
                    autoMirrorPending = false
                    Diag.log.info(
                        "Sandbox",
                        "AUTO_CONNECT_RESULT reason=$autoConnectReason connected=true target=" +
                            (WifiTargetStore.load(this@SandboxActivity)?.name ?: "?"),
                    )
                    runCatching { launchMirrorConsent() }
                        .onFailure { Diag.log.warn("Sandbox", "MIRROR_CONSENT_ERROR ${it.message}") }
                }
            } else if (autoMirrorPending && !autoConnectTimeoutLogged &&
                SystemClock.elapsedRealtime() - autoConnectAt > 20_000L
            ) {
                autoConnectTimeoutLogged = true
                Diag.log.warn(
                    "Sandbox",
                    "AUTO_CONNECT_RESULT reason=$autoConnectReason connected=false timeoutMs=20000 status=${QingLinkClient.lastStatus}",
                )
            }
            autoMirrorHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        virtualInstance = intent?.hasExtra(EXTRA_DISPLAY_ID) == true
        // Phone UI is portrait (comfortable launcher); only the head-unit copy is landscape.
        requestedOrientation = if (virtualInstance) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        Diag.log.info("Sandbox", "SANDBOX_INSTANCE virtual=$virtualInstance orientation=${if (virtualInstance) "landscape" else "portrait"}")
        if (virtualInstance) {
            // This instance is the launcher rendered on the isolated display for the head unit.
            // No phone-side side effects (overlays, orientation, auto-connect).
            setContent {
                MaterialTheme(colorScheme = SandboxColors) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        SandboxRoot(onVirtualDisplay = true)
                    }
                }
            }
            return
        }
        // Recovery migration for 1.15.0/1.15.1: the old forced-landscape preference could
        // leave the activity portrait. From 1.15.3 the sandbox itself is landscape again.
        val prefs = getSharedPreferences("sandbox_prefs", MODE_PRIVATE)
        if (!prefs.getBoolean("recovery_1152", false)) {
            SandboxStore.setForceLandscape(this, false)
            if (prefs.getBoolean("orientation_saved", false)) restoreOrientationIfSaved()
            prefs.edit().putBoolean("recovery_1152", true).apply()
        }
        // 1.16.2 migration: forced device-wide landscape is obsolete now that the phone
        // sandbox is portrait and head-unit apps render on their own landscape display.
        if (!prefs.getBoolean("migration_1162_portrait", false)) {
            prefs.edit().putBoolean("migration_1162_portrait", true).apply()
            if (SandboxStore.forceLandscape(this) || prefs.getBoolean("orientation_saved", false)) {
                SandboxStore.setForceLandscape(this, false)
                restoreOrientationIfSaved()
                Diag.log.info("Sandbox", "ORIENTATION_MIGRATION_1162 forcedLandscape=false phone=portrait")
            }
        }
        Diag.log.info("Sandbox", "SANDBOX_MODE phone=portrait headUnit=landscape")
        Diag.log.info("Sandbox", "SHIZUKU_AVAILABLE ${ShizukuSupport.isAvailable()}")
        Diag.log.info("Sandbox", "SHIZUKU_PERMISSION granted=${ShizukuSupport.hasPermission()}")
        Diag.log.info("Sandbox", "ISOLATION_ENABLED ${SandboxStore.isolation(this)}")
        if (ShizukuSupport.isAvailable()) {
            ShizukuSupport.addPermissionListener(shizukuListener)
            if (ShizukuSupport.hasPermission()) {
                applyShizukuLetterbox()
            } else {
                Diag.log.info("Sandbox", "SHIZUKU_PERMISSION_REQUEST")
                ShizukuSupport.requestPermission()
            }
        }
        MirrorTouchService.setSandboxOverlay(true)
        requestRuntimePermissionsIfNeeded()
        autoMirrorHandler.post(autoMirrorCheck)
        setContent {
            MaterialTheme(colorScheme = SandboxColors) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    SandboxRoot()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (virtualInstance) return
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_BLUETOOTH_TRIGGER, false)) {
            Diag.log.info("Sandbox", "BLUETOOTH_TRIGGER_INTENT connected=${QingLinkClient.connected}")
            maybeAutoConnect("bluetooth")
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val relevant = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> listOf(
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
            else -> listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.RECORD_AUDIO,
            )
        }
        val state = relevant.joinToString(",") { permission ->
            "$permission=${ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED}"
        }
        Diag.log.info("Permissions", "PERMISSION_STATE $state")
        val needed = relevant.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            Diag.log.info("Permissions", "PERMISSION_REQUEST all_granted=true")
        } else {
            Diag.log.info("Permissions", "PERMISSION_REQUEST needed=${needed.joinToString(",")}")
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    fun maybeAutoConnect(reason: String) {
        if (reason != "reconnect") userStopped = false
        val target = WifiTargetStore.load(this)
        if (target == null) {
            if (reason != "startup") {
                Diag.log.info("Sandbox", "AUTO_CONNECT_RESULT reason=$reason connected=false detail=no-target")
            }
            return
        }
        if (reason == "startup" && !SandboxStore.autoConnect(this)) {
            Diag.log.info("Sandbox", "AUTO_CONNECT_SKIPPED reason=startup disabled=true")
            return
        }
        if (QingLinkClient.connected) {
            if (reason == "bluetooth" && !QingLinkClient.mirroring) {
                autoConnectReason = "bluetooth"
                autoMirrorPending = true
                Diag.log.info("Sandbox", "AUTO_CONNECT_ALREADY_CONNECTED reason=bluetooth mirrorRequested=true")
            }
            return
        }
        if (reason != "reconnect") {
            reconnectAttempts = 0
            nextReconnectAt = 0L
        }
        autoConnectReason = reason
        autoConnectAt = SystemClock.elapsedRealtime()
        autoConnectTimeoutLogged = false
        autoMirrorPending = true
        val wifi = getSystemService(WifiManager::class.java)
        if (wifi != null && !wifi.isWifiEnabled && SandboxIsolation.isShizukuReady()) {
            // After a drop HyperOS may leave Wi-Fi off. Turn it on through Shizuku and only
            // then start Wi-Fi Direct discovery.
            Diag.log.info("Sandbox", "AUTO_CONNECT_WIFI_OFF reason=$reason enabling=true")
            wifiEnableInFlight = true
            Thread({
                val res = ShizukuSupport.exec("svc wifi enable")
                var waited = 0
                while (waited < 10_000 && !wifi.isWifiEnabled) {
                    try {
                        Thread.sleep(300)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    waited += 300
                }
                Diag.log.info(
                    "Sandbox",
                    "AUTO_CONNECT_WIFI_OFF_ENABLED exit=${res?.first} enabled=${wifi.isWifiEnabled} waitedMs=$waited",
                )
                autoMirrorHandler.post {
                    wifiEnableInFlight = false
                    if (!isFinishing && !QingLinkClient.connected) {
                        autoConnectAt = SystemClock.elapsedRealtime()
                        QingLinkClient.connectWifiDirectStored(this)
                    }
                }
            }, "auto-enable-wifi").start()
            return
        }
        wifiEnableInFlight = false
        Diag.log.info("Sandbox", "AUTO_CONNECT_START reason=$reason target=${target.name}")
        QingLinkClient.connectWifiDirectStored(this)
    }

    fun requestMirrorFromUi() {
        if (QingLinkClient.mirroring) {
            LinkService.stopQingLinkMirror(applicationContext)
            return
        }
        if (!QingLinkClient.connected) {
            autoMirrorPending = true
            maybeAutoConnect("mirror")
            return
        }
        autoMirrorPending = false
        launchMirrorConsent()
    }

    /**
     * 1.18.0 STOP button (Jetta Link 0.8.1 behaviour): stop the active connection/mirror and
     * cancel every scheduled auto-reconnect or pending consent prompt.
     */
    fun stopConnectionFromUi() {
        userStopped = true
        autoMirrorPending = false
        nextReconnectAt = 0L
        reconnectAttempts = 0
        autoConnectTimeoutLogged = true
        Diag.log.info(
            "Sandbox",
            "USER_STOP requested connected=${QingLinkClient.connected} mirroring=${QingLinkClient.mirroring} " +
                "attempt=${QingLinkClient.attemptInProgress}",
        )
        runCatching { QingLinkClient.disconnect() }
            .onSuccess { Diag.log.info("Sandbox", "USER_STOP reconnectCancelled=true") }
            .onFailure { Diag.log.warn("Sandbox", "USER_STOP_ERROR ${it.javaClass.simpleName}: ${it.message}") }
        runCatching { MirrorTouchService.setSandboxOverlay(false) }
    }

    private fun launchMirrorConsent() {
        if (!QingLinkClient.connected) {
            autoMirrorPending = true
            maybeAutoConnect("mirror")
            return
        }
        if (QingLinkMirror.simpleSurfaceTest) {
            Diag.log.info("Sandbox", "MIRROR_START mode=simple-surface")
            QingLinkMirror.beginSimpleSurfaceTest()
            return
        }
        // 1.19.0 car-UI is the main mode. In isolation mode the video is rendered by our own
        // VirtualDisplay, so MediaProjection consent (and AudioRouteMute) is not needed.
        val isolationEnabled = SandboxStore.isolation(this)
        val shizukuReady = SandboxIsolation.isShizukuReady()
        if (SandboxStore.legacyMirror(this)) {
            Diag.log.info("Sandbox", "PROJECTION_LEGACY_REQUESTED isolation=$isolationEnabled shizuku=$shizukuReady")
        } else if (isolationEnabled && shizukuReady) {
            autoMirrorPending = false
            Diag.log.info("Sandbox", "CAR_UI_START requested=true mode=isolation noProjection=true")
            LinkService.startQingLinkIsolated(applicationContext)
            return
        } else {
            autoMirrorPending = false
            mirrorConsentInFlight = false
            Diag.log.warn(
                "Sandbox",
                "CAR_UI_UNAVAILABLE isolation=$isolationEnabled shizuku=$shizukuReady legacy=false " +
                    "hint=enable-isolation-shizuku-or-legacy-setting",
            )
            Toast.makeText(
                this,
                "Car-UI недоступен: включите изоляцию и Shizuku. Зеркало экрана — в настройках как устаревший режим.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        if (mirrorConsentInFlight) {
            Diag.log.info("Sandbox", "MIRROR_CONSENT_SKIP inFlight=true")
            return
        }
        Diag.log.info("Sandbox", "MIRROR_CONSENT_REQUEST")
        val manager = getSystemService(MediaProjectionManager::class.java)
        mirrorConsentInFlight = true
        try {
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        } catch (t: Throwable) {
            mirrorConsentInFlight = false
            throw t
        }
    }

    override fun onResume() {
        super.onResume()
        if (virtualInstance) return
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        MirrorTouchService.setSandboxOverlay(true)
        applyShizukuLetterbox()
        if (!startupAutoConnectAttempted) {
            startupAutoConnectAttempted = true
            runCatching {
                maybeAutoConnect(
                    if (intent?.getBooleanExtra(EXTRA_BLUETOOTH_TRIGGER, false) == true) "bluetooth" else "startup",
                )
            }.onFailure {
                Diag.log.warn("Sandbox", "AUTO_CONNECT_START_ERROR ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    override fun onDestroy() {
        if (virtualInstance) {
            if (isFinishing) SandboxIsolation.onVirtualHomeDestroyed()
            super.onDestroy()
            return
        }
        if (!virtualInstance && isFinishing) {
            autoMirrorHandler.removeCallbacksAndMessages(null)
            autoMirrorPending = false
            ShizukuSupport.removePermissionListener(shizukuListener)
            if (isFinishing) restoreShizukuLetterbox()
            MirrorTouchService.setSandboxOverlay(false)
            restoreOrientationIfSaved()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_BLUETOOTH_TRIGGER = "bluetooth_trigger"
        const val EXTRA_DISPLAY_ID = "virtual_display_id"
        private const val RECONNECT_DELAY_MS = 8_000L
        private const val RECONNECT_RETRY_MS = 20_000L
        private const val MAX_RECONNECT_ATTEMPTS = 6
    }

    /** Called from settings when the Bluetooth trigger is enabled. */
    fun requestBluetoothPermissions() {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    fun applyForceLandscapeIfNeeded() {
        if (!SandboxStore.forceLandscape(this)) return
        if (!Settings.System.canWrite(this)) {
            Diag.log.warn("Sandbox", "SANDBOX_FORCE_LANDSCAPE no WRITE_SETTINGS permission")
            return
        }
        val prefs = getSharedPreferences("sandbox_prefs", MODE_PRIVATE)
        if (!prefs.getBoolean("orientation_saved", false)) {
            val auto = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1)
            val rotation = Settings.System.getInt(
                contentResolver,
                Settings.System.USER_ROTATION,
                Surface.ROTATION_0,
            )
            prefs.edit()
                .putBoolean("orientation_saved", true)
                .putInt("prev_auto_rotation", auto)
                .putInt("prev_user_rotation", rotation)
                .apply()
        }
        runCatching {
            Settings.System.putInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(contentResolver, Settings.System.USER_ROTATION, Surface.ROTATION_90)
            Diag.log.info("Sandbox", "SANDBOX_ORIENTATION=landscape forced=true")
        }.onFailure { Diag.log.warn("Sandbox", "SANDBOX_ORIENTATION_ERROR ${it.message}") }
    }

    fun applyShizukuLetterbox() {
        if (!ShizukuSupport.isAvailable() || !ShizukuSupport.hasPermission()) {
            Diag.log.info("Sandbox", "SHIZUKU_LETTERBOX_WAIT permission=false")
            return
        }
        val target = "0.0"
        if (letterboxApplied == target) return
        Thread({
            // Modern AOSP (Android 15+) uses multiplier 0..1 for the window center:
            // 0.0 = pinned to the left edge, 0.5 = centered. Older "--position" is not valid.
            val result = ShizukuSupport.exec("wm set-letterbox-style --horizontalPositionMultiplier $target")
            val output = result?.second.orEmpty().replace('\n', ' ')
            val ok = result != null && result.first == 0 &&
                !output.contains("Error", ignoreCase = true) &&
                !output.contains("Exception", ignoreCase = true)
            if (ok) {
                letterboxApplied = target
                Diag.log.info(
                    "Sandbox",
                    "SHIZUKU_LETTERBOX_APPLIED horizontalPositionMultiplier=$target exit=${result?.first} output=${output.take(160)}",
                )
            } else {
                Diag.log.warn(
                    "Sandbox",
                    "SHIZUKU_LETTERBOX_FAILED horizontalPositionMultiplier=$target exit=${result?.first} output=${output.take(300)}",
                )
            }
        }, "shizuku-letterbox").start()
    }

    fun restoreShizukuLetterbox() {
        if (!ShizukuSupport.isAvailable() || !ShizukuSupport.hasPermission()) return
        Thread({
            val result = ShizukuSupport.exec("wm set-letterbox-style --horizontalPositionMultiplier 0.5")
            val output = result?.second.orEmpty().replace('\n', ' ')
            val ok = result != null && result.first == 0 &&
                !output.contains("Error", ignoreCase = true) &&
                !output.contains("Exception", ignoreCase = true)
            Diag.log.info(
                "Sandbox",
                "SHIZUKU_LETTERBOX_RESTORED ok=$ok exit=${result?.first} output=${output.take(160)}",
            )
        }, "shizuku-letterbox-restore").start()
    }

    fun restoreOrientationIfSaved() {
        val prefs = getSharedPreferences("sandbox_prefs", MODE_PRIVATE)
        if (!prefs.getBoolean("orientation_saved", false)) return
        if (Settings.System.canWrite(this)) {
            val auto = prefs.getInt("prev_auto_rotation", 1)
            val rotation = prefs.getInt("prev_user_rotation", Surface.ROTATION_0)
            runCatching {
                Settings.System.putInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, auto)
                Settings.System.putInt(contentResolver, Settings.System.USER_ROTATION, rotation)
                Diag.log.info("Sandbox", "SANDBOX_ORIENTATION=restored")
            }
        }
        prefs.edit().remove("orientation_saved").apply()
    }
}

private val SandboxColors = darkColorScheme(
    primary = Color(0xFF4DA3FF),
    onPrimary = Color(0xFF04121F),
    background = Color(0xFF121317),
    surface = Color(0xFF1B1D23),
)

@Composable
private fun SandboxRoot(onVirtualDisplay: Boolean = false) {
    val context = LocalContext.current
    val activity = context as? SandboxActivity
    var showPicker by remember { mutableStateOf(false) }
    var showFace by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showSound by remember { mutableStateOf(false) }
    var showDisplay by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf(SandboxStore.load(context)) }
    var installed by remember { mutableStateOf<List<SandboxApp>>(emptyList()) }
    var filter by remember { mutableStateOf("") }
    var forceLandscape by remember { mutableStateOf(SandboxStore.forceLandscape(context)) }
    var autoConnect by remember { mutableStateOf(SandboxStore.autoConnect(context)) }
    var muteAudio by remember { mutableStateOf(SandboxStore.muteAudio(context)) }
    var dimScreen by remember { mutableStateOf(SandboxStore.dimScreen(context)) }
    var isolation by remember { mutableStateOf(SandboxStore.isolation(context)) }
    var legacyMirror by remember { mutableStateOf(SandboxStore.legacyMirror(context)) }
    var navOnLeft by remember { mutableStateOf(SandboxStore.navOnLeft(context)) }
    var navFraction by remember { mutableStateOf(SandboxStore.navWidthFraction(context)) }
    var btTrigger by remember { mutableStateOf(SandboxStore.bluetoothTrigger(context)) }
    var btMac by remember { mutableStateOf(SandboxStore.bluetoothDeviceMac(context)) }
    var btName by remember { mutableStateOf(SandboxStore.bluetoothDeviceName(context)) }
    var btDevices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    val session by produceState(initialValue = QingLinkMirror.activeCarDisplay to QingLinkMirror.carAudioRequested) {
        while (true) {
            value = QingLinkMirror.activeCarDisplay to QingLinkMirror.carAudioRequested
            delay(500)
        }
    }

    LaunchedEffect(showSettings) {
        while (showSettings) {
            btDevices = withContext(Dispatchers.IO) { loadBondedBluetoothDevices(context) }
            delay(1500)
        }
    }
    val shizukuAvailable by produceState(initialValue = ShizukuSupport.isAvailable()) {
        while (true) {
            value = ShizukuSupport.isAvailable()
            delay(700)
        }
    }
    val shizukuGranted by produceState(initialValue = ShizukuSupport.hasPermission()) {
        while (true) {
            value = ShizukuSupport.hasPermission()
            delay(700)
        }
    }
    val mirroring by produceState(initialValue = QingLinkClient.mirroring) {
        while (true) {
            value = QingLinkClient.mirroring
            delay(500)
        }
    }
    val sessionBusy by produceState(
        initialValue = QingLinkClient.connected || QingLinkClient.mirroring || QingLinkClient.attemptInProgress,
    ) {
        while (true) {
            value = QingLinkClient.connected || QingLinkClient.mirroring || QingLinkClient.attemptInProgress
            delay(400)
        }
    }
    val touchEnabled by produceState(initialValue = MirrorTouchService.isEnabled) {
        while (true) {
            value = MirrorTouchService.isEnabled
            delay(500)
        }
    }
    var status by remember { mutableStateOf<String?>(null) }

    fun launch(app: SandboxApp) {
        if (SandboxIsolation.launch(context, app)) {
            Diag.log.info("Sandbox", "SANDBOX_LAUNCH_ISOLATED_OK pkg=${app.packageName} display=${SandboxIsolation.displayId}")
            status = "Открыто на экране ГУ: ${app.label}"
            return
        }
        if (SandboxStore.isolation(context)) {
            Diag.log.warn("Sandbox", "SANDBOX_LAUNCH_FALLBACK pkg=${app.packageName} display=${SandboxIsolation.displayId} ready=${SandboxIsolation.isShizukuReady()}")
        }
        val intent = context.packageManager.getLaunchIntentForPackage(app.packageName)
        if (intent == null) {
            Diag.log.warn("Sandbox", "SANDBOX_LAUNCH_FAILED pkg=${app.packageName} no-launch-intent")
            status = "Не удалось запустить ${app.label}"
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { context.startActivity(intent) }
            .onSuccess {
                Diag.log.info("Sandbox", "SANDBOX_LAUNCH pkg=${app.packageName}")
                MirrorTouchService.setSandboxOverlay(true)
            }
            .onFailure {
                Diag.log.warn("Sandbox", "SANDBOX_LAUNCH_FAILED pkg=${app.packageName} ${it.message}")
                status = "Не удалось запустить ${app.label}: ${it.message}"
            }
    }

    fun toggleForceLandscape(enabled: Boolean) {
        if (enabled && !Settings.System.canWrite(context)) {
            SandboxStore.setForceLandscape(context, false)
            forceLandscape = false
            Toast.makeText(context, "Разрешите изменение системных настроек", Toast.LENGTH_LONG).show()
            val uri = Uri.parse("package:${context.packageName}")
            runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, uri))
            }.onFailure {
                context.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
            return
        }
        SandboxStore.setForceLandscape(context, enabled)
        forceLandscape = enabled
        if (enabled) {
            activity?.applyForceLandscapeIfNeeded()
            Diag.log.info("Sandbox", "SANDBOX_ORIENTATION=landscape forced=true")
        } else {
            activity?.restoreOrientationIfSaved()
            Diag.log.info("Sandbox", "SANDBOX_ORIENTATION=system")
        }
        activity?.applyShizukuLetterbox()
    }

    LaunchedEffect(showPicker) {
        if (showPicker) {
            installed = withContext(Dispatchers.IO) { loadInstalledApps(context) }
        }
    }

    val phoneCasting = !onVirtualDisplay && activity != null && session.first >= 0
    var blackScreen by remember(session.first) { mutableStateOf(false) }
    if (blackScreen && phoneCasting && dimScreen) {
        BlackPhoneScreen { blackScreen = false }
        return
    }
    if (showFace) {
        CarFacePreview(onBack = { showFace = false })
    } else if (showSettings) {
        SandboxSettingsScreen(
            autoConnect = autoConnect,
            muteAudio = muteAudio,
            dimScreen = dimScreen,
            forceLandscape = forceLandscape,
            isolation = isolation,
            legacyMirror = legacyMirror,
            navOnLeft = navOnLeft,
            navFraction = navFraction,
            shizukuAvailable = shizukuAvailable,
            shizukuGranted = shizukuGranted,
            onAutoConnect = {
                autoConnect = it
                SandboxStore.setAutoConnect(context, it)
            },
            onMuteAudio = {
                muteAudio = it
                SandboxStore.setMuteAudio(context, it)
            },
            onDimScreen = {
                dimScreen = it
                SandboxStore.setDimScreen(context, it)
                LinkService.refreshPowerPolicy(context)
            },
            onForceLandscape = { toggleForceLandscape(it) },
            onIsolation = {
                isolation = it
                SandboxStore.setIsolation(context, it)
                if (it) {
                    legacyMirror = false
                    SandboxStore.setLegacyMirror(context, false)
                }
                Diag.log.info(
                    "Sandbox",
                    "ISOLATION_SET enabled=$it shizukuAvailable=$shizukuAvailable shizukuGranted=$shizukuGranted displayId=${SandboxIsolation.displayId}",
                )
                if (it && (!shizukuAvailable || !shizukuGranted)) {
                    status = "Для изоляции нужен Shizuku с разрешением; приложения пока запускаются на основном экране."
                }
            },
            onLegacyMirror = { enabled ->
                legacyMirror = enabled
                SandboxStore.setLegacyMirror(context, enabled)
                // Legacy mirror and car-UI isolation are mutually exclusive.
                isolation = !enabled
                SandboxStore.setIsolation(context, !enabled)
                Diag.log.info(
                    "Sandbox",
                    if (enabled) "PROJECTION_LEGACY_REQUESTED setting=enabled warning=media-projection-consent-required"
                    else "CAR_UI_MODE selected=true legacy=false",
                )
            },
            onNavOnLeft = { enabled ->
                navOnLeft = enabled
                SandboxStore.setNavOnLeft(context, enabled)
                Diag.log.info("Sandbox", "CAR_LAYOUT nav=2/3 side=${if (enabled) "left" else "right"} second=1/3")
            },
            onNavFraction = { value ->
                navFraction = value
                SandboxStore.setNavWidthFraction(context, value)
                Diag.log.info("Sandbox", "CAR_LAYOUT_NAV_WIDTH fraction=${"%.2f".format(value)}")
            },
            onCloseApps = { SandboxIsolation.closeAllSlots(context) },
            onShizuku = {
                if (!shizukuAvailable) {
                    ShizukuSupport.openManager(context)
                } else if (!shizukuGranted) {
                    ShizukuSupport.requestPermission()
                } else {
                    ShizukuSupport.openManager(context)
                }
            },
            bluetoothTrigger = btTrigger,
            bluetoothMac = btMac,
            bluetoothName = btName,
            bluetoothDevices = btDevices,
            onBluetoothTrigger = { enabled ->
                btTrigger = enabled
                SandboxStore.setBluetoothTrigger(context, enabled)
                Diag.log.info("Bluetooth", "BLUETOOTH_TRIGGER_SET enabled=$enabled")
                if (enabled) activity?.requestBluetoothPermissions()
            },
            onSelectBluetoothDevice = { mac, name ->
                btMac = mac
                btName = name
                btTrigger = true
                SandboxStore.setBluetoothDevice(context, mac, name)
                // Selecting the head unit also arms the trigger: one less non-obvious switch.
                SandboxStore.setBluetoothTrigger(context, true)
                Diag.log.info("Bluetooth", "BLUETOOTH_DEVICE_SELECTED name=$name mac=$mac")
                Diag.log.info("Bluetooth", "BLUETOOTH_TRIGGER_SET enabled=true reason=device-selected mac=$mac")
                activity?.requestBluetoothPermissions()
            },
            onTestBluetooth = {
                BluetoothTriggerReceiver.triggerNow(context, btName.ifBlank { "test" }, "test-button")
            },
            onBack = { showSettings = false },
        )
    } else if (showPicker) {
        PickerScreen(
            apps = apps,
            installed = installed,
            filter = filter,
            onFilterChange = { filter = it },
            onToggle = { app ->
                val current = apps.toMutableList()
                val existing = current.indexOfFirst { it.packageName == app.packageName }
                if (existing >= 0) {
                    current.removeAt(existing)
                } else {
                    current.add(app)
                }
                apps = current
                SandboxStore.save(context, current)
            },
            onBack = { showPicker = false },
            onDone = { showPicker = false },
        )
    } else if (showSound) {
        SoundScreen(
            canCapture = phoneCasting && Build.VERSION.SDK_INT >= 29,
            requested = session.second,
            onAudio = {
                if (QingLinkMirror.carAudioRequested) QingLinkMirror.stopCarAudio()
                else activity?.requestCarAudio()
            },
            legacyMirror = legacyMirror,
            onLegacyMirror = { enabled ->
                legacyMirror = enabled
                SandboxStore.setLegacyMirror(context, enabled)
                isolation = !enabled
                SandboxStore.setIsolation(context, !enabled)
            },
            onOpenBluetooth = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
            onBack = { showSound = false },
        )
    } else if (showDisplay) {
        DisplayPowerScreen(
            canBlank = phoneCasting,
            onBlank = { blackScreen = true },
            dimScreen = dimScreen,
            onDimScreen = { dimScreen = it; SandboxStore.setDimScreen(context, it); LinkService.refreshPowerPolicy(context) },
            forceLandscape = forceLandscape,
            onForceLandscape = { toggleForceLandscape(it) },
            onOpenBattery = { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
            onOpenShizuku = { ShizukuSupport.openManager(context) },
            onBack = { showDisplay = false },
        )
    } else {
        val isConnected = QingLinkClient.connected
        val isBusy = QingLinkClient.attemptInProgress
        val hasError = !isConnected && !isBusy && (status?.contains("Не удалось", true) == true || status?.contains("ошиб", true) == true)
        JettaChromeHome(
            connected = isConnected,
            attemptInProgress = isBusy,
            error = hasError,
            onLetter = { letter, action ->
                Diag.log.info("UI", "UI_LETTER_TAP letter=$letter action=$action")
                when (action) {
                    "connect" -> if (isBusy || isConnected || mirroring) activity?.stopConnectionFromUi() else activity?.requestMirrorFromUi()
                    "apps" -> { Diag.log.info("UI", "UI_SCREEN_OPEN name=apps"); showPicker = true }
                    "settings" -> { Diag.log.info("UI", "UI_SCREEN_OPEN name=settings"); showSettings = true }
                    "sound" -> { Diag.log.info("UI", "UI_SCREEN_OPEN name=sound"); showSound = true }
                    "display" -> { Diag.log.info("UI", "UI_SCREEN_OPEN name=display"); showDisplay = true }
                }
            },
        )
    }
}

/* 1.26.0: JETTA VS7 «Eurostile-хром» — реальные глифы Michroma, фаска, хром и волна блика. */
private enum class ChromeLogoState { Off, Linking, On, Error }

private val CHROME_OFF_STOPS = intArrayOf(
    0xFF2A313B.toInt(), 0xFF20262E.toInt(), 0xFF1A1D22.toInt(), 0xFF15181E.toInt(),
    0xFF1A1D22.toInt(), 0xFF171B21.toInt(), 0xFF101318.toInt(),
)
private val CHROME_ON_STOPS = intArrayOf(
    0xFFD1D7DE.toInt(), 0xFFEFF2F6.toInt(), 0xFFB2BEC8.toInt(), 0xFF566270.toInt(),
    0xFFBFC9D2.toInt(), 0xFFD6DCE2.toInt(), 0xFF8E9AA6.toInt(),
)
private val CHROME_ERROR_STOPS = intArrayOf(
    0xFF6E242B.toInt(), 0xFF4E181D.toInt(), 0xFF3A1114.toInt(), 0xFF2A0C10.toInt(),
    0xFF3A1114.toInt(), 0xFF300E12.toInt(), 0xFF200A0D.toInt(),
)
private val CHROME_STOP_POS = floatArrayOf(0f, 0.18f, 0.42f, 0.5f, 0.58f, 0.82f, 1f)

private fun chromeStops(state: ChromeLogoState): IntArray = when (state) {
    ChromeLogoState.On -> CHROME_ON_STOPS
    ChromeLogoState.Error -> CHROME_ERROR_STOPS
    else -> CHROME_OFF_STOPS
}

private fun chromeField(state: ChromeLogoState): Color = when (state) {
    ChromeLogoState.On -> Color(0xFF0F1216)
    ChromeLogoState.Error -> Color(0xFF150A0C)
    else -> Color(0xFF101318)
}

private fun chromeHi(state: ChromeLogoState): Color = when (state) {
    ChromeLogoState.On -> Color(0xFFFFFFFF)
    ChromeLogoState.Error -> Color(0xFFFF9A9E)
    ChromeLogoState.Linking -> Color(0xFFCBD6E0)
    ChromeLogoState.Off -> Color(0xFF39424E)
}

private fun chromeLo(state: ChromeLogoState): Color = when (state) {
    ChromeLogoState.On -> Color(0xFF46505C)
    ChromeLogoState.Error -> Color(0xFF160607)
    ChromeLogoState.Linking -> Color(0xFF070A0F)
    ChromeLogoState.Off -> Color(0xFF04060A)
}

@Composable
private fun JettaChromeHome(
    connected: Boolean,
    attemptInProgress: Boolean,
    error: Boolean,
    onLetter: (String, String) -> Unit,
) {
    var errorFlash by remember { mutableStateOf(false) }
    LaunchedEffect(error) {
        if (error) {
            errorFlash = true
            delay(2600)
            errorFlash = false
        }
    }
    val state = when {
        errorFlash -> ChromeLogoState.Error
        attemptInProgress -> ChromeLogoState.Linking
        connected -> ChromeLogoState.On
        else -> ChromeLogoState.Off
    }
    LaunchedEffect(connected, attemptInProgress, error) {
        Diag.log.info("UI", "UI_STATUS_STATE connected=$connected attempt=$attemptInProgress error=$error")
    }
    LaunchedEffect(state) {
        Diag.log.info("UI", "UI_CHROME_STATE state=${state.name}")
    }
    val inf = rememberInfiniteTransition(label = "jetta-chrome")
    val linkPos by inf.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart),
        label = "chrome-link-sweep",
    )
    val glint by inf.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(7000, easing = LinearEasing), RepeatMode.Restart),
        label = "chrome-on-glint",
    )
    val pulse by inf.animateFloat(
        0.55f, 1f,
        infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Reverse),
        label = "chrome-link-pulse",
    )
    val strips = listOf(
        "J" to "connect", "E" to "apps", "T" to "settings", "T" to "sound", "A" to "display",
    )
    Column(modifier = Modifier.fillMaxSize().background(Color(0xFF0B0D11))) {
        strips.forEachIndexed { index, (letter, action) ->
            val linkPhase = (linkPos + index * 0.09f).let { it - kotlin.math.floor(it) }
            val glintPhase = (glint + index * 0.04f).let { it - kotlin.math.floor(it) }
            val glintPart = (glintPhase / 0.2142857f).coerceIn(0f, 1f)
            val glintAlpha = if (glintPhase < 0.2142857f) {
                (1f - kotlin.math.abs(glintPart - 0.5f) * 2f).coerceIn(0f, 1f) * 0.17f
            } else 0f
            val sweepAlpha = when (state) {
                ChromeLogoState.Linking -> 0.72f * pulse
                ChromeLogoState.On -> glintAlpha
                else -> 0f
            }
            val sweepPhase = if (state == ChromeLogoState.Linking) linkPhase else glintPart
            ChromeLogoStrip(
                letter = letter,
                state = state,
                sweep = sweepPhase,
                sweepAlpha = sweepAlpha,
                hiPulse = pulse,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                onClick = { onLetter(letter, action) },
            )
        }
    }
}

@Composable
private fun ChromeLogoStrip(
    letter: String,
    state: ChromeLogoState,
    sweep: Float,
    sweepAlpha: Float,
    hiPulse: Float,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val typeface = remember {
        runCatching { Typeface.createFromAsset(context.assets, "michroma.ttf") }.getOrElse { Typeface.DEFAULT_BOLD }
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val glyphScale by animateFloatAsState(if (pressed) 0.982f else 1f, tween(120), label = "logo-press")
    val targetStops = chromeStops(state)
    val c0 by animateColorAsState(Color(targetStops[0]), tween(600), label = "chrome-c0")
    val c1 by animateColorAsState(Color(targetStops[1]), tween(600), label = "chrome-c1")
    val c2 by animateColorAsState(Color(targetStops[2]), tween(600), label = "chrome-c2")
    val c3 by animateColorAsState(Color(targetStops[3]), tween(600), label = "chrome-c3")
    val c4 by animateColorAsState(Color(targetStops[4]), tween(600), label = "chrome-c4")
    val c5 by animateColorAsState(Color(targetStops[5]), tween(600), label = "chrome-c5")
    val c6 by animateColorAsState(Color(targetStops[6]), tween(600), label = "chrome-c6")
    val field by animateColorAsState(chromeField(state), tween(600), label = "chrome-field")
    val hiColor by animateColorAsState(chromeHi(state), tween(600), label = "chrome-hi")
    val loColor by animateColorAsState(chromeLo(state), tween(600), label = "chrome-lo")
    val hiAlpha by animateFloatAsState(
        when (state) {
            ChromeLogoState.Off -> 0.55f
            ChromeLogoState.Linking -> 0.85f * hiPulse
            ChromeLogoState.On -> 0.91f
            ChromeLogoState.Error -> 0.8f
        },
        tween(600),
        label = "chrome-hi-alpha",
    )
    val facePaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val hiPaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val loPaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val edgePaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val pathPaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val brushPaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val sweepPaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val faceColors = intArrayOf(c0.toArgb(), c1.toArgb(), c2.toArgb(), c3.toArgb(), c4.toArgb(), c5.toArgb(), c6.toArgb())
    Canvas(
        modifier = modifier.clickable(
            interactionSource = interaction,
            indication = LocalIndication.current,
            role = Role.Button,
            onClick = onClick,
        ),
    ) {
        drawRect(field)
        drawIntoCanvas { composeCanvas ->
            val canvas = composeCanvas.nativeCanvas
            val w = size.width
            val h = size.height
            val fs = h * 0.885f
            val capHeight = fs * 0.72f
            val baseline = h * 0.5f + capHeight * 0.5f
            val cx = w * 0.5f
            val bevel = (1.5f + 0.55f * 7f) * (fs / 150f)
            facePaint.typeface = typeface
            facePaint.textSize = fs
            facePaint.textAlign = AndroidPaint.Align.CENTER
            facePaint.style = AndroidPaint.Style.FILL
            hiPaint.typeface = typeface
            hiPaint.textSize = fs
            hiPaint.textAlign = AndroidPaint.Align.CENTER
            hiPaint.style = AndroidPaint.Style.FILL
            hiPaint.color = hiColor.copy(alpha = hiAlpha.coerceIn(0f, 1f)).toArgb()
            loPaint.typeface = typeface
            loPaint.textSize = fs
            loPaint.textAlign = AndroidPaint.Align.CENTER
            loPaint.style = AndroidPaint.Style.FILL
            loPaint.color = loColor.toArgb()
            edgePaint.typeface = typeface
            edgePaint.textSize = fs
            edgePaint.textAlign = AndroidPaint.Align.CENTER
            edgePaint.style = AndroidPaint.Style.STROKE
            edgePaint.strokeWidth = (1.2f * density).coerceAtLeast(1f)
            edgePaint.color = 0x800A0D12.toInt()
            canvas.save()
            canvas.scale(glyphScale, glyphScale, cx, h * 0.5f)
            canvas.drawText(letter, 0, 1, cx - bevel, baseline - bevel, hiPaint)
            canvas.drawText(letter, 0, 1, cx + bevel, baseline + bevel, loPaint)
            facePaint.shader = LinearGradient(
                0f, baseline - capHeight, 0f, baseline,
                faceColors, CHROME_STOP_POS, Shader.TileMode.CLAMP,
            )
            canvas.drawText(letter, 0, 1, cx, baseline, facePaint)
            canvas.drawText(letter, 0, 1, cx, baseline, edgePaint)
            pathPaint.typeface = typeface
            pathPaint.textSize = fs
            pathPaint.textAlign = AndroidPaint.Align.LEFT
            pathPaint.style = AndroidPaint.Style.FILL
            val glyphPath = Path()
            val textWidth = pathPaint.measureText(letter)
            pathPaint.getTextPath(letter, 0, 1, cx - textWidth * 0.5f, baseline, glyphPath)
            canvas.save()
            canvas.clipPath(glyphPath)
            // Тонкий горизонтальный брашинг, как текстура шлифованной стали.
            brushPaint.style = AndroidPaint.Style.STROKE
            brushPaint.strokeWidth = (h * 0.0035f).coerceAtLeast(0.7f)
            brushPaint.color = 0x12FFFFFF
            var lineY = baseline - capHeight
            while (lineY <= baseline) {
                canvas.drawLine(cx - w * 0.44f, lineY, cx + w * 0.44f, lineY, brushPaint)
                lineY += h * 0.018f
            }
            if (sweepAlpha > 0.001f) {
                val centerX = -w * 0.6f + sweep * w * 2.2f
                val halfBand = w * 0.25f
                val sweepShader = LinearGradient(
                    centerX - halfBand, baseline - capHeight,
                    centerX + halfBand, baseline + capHeight * 0.3f,
                    intArrayOf(0x00F2F8FF, 0xFFF2F8FF.toInt(), 0x00F2F8FF),
                    floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
                )
                sweepPaint.shader = sweepShader
                sweepPaint.alpha = (sweepAlpha.coerceIn(0f, 1f) * 255f).toInt()
                canvas.drawRect(0f, baseline - capHeight * 1.2f, w, baseline + capHeight * 0.3f, sweepPaint)
            }
            canvas.restore()
            canvas.restore()
        }
    }
}

@Composable
private fun StatusDot(label: String, active: Boolean, activeColor: Color, idleColor: Color = Color(0xFF586A86)) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(
            modifier = Modifier
                .size(11.dp)
                .background(if (active) activeColor else idleColor, androidx.compose.foundation.shape.CircleShape),
        )
        Text(label, color = Color(0xFF93A7CC), fontSize = 10.sp)
    }
}

@Composable
private fun JettaLogoHome(
    connected: Boolean,
    attemptInProgress: Boolean,
    error: Boolean,
    shizukuOk: Boolean,
    a2dp: Boolean,
    appsCount: Int,
    onLetter: (String, String) -> Unit,
    onQr: () -> Unit,
    onDiagnostics: () -> Unit,
) {
    val bg by animateColorAsState(
        when {
            error -> Color(0xFF2B0E0E)
            connected -> Color.White
            attemptInProgress -> Color(0xFF0E1A2B)
            else -> Color(0xFF0E1626)
        },
        label = "logo-bg",
    )
    val fg = if (connected && !error && !attemptInProgress) Color(0xFF1D2838) else Color(0xFF93A7CC)
    val letterColor = when {
        error -> Color(0xFFE57373)
        connected -> Color(0xFFB0B8C0)
        attemptInProgress -> Color(0xFF4FC3F7)
        else -> Color(0xFF8A8F98)
    }
    val letters = listOf("J" to "connect", "E" to "apps", "T" to "settings", "T" to "sound", "A" to "display")
    LaunchedEffect(connected, attemptInProgress, error) {
        Diag.log.info("UI", "UI_STATUS_STATE connected=$connected attempt=$attemptInProgress error=$error")
    }
    Box(modifier = Modifier.fillMaxSize().background(bg)) {
        Row(
            modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "QR",
                color = fg,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.clickable(onClick = onQr).padding(12.dp),
            )
            Text(
                "Диагностика",
                color = fg,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.clickable(onClick = onDiagnostics).padding(12.dp),
            )
        }
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            letters.forEach { (letter, action) ->
                Box(
                    modifier = Modifier
                        .width(120.dp)
                        .height(64.dp)
                        .clickable { onLetter(letter, action) },
                    contentAlignment = Alignment.Center,
                ) {
                    if (connected && !error) {
                        Text(
                            text = letter,
                            style = androidx.compose.ui.text.TextStyle(
                                brush = androidx.compose.ui.graphics.Brush.linearGradient(
                                    listOf(Color(0xFFE8EDF2), Color(0xFF8F9AA6), Color(0xFFD7DEE6)),
                                ),
                                fontSize = 52.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            ),
                        )
                    } else {
                        Text(
                            text = letter,
                            color = letterColor,
                            fontSize = 52.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.padding(top = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(22.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusDot("Wi-Fi", connected || attemptInProgress, if (connected) Color(0xFF34D399) else Color(0xFF4FC3F7))
                StatusDot("Shizuku", shizukuOk, Color(0xFF34D399))
                StatusDot("BT A2DP", a2dp, Color(0xFF34D399))
            }
        }
    }
}

@Composable
private fun SoundScreen(
    canCapture: Boolean,
    requested: Boolean,
    onAudio: () -> Unit,
    legacyMirror: Boolean,
    onLegacyMirror: (Boolean) -> Unit,
    onOpenBluetooth: () -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val a2dp by produceState(initialValue = dev.carbridge.jetabridge.core.audio.BluetoothAudioRoute.bluetoothConnected(ctx)) {
        while (true) {
            value = dev.carbridge.jetabridge.core.audio.BluetoothAudioRoute.bluetoothConnected(ctx)
            delay(1000)
        }
    }
    LaunchedEffect(Unit) { Diag.log.info("UI", "UI_SCREEN_OPEN name=sound") }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onBack) { Text("Назад", fontSize = 16.sp) }
            Text("Звук", style = MaterialTheme.typography.headlineSmall)
        }
        OutlinedButton(onClick = onAudio, enabled = canCapture, modifier = Modifier.fillMaxWidth()) {
            Text(if (requested) "Остановить PCM" else "Передавать звук через PCM")
        }
        Text("Для car-UI на Android 10 и новее. Подключитесь и подтвердите захват. Некоторые приложения запрещают запись. Звук телефона может дублироваться.")
        Text("BT A2DP: ${if (a2dp) "подключён" else "не подключён"}", fontSize = 16.sp)
        OutlinedButton(onClick = onOpenBluetooth, modifier = Modifier.fillMaxWidth()) { Text("Открыть настройки Bluetooth", fontSize = 16.sp) }
        SettingRow("Зеркало экрана (устаревший режим)", legacyMirror, onLegacyMirror)
    }
}

@Composable
private fun BlackPhoneScreen(close: () -> Unit) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = close,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = androidx.compose.ui.platform.LocalView.current
        LaunchedEffect(view) {
            val window = (view.parent as androidx.compose.ui.window.DialogWindowProvider).window
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.attributes = window.attributes.apply { screenBrightness = 0.01f }
            androidx.core.view.WindowCompat.getInsetsController(window, view)
                .hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        Box(Modifier.fillMaxSize().background(Color.Black).clickable(onClickLabel = "Вернуться", onClick = close))
    }
}

@Composable
private fun DisplayPowerScreen(
    canBlank: Boolean,
    onBlank: () -> Unit,
    dimScreen: Boolean,
    onDimScreen: (Boolean) -> Unit,
    forceLandscape: Boolean,
    onForceLandscape: (Boolean) -> Unit,
    onOpenBattery: () -> Unit,
    onOpenShizuku: () -> Unit,
    onBack: () -> Unit,
) {
    LaunchedEffect(Unit) { Diag.log.info("UI", "UI_SCREEN_OPEN name=display") }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onBack) { Text("Назад", fontSize = 16.sp) }
            Text("Экран и питание", style = MaterialTheme.typography.headlineSmall)
        }
        SettingRow("Не гасить экран (bright wake lock)", dimScreen, onDimScreen)
        OutlinedButton(onClick = onBlank, enabled = canBlank && dimScreen) { Text("Чёрный экран телефона") }
        Text("Во время car-UI включите «Не гасить экран». Телефон останется разблокированным с минимальной яркостью. Коснитесь экрана для возврата.")
        SettingRow("Принудительный ландшафт", forceLandscape, onForceLandscape)
        OutlinedButton(onClick = onOpenBattery, modifier = Modifier.fillMaxWidth()) { Text("Открыть настройки батареи", fontSize = 16.sp) }
        OutlinedButton(onClick = onOpenShizuku, modifier = Modifier.fillMaxWidth()) { Text("Открыть Shizuku Manager", fontSize = 16.sp) }
    }
}

private fun loadInstalledApps(context: android.content.Context): List<SandboxApp> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolveInfos = pm.queryIntentActivities(intent, 0)
    val seen = HashSet<String>()
    return resolveInfos.mapNotNull { info ->
        val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
        if (pkg == context.packageName || !seen.add(pkg)) return@mapNotNull null
        val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
        val icon = runCatching {
            val bitmap = info.loadIcon(pm).toBitmap(64, 64)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
        SandboxApp(packageName = pkg, label = label, iconBase64 = icon)
    }.sortedBy { it.label.lowercase() }
}

private fun loadBondedBluetoothDevices(context: android.content.Context): List<Pair<String, String>> {
    if (Build.VERSION.SDK_INT >= 31 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return emptyList()
    }
    return runCatching {
        val bm = context.getSystemService(android.bluetooth.BluetoothManager::class.java)
        val adapter = bm?.adapter
        adapter?.bondedDevices.orEmpty()
            .map { device ->
                val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Без имени"
                name to device.address
            }
            .sortedBy { it.first.lowercase() }
    }.onFailure {
        Diag.log.warn("Bluetooth", "BT_BONDED_LIST_ERROR ${it.javaClass.simpleName}: ${it.message}")
    }.getOrDefault(emptyList())
}

@Composable
private fun SandboxScreen(
    apps: List<SandboxApp>,
    status: String?,
    touchEnabled: Boolean,
    forceLandscape: Boolean,
    mirroring: Boolean,
    busy: Boolean,
    onVirtualDisplay: Boolean = false,
    onLaunch: (SandboxApp) -> Unit,
    onOpenPicker: () -> Unit,
    onOpenFace: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onMirror: () -> Unit,
    onStop: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onToggleForceLandscape: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(if (onVirtualDisplay) 14.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (onVirtualDisplay) 10.dp else 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Jetta Play", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            if (!onVirtualDisplay) {
                OutlinedButton(onClick = onOpenSettings) { Text("Настройки") }
            }
        }
        if (!onVirtualDisplay) {
            Button(onClick = onMirror, modifier = Modifier.fillMaxWidth()) {
                Text(if (mirroring) "Остановить зеркало" else "Начать")
            }
            Button(
                onClick = onStop,
                enabled = busy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFC62828),
                    contentColor = Color.White,
                    disabledContainerColor = Color(0xFFE7B8B3),
                    disabledContentColor = Color(0xFFFFF4F2),
                ),
            ) { Text("СТОП") }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Приложения", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = onOpenPicker) { Text("＋ Добавить") }
            }
        } // !onVirtualDisplay
        status?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (apps.isEmpty()) {
            Text(
                "Добавьте приложения, которые должны быть на экране магнитолы.",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 112.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                gridItems(apps, key = { it.packageName }) { app ->
                    Card(
                        modifier = Modifier.clickable { onLaunch(app) },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SandboxIcon(app, 64.dp)
                            Text(app.label, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

/** 0.8.5-inspired background work: battery exemption + Shizuku whitelist. */
@Composable
private fun ShortcutCycleRows() {
    val ctx = LocalContext.current
    val apps = remember { SandboxStore.load(ctx) }
    var version by remember { mutableStateOf(0) }
    val slots = listOf("nav" to "Навигация", "music" to "Музыка", "phone" to "Телефон", "radio" to "Радио")
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Кнопки оболочки", style = MaterialTheme.typography.titleSmall)
        if (apps.isEmpty()) {
            Text("Сначала добавьте приложения", style = MaterialTheme.typography.bodySmall)
        }
        slots.forEach { (slot, title) ->
            // Read version so recomposition picks up the newly assigned package.
            val tick = version
            val current = SandboxStore.shortcutApp(ctx, slot)
            val label = apps.firstOrNull { it.packageName == current }?.label ?: current ?: "не назначено"
            OutlinedButton(
                onClick = {
                    if (apps.isNotEmpty()) {
                        val choices = apps.map { it.packageName } + ""
                        val idx = choices.indexOf(current ?: "")
                        val next = choices[(idx + 1) % choices.size]
                        SandboxStore.setShortcutApp(ctx, slot, next.ifBlank { null })
                        version += 1
                        Diag.log.info("Sandbox", "CAR_SHORTCUT_ASSIGN shortcut=$slot pkg=${next.ifBlank { "none" }} tick=$tick")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("$title: $label") }
        }
    }
}

/** 0.8.5-inspired background work: battery exemption + Shizuku whitelist. */
private fun requestBackgroundExemption(context: Context) {
    val pkg = context.packageName
    val power = context.getSystemService(android.os.PowerManager::class.java)
    Diag.log.info("Sandbox", "BATTERY_EXEMPT before=${power?.isIgnoringBatteryOptimizations(pkg)} pkg=$pkg")
    runCatching {
        val r1 = ShizukuSupport.exec("cmd deviceidle whitelist +$pkg")
        Diag.log.info("Sandbox", "BACKGROUND_WHITELIST_CMD exit=${r1?.first} output=${r1?.second?.replace('\n', ' ')?.take(100)}")
        val r2 = ShizukuSupport.exec("appops set $pkg RUN_ANY_IN_BACKGROUND allow")
        Diag.log.info("Sandbox", "BACKGROUND_APPOPS_CMD exit=${r2?.first} output=${r2?.second?.replace('\n', ' ')?.take(100)}")
    }
    val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg"))
    runCatching { context.startActivity(request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    Diag.log.info("Sandbox", "BATTERY_EXEMPT_REQUEST shown=true pkg=$pkg")
}

@Composable
private fun CarFacePreview(onBack: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(onClick = onBack) { Text("Назад") }
            Text("Jetta Face", style = MaterialTheme.typography.titleMedium)
        }
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    webViewClient = WebViewClient()
                    loadUrl("file:///android_asset/jetta_face.html")
                }
            },
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}

@Composable
private fun SandboxSettingsScreen(
    autoConnect: Boolean,
    muteAudio: Boolean,
    dimScreen: Boolean,
    forceLandscape: Boolean,
    isolation: Boolean,
    legacyMirror: Boolean,
    navOnLeft: Boolean,
    navFraction: Float,
    shizukuAvailable: Boolean,
    shizukuGranted: Boolean,
    onAutoConnect: (Boolean) -> Unit,
    onMuteAudio: (Boolean) -> Unit,
    onDimScreen: (Boolean) -> Unit,
    onForceLandscape: (Boolean) -> Unit,
    onIsolation: (Boolean) -> Unit,
    onLegacyMirror: (Boolean) -> Unit,
    onNavOnLeft: (Boolean) -> Unit,
    onNavFraction: (Float) -> Unit,
    onCloseApps: () -> Unit,
    onShizuku: () -> Unit,
    bluetoothTrigger: Boolean,
    bluetoothMac: String,
    bluetoothName: String,
    bluetoothDevices: List<Pair<String, String>>,
    onBluetoothTrigger: (Boolean) -> Unit,
    onSelectBluetoothDevice: (String, String) -> Unit,
    onTestBluetooth: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(onClick = onBack) { Text("Назад") }
            Text("Настройки", style = MaterialTheme.typography.headlineSmall)
        }
        val settingsCtx = LocalContext.current
        Button(onClick = { settingsCtx.startActivity(Intent(settingsCtx, QrScanActivity::class.java)) }, modifier = Modifier.fillMaxWidth()) {
            Text("QR-код магнитолы")
        }
        OutlinedButton(onClick = { settingsCtx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, modifier = Modifier.fillMaxWidth()) {
            Text("Служба тача")
        }
        OutlinedButton(onClick = { requestBackgroundExemption(settingsCtx) }, modifier = Modifier.fillMaxWidth()) {
            Text("Разрешить работу в фоне")
        }
        SettingRow("Автоподключаться при запуске", autoConnect, onAutoConnect)
        SettingRow("Приглушать телефон при трансляции", muteAudio, onMuteAudio)
        SettingRow("Держать экран телефона включённым при трансляции", dimScreen, onDimScreen)
        SettingRow("Изоляция приложений (Shizuku)", isolation, onIsolation)
        SettingRow("Режим зеркала (устаревший, MediaProjection)", legacyMirror, onLegacyMirror)
        SettingRow("Навигация слева; выкл — справа", navOnLeft, onNavOnLeft)
        Text("Ширина навигации/карт: ${(navFraction * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
        androidx.compose.material3.Slider(
            value = navFraction,
            onValueChange = onNavFraction,
            valueRange = 0.55f..0.85f,
            modifier = Modifier.fillMaxWidth(),
        )
        ShortcutCycleRows()
        OutlinedButton(onClick = onCloseApps, modifier = Modifier.fillMaxWidth()) {
            Text("Закрыть приложения в слотах")
        }
        Text(
            "Shizuku: " + when {
                !shizukuAvailable -> "не установлен/не запущен"
                !shizukuGranted -> "требуется разрешение"
                else -> "доступен"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = onShizuku, modifier = Modifier.fillMaxWidth()) {
            Text(
                when {
                    !shizukuAvailable -> "Открыть Shizuku"
                    !shizukuGranted -> "Разрешить Shizuku"
                    else -> "Открыть Shizuku"
                },
            )
        }
        SettingRow("Запускать по Bluetooth", bluetoothTrigger, onBluetoothTrigger)
        if (bluetoothTrigger) {
            Text(
                "Устройство: " + (bluetoothName.ifBlank { "не выбрано" }) +
                    (if (bluetoothMac.isNotBlank()) " ($bluetoothMac)" else ""),
                style = MaterialTheme.typography.bodySmall,
            )
            if (bluetoothDevices.isEmpty()) {
                Text(
                    "Сопряжённые устройства не найдены. Сопрягите магнитолу в настройках Bluetooth; при первом вопросе разрешите доступ к устройствам поблизости.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                bluetoothDevices.forEach { (name, mac) ->
                    val selected = mac.equals(bluetoothMac, ignoreCase = true)
                    OutlinedButton(
                        onClick = { onSelectBluetoothDevice(mac, name) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text((if (selected) "✓ " else "") + "$name — $mac")
                    }
                }
            }
            OutlinedButton(
                onClick = onTestBluetooth,
                modifier = Modifier.fillMaxWidth(),
                enabled = bluetoothMac.isNotBlank(),
            ) {
                Text("Проверить запуск по Bluetooth")
            }
            Text(
                "Когда выбранное устройство подключается, JettaBridge открывается и пытается подключиться к магнитоле. Android может запретить фоновый запуск — тогда появится уведомление, нажмите на него.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val context = LocalContext.current
        OutlinedButton(
            onClick = { context.startActivity(Intent(context, MainActivity::class.java)) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Диагностика и подключение")
        }
    }
}

@Composable
private fun SettingRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun PickerScreen(
    apps: List<SandboxApp>,
    installed: List<SandboxApp>,
    filter: String,
    onFilterChange: (String) -> Unit,
    onToggle: (SandboxApp) -> Unit,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val selected = apps.map { it.packageName }.toSet()
    val filtered = if (filter.isBlank()) installed else installed.filter {
        it.label.contains(filter, ignoreCase = true) || it.packageName.contains(filter, ignoreCase = true)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(onClick = onBack) { Text("Назад") }
            Text(
                "Приложения в песочницу",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = onDone) { Text("Готово") }
        }
        OutlinedTextField(
            value = filter,
            onValueChange = onFilterChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Поиск") },
            singleLine = true,
        )
        if (installed.isEmpty()) {
            Text("Список приложений загружается…", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            listItems(filtered, key = { it.packageName }) { app ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggle(app) }
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(
                        checked = app.packageName in selected,
                        onCheckedChange = { onToggle(app) },
                    )
                    SandboxIcon(app, 40.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(app.label, style = MaterialTheme.typography.bodyMedium)
                        Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun SandboxIcon(app: SandboxApp, size: androidx.compose.ui.unit.Dp) {
    val context = LocalContext.current
    val bitmap = remember(app.packageName, app.iconBase64) {
        app.iconBase64?.let { encoded ->
            runCatching {
                val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        } ?: runCatching {
            context.packageManager.getApplicationIcon(app.packageName).toBitmap(64, 64)
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = app.label,
            modifier = Modifier.size(size),
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(modifier = Modifier.size(size), contentAlignment = Alignment.Center) {
            Text(app.label.take(1).uppercase())
        }
    }
}
