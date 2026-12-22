package dev.carbridge.jetabridge.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import dev.carbridge.jetabridge.BuildConfig
import dev.carbridge.jetabridge.LinkService
import dev.carbridge.jetabridge.R
import dev.carbridge.jetabridge.UsbAccessoryProvider
import dev.carbridge.jetabridge.core.diagnostics.CrashRecorder
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.diagnostics.DiagnosticsExporter
import dev.carbridge.jetabridge.core.link.LinkStatus
import dev.carbridge.jetabridge.core.mirror.MirrorTouchService
import dev.carbridge.jetabridge.core.qinglink.QingLinkClient
import dev.carbridge.jetabridge.core.qinglink.QingLinkMirror

/**
 * Single Compose activity.
 *
 * It owns no connection state: the service does, and it publishes through [LinkStatus]. This
 * activity only starts service actions and renders what the service reports, so rotating the
 * device or leaving the screen never drops the link.
 */
class MainActivity : ComponentActivity() {

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            LinkService.startMirror(applicationContext, data)
        } else {
            LinkStatus.update { it.copy(lastError = getString(R.string.mirror_permission_denied)) }
        }
    }

    private val qingLinkProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        Diag.markStep("projection result resultCode=${result.resultCode} hasData=${data != null}")
        Diag.log.info(
            "QingLink",
            "QINGLINK_PROJECTION_RESULT resultCode=${result.resultCode} hasData=${data != null}",
        )
        if (result.resultCode == RESULT_OK && data != null) {
            LinkService.startQingLinkMirror(applicationContext, data)
        } else {
            QingLinkClient.reportProjectionDenied()
            LinkStatus.update { it.copy(lastError = getString(R.string.mirror_permission_denied)) }
        }
    }

    private var qingLinkPrompted = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        result.forEach { (permission, granted) ->
            Diag.log.info("Permissions", "PERMISSION_RESULT $permission=$granted")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleUsbIntent(intent)
        requestRuntimePermissionsIfNeeded()
        reportPreviousCrash()

        setContent {
            MaterialTheme(colorScheme = DarkColors) {
                val snapshot by LinkStatus.snapshot.collectAsState()
                // Keep the screen on only while mirroring is actually running.
                androidx.compose.runtime.LaunchedEffect(snapshot.mirroring) {
                    applyKeepScreenOn()
                }
                val qingLinkConnected by androidx.compose.runtime.produceState(
                    initialValue = QingLinkClient.connected,
                ) {
                    while (true) {
                        value = QingLinkClient.connected
                        kotlinx.coroutines.delay(500)
                    }
                }
                androidx.compose.runtime.LaunchedEffect(qingLinkConnected) {
                    applyKeepScreenOn()
                    if (!qingLinkConnected) {
                        qingLinkPrompted = false
                    } else if (!QingLinkClient.mirroring && !qingLinkPrompted &&
                        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                    ) {
                        qingLinkPrompted = true
                        requestQingLinkMirror()
                    }
                }
                BridgeScreen(
                    snapshot = snapshot,
                    qingLinkActive = qingLinkConnected,
                    onConnectUsb = { LinkService.connectUsb(applicationContext) },
                    onConnectWifi = { host, port ->
                        LinkService.connectWifi(applicationContext, host, port)
                    },
                    onConnectQingLink = { host, port ->
                        dev.carbridge.jetabridge.core.qinglink.QingLinkClient.connect(applicationContext, host, port)
                    },
                    onConnectWifiDirect = {
                        dev.carbridge.jetabridge.core.qinglink.QingLinkClient
                            .connectWifiDirectStored(applicationContext)
                    },
                    onToggleQingLinkMirror = {
                        if (QingLinkClient.mirroring) {
                            LinkService.stopQingLinkMirror(applicationContext)
                        } else if (QingLinkMirror.simpleSurfaceTest) {
                            QingLinkMirror.beginSimpleSurfaceTest()
                        } else {
                            requestQingLinkMirror()
                        }
                    },
                    onDisconnect = { LinkService.disconnect(applicationContext) },
                    onStartMirror = {
                        if (QingLinkClient.connected) {
                            if (QingLinkMirror.simpleSurfaceTest) {
                                QingLinkMirror.beginSimpleSurfaceTest()
                            } else {
                                requestQingLinkMirror()
                            }
                        } else {
                            requestProjection()
                        }
                    },
                    onStopMirror = { LinkService.stopMirror(applicationContext) },
                    onScanQr = { startActivity(Intent(this, QrScanActivity::class.java)) },
                    onOpenSandbox = { startActivity(Intent(this, SandboxActivity::class.java)) },
                    onOpenAccessibility = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onExportLog = { shareLog() },
                    onClearLog = {
                        dev.carbridge.jetabridge.core.diagnostics.Diag.log.clear()
                    },
                    onFixBattery = { requestBatteryExemption() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // The accessibility service can be toggled in system settings while we are away.
        LinkStatus.update {
            it.copy(
                touchBridgeEnabled = MirrorTouchService.isEnabled,
                batteryOptimised = !isBatteryExempt(),
            )
        }
        applyKeepScreenOn()
        maybeAutoPromptQingLinkMirror()
    }

    private fun maybeAutoPromptQingLinkMirror() {
        if (QingLinkClient.connected && !QingLinkClient.mirroring && !qingLinkPrompted &&
            !QingLinkMirror.simpleSurfaceTest
        ) {
            qingLinkPrompted = true
            requestQingLinkMirror()
        }
    }

    private fun requestQingLinkMirror() {
        if (!QingLinkClient.connected) {
            QingLinkClient.reportNotConnected()
            LinkStatus.update { it.copy(lastError = "Сначала подключитесь к QingLink") }
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        qingLinkProjectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    /**
     * Keeps the screen on while mirroring.
     *
     * Android revokes screen capture the moment the display turns off, and there is no way to
     * mirror a screen that is off. Holding the screen on while this screen is visible removes
     * the most common cause of "it stops by itself" when the phone sits on a dashboard.
     */
    private fun applyKeepScreenOn() {
        val ownMirroring = LinkStatus.snapshot.value.mirroring
        val qingLinkActive = QingLinkClient.connected || QingLinkClient.mirroring
        if (ownMirroring || qingLinkActive) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * Whether the OS may still kill this app for power.
     *
     * A foreground service that talks to a car for an hour is exactly what the battery
     * optimiser targets. Without the exemption the link dies silently after a while, which
     * reads as "the app stopped working" and has nothing to do with the app's own logic.
     */
    private fun isBatteryExempt(): Boolean {
        val power = getSystemService(android.os.PowerManager::class.java) ?: return true
        return power.isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * Surfaces a crash from the previous run.
     *
     * Without this the app just looks like it "works now" after a crash, and the trace stays
     * buried in a file nobody opens. The message tells the user what to do next.
     */
    private fun reportPreviousCrash() {
        val crash = CrashRecorder.lastCrash(this) ?: return
        val firstLine = crash.lineSequence()
            .firstOrNull { it.startsWith("type=") }
            ?: "unknown error"
        LinkStatus.update {
            it.copy(
                lastError = getString(R.string.previous_crash, firstLine.removePrefix("type=")),
            )
        }
        CrashRecorder.clear(this)
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val accessory: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
        if (accessory != null) {
            UsbAccessoryProvider.current = accessory
        }
    }

    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val relevant = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> listOf(
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.RECORD_AUDIO,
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
        val needed = relevant.filter { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            Diag.log.info("Permissions", "PERMISSION_REQUEST all_granted=true")
        } else {
            Diag.log.info("Permissions", "PERMISSION_REQUEST needed=${needed.joinToString(",")}")
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun shareLog() {
        val file = DiagnosticsExporter.export(applicationContext, BuildConfig.VERSION_NAME)
        val intent = DiagnosticsExporter.shareIntent(applicationContext, file)
        startActivity(Intent.createChooser(intent, getString(R.string.diagnostics_share_title)))
    }

    /**
     * Asks the OS to stop killing this app for power.
     *
     * The dialog is the only supported way to request the exemption; if the OEM removed it,
     * fall back to the settings page so the user can do it by hand.
     */
    private fun requestBatteryExemption() {
        val direct = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(android.net.Uri.parse("package:$packageName"))
        val fallback = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val intent = runCatching { startActivity(direct) }
            .getOrElse {
                runCatching { startActivity(fallback) }
                Unit
            }
        LinkStatus.update { it.copy(batteryOptimised = !isBatteryExempt()) }
    }

    private companion object {
        val DarkColors = darkColorScheme(
            primary = Color(0xFF4DA3FF),
            onPrimary = Color(0xFF04121F),
            background = Color(0xFF121317),
            surface = Color(0xFF1B1D23),
            onSurface = Color(0xFFE6E8EC),
        )
    }
}
