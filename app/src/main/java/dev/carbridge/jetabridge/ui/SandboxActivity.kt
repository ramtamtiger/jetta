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
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.view.Surface
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import dev.carbridge.jetabridge.core.sandbox.SandboxApp
import dev.carbridge.jetabridge.core.sandbox.SandboxStore
import dev.carbridge.jetabridge.core.sandbox.ShizukuSupport
import rikka.shizuku.Shizuku
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class SandboxActivity : ComponentActivity() {
    private var autoMirrorPending = false
    private var autoConnectReason = "startup"
    private var autoConnectAt = 0L
    private var autoConnectTimeoutLogged = false
    private val autoMirrorHandler = Handler(Looper.getMainLooper())
    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        Diag.log.info("Sandbox", "SHIZUKU_PERMISSION request=$requestCode grant=$grantResult")
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null) {
            Diag.log.info("Sandbox", "MIRROR_CONSENT_OK")
            LinkService.startQingLinkMirror(applicationContext, result.data!!)
        } else {
            Diag.log.warn("Sandbox", "MIRROR_CONSENT_DENIED resultCode=${result.resultCode}")
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        result.forEach { (permission, granted) ->
            Diag.log.info("Permissions", "PERMISSION_RESULT $permission=$granted")
        }
        if (result.values.any { it }) maybeAutoConnect("startup")
    }

    private val autoMirrorCheck = object : Runnable {
        override fun run() {
            if (autoMirrorPending && QingLinkClient.connected && !QingLinkClient.mirroring) {
                autoMirrorPending = false
                Diag.log.info(
                    "Sandbox",
                    "AUTO_CONNECT_RESULT reason=$autoConnectReason connected=true target=" +
                        (WifiTargetStore.load(this@SandboxActivity)?.name ?: "?"),
                )
                launchMirrorConsent()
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
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        Diag.log.info("Sandbox", "SANDBOX_MODE landscape=true")
        Diag.log.info(
            "Sandbox",
            "SANDBOX_ORIENTATION=" + if (SandboxStore.forceLandscape(this)) "landscape" else "system",
        )
        Diag.log.info("Sandbox", "SHIZUKU_AVAILABLE ${ShizukuSupport.isAvailable()}")
        if (ShizukuSupport.isAvailable()) ShizukuSupport.addPermissionListener(shizukuListener)
        MirrorTouchService.setSandboxOverlay(true)
        applyForceLandscapeIfNeeded()
        requestRuntimePermissionsIfNeeded()
        autoMirrorHandler.post(autoMirrorCheck)
        maybeAutoConnect(if (intent?.getBooleanExtra(EXTRA_BLUETOOTH_TRIGGER, false) == true) "bluetooth" else "startup")
        setContent {
            MaterialTheme(colorScheme = SandboxColors) {
                SandboxRoot()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_BLUETOOTH_TRIGGER, false)) {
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
        if (QingLinkClient.connected) return
        autoConnectReason = reason
        autoConnectAt = SystemClock.elapsedRealtime()
        autoConnectTimeoutLogged = false
        autoMirrorPending = true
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
        Diag.log.info("Sandbox", "MIRROR_CONSENT_REQUEST")
        val manager = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    override fun onResume() {
        super.onResume()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        MirrorTouchService.setSandboxOverlay(true)
        applyForceLandscapeIfNeeded()
    }

    override fun onDestroy() {
        if (isFinishing) {
            autoMirrorHandler.removeCallbacksAndMessages(null)
            autoMirrorPending = false
            ShizukuSupport.removePermissionListener(shizukuListener)
            MirrorTouchService.setSandboxOverlay(false)
            restoreOrientationIfSaved()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_BLUETOOTH_TRIGGER = "bluetooth_trigger"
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
private fun SandboxRoot() {
    val context = LocalContext.current
    val activity = context as? SandboxActivity
    var showPicker by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf(SandboxStore.load(context)) }
    var installed by remember { mutableStateOf<List<SandboxApp>>(emptyList()) }
    var filter by remember { mutableStateOf("") }
    var forceLandscape by remember { mutableStateOf(SandboxStore.forceLandscape(context)) }
    var autoConnect by remember { mutableStateOf(SandboxStore.autoConnect(context)) }
    var muteAudio by remember { mutableStateOf(SandboxStore.muteAudio(context)) }
    var dimScreen by remember { mutableStateOf(SandboxStore.dimScreen(context)) }
    var isolation by remember { mutableStateOf(SandboxStore.isolation(context)) }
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
    val touchEnabled by produceState(initialValue = MirrorTouchService.isEnabled) {
        while (true) {
            value = MirrorTouchService.isEnabled
            delay(500)
        }
    }
    var status by remember { mutableStateOf<String?>(null) }

    fun launch(app: SandboxApp) {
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
    }

    LaunchedEffect(showPicker) {
        if (showPicker) {
            installed = withContext(Dispatchers.IO) { loadInstalledApps(context) }
        }
    }

    if (showSettings) {
        SandboxSettingsScreen(
            autoConnect = autoConnect,
            muteAudio = muteAudio,
            dimScreen = dimScreen,
            forceLandscape = forceLandscape,
            isolation = isolation,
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
                if (it && (!shizukuAvailable || !shizukuGranted)) {
                    status = "Для изоляции нужен Shizuku с разрешением; приложения пока запускаются на основном экране."
                }
            },
            onShizuku = {
                if (!shizukuAvailable) {
                    ShizukuSupport.openManager(context)
                } else if (!shizukuGranted) {
                    ShizukuSupport.requestPermission()
                } else {
                    ShizukuSupport.openManager(context)
                }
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
    } else {
        SandboxScreen(
            apps = apps,
            status = status,
            touchEnabled = touchEnabled,
            forceLandscape = forceLandscape,
            mirroring = mirroring,
            onLaunch = { launch(it) },
            onOpenPicker = { showPicker = true },
            onOpenSettings = { showSettings = true },
            onMirror = { activity?.requestMirrorFromUi() },
            onOpenAccessibility = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            onToggleForceLandscape = { toggleForceLandscape(it) },
            onBack = { (context as? SandboxActivity)?.finish() },
        )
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

@Composable
private fun SandboxScreen(
    apps: List<SandboxApp>,
    status: String?,
    touchEnabled: Boolean,
    forceLandscape: Boolean,
    mirroring: Boolean,
    onLaunch: (SandboxApp) -> Unit,
    onOpenPicker: () -> Unit,
    onOpenSettings: () -> Unit,
    onMirror: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onToggleForceLandscape: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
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
            Text(
                "Песочница",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onOpenSettings) { Text("Настройки") }
            OutlinedButton(onClick = onMirror) {
                Text(if (mirroring) "Остановить зеркало" else "Зеркало экрана")
            }
            OutlinedButton(
                onClick = { context.startActivity(Intent(context, QrScanActivity::class.java)) },
            ) { Text("QR") }
            OutlinedButton(onClick = onOpenPicker) { Text("Выбрать приложения") }
            OutlinedButton(onClick = onBack) { Text("Закрыть") }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Служба тача: " + if (touchEnabled) "включена" else "выключена",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (!touchEnabled) {
                OutlinedButton(onClick = onOpenAccessibility) {
                    Text("Включить службу тача")
                }
            }
            Text("Принудительный ландшафт", style = MaterialTheme.typography.bodySmall)
            Switch(checked = forceLandscape, onCheckedChange = onToggleForceLandscape)
        }
        if (!touchEnabled) {
            Text(
                "Настройки → Специальные возможности → Jetta Bridge · тач зеркала → включить",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (!forceLandscape) {
            Text(
                "Портретные приложения могут отображаться с полями. Включите принудительный ландшафт, если нужно.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        status?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (apps.isEmpty()) {
            Text(
                "Пока пусто. Нажмите «Выбрать приложения» и отметьте нужные.",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 120.dp),
                modifier = Modifier.fillMaxSize(),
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

@Composable
private fun SandboxSettingsScreen(
    autoConnect: Boolean,
    muteAudio: Boolean,
    dimScreen: Boolean,
    forceLandscape: Boolean,
    isolation: Boolean,
    shizukuAvailable: Boolean,
    shizukuGranted: Boolean,
    onAutoConnect: (Boolean) -> Unit,
    onMuteAudio: (Boolean) -> Unit,
    onDimScreen: (Boolean) -> Unit,
    onForceLandscape: (Boolean) -> Unit,
    onIsolation: (Boolean) -> Unit,
    onShizuku: () -> Unit,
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
            Text("Настройки песочницы", style = MaterialTheme.typography.headlineSmall)
        }
        SettingRow("Автоподключаться при запуске", autoConnect, onAutoConnect)
        SettingRow("Приглушать телефон при трансляции", muteAudio, onMuteAudio)
        SettingRow("Не гасить экран полностью (тусклый режим)", dimScreen, onDimScreen)
        SettingRow("Принудительный ландшафт", forceLandscape, onForceLandscape)
        SettingRow("Изоляция приложений (Shizuku)", isolation, onIsolation)
        Text(
            "Shizuku: " + when {
                !shizukuAvailable -> "не установлен/не запущен"
                !shizukuGranted -> "требуется разрешение"
                else -> "доступен"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (isolation && (!shizukuAvailable || !shizukuGranted)) {
            Text(
                "Изоляция требует Shizuku с разрешением. Без него приложения запускаются на основном экране телефона.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        OutlinedButton(onClick = onShizuku, modifier = Modifier.fillMaxWidth()) {
            Text(
                when {
                    !shizukuAvailable -> "Открыть Shizuku"
                    !shizukuGranted -> "Разрешить Shizuku"
                    else -> "Открыть Shizuku"
                },
            )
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
