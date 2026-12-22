package dev.carbridge.jetabridge.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import dev.carbridge.jetabridge.LinkService
import dev.carbridge.jetabridge.R
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.link.LinkStatus
import dev.carbridge.jetabridge.core.link.PairingCode
import dev.carbridge.jetabridge.core.link.WifiQrTargetParser
import dev.carbridge.jetabridge.core.qinglink.QingLinkClient
import dev.carbridge.jetabridge.core.qinglink.WifiDirectConnector
import dev.carbridge.jetabridge.core.qinglink.WifiTargetStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Scans the pairing QR shown by the head unit.
 *
 * The decoded text is untrusted input, so it goes through [PairingCode.parse] before
 * anything happens. A code that fails validation or is expired produces a visible error and
 * keeps the camera running, instead of silently starting a connection to an arbitrary host.
 */
class QrScanActivity : ComponentActivity() {

    private val analyzerExecutor = Executors.newSingleThreadExecutor()
    private val handled = AtomicBoolean(false)
    private var scanner: BarcodeScanner? = null

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        Diag.log.info(TAG, "QR_CAMERA_PERMISSION granted=$granted")
        if (!granted) {
            LinkStatus.update { it.copy(lastError = getString(R.string.error_camera_permission)) }
            finish()
        }
    }

    private var pendingWifiTarget: dev.carbridge.jetabridge.core.link.WifiQrTarget? = null

    /**
     * Wi-Fi Direct needs "Nearby Wi-Fi devices" on Android 13+ and location on
     * Android 12 and older. Ask for it right after the head-unit QR was read and
     * continue the connection once the user allows it.
     */
    private val wifiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val target = pendingWifiTarget
        pendingWifiTarget = null
        if (target == null) return@registerForActivityResult
        val permission = WifiDirectConnector.requiredPermission()
        val granted = result[permission] == true || WifiDirectConnector.hasPermission(this)
        Diag.log.info(
            TAG,
            "QR_WIFI_PERMISSION result=${result.entries.joinToString(",") { "${it.key}=${it.value}" }} granted=$granted",
        )
        if (granted) {
            startWifiDirect(target)
        } else {
            LinkStatus.update {
                it.copy(
                    lastError = "Нужно разрешение «Устройства поблизости» (Android 13+) или «Местоположение» (Android 12 и ниже), чтобы найти магнитолу по Wi-Fi Direct.",
                )
            }
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        scanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build(),
        )

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Diag.log.info(TAG, "QR_CAMERA_PERMISSION_REQUEST permission=CAMERA")
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        setContent {
            MaterialTheme {
                QrScreen(
                    onPreviewReady = { previewView -> bindCamera(previewView) },
                )
            }
        }
    }

    @Composable
    private fun QrScreen(onPreviewReady: (PreviewView) -> Unit) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.qr_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.qr_hint), style = MaterialTheme.typography.bodyMedium)
            AndroidView(
                factory = { context ->
                    PreviewView(context).also(onPreviewReady)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    private fun bindCamera(previewView: PreviewView) {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(analyzerExecutor, ::analyze) }

            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }.onFailure { error ->
                LinkStatus.update { it.copy(lastError = error.message) }
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.camera.core.ExperimentalGetImage
    private fun analyze(imageProxy: ImageProxy) {
        if (handled.get()) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner?.process(image)
            ?.addOnSuccessListener { barcodes ->
                val raw = barcodes.firstOrNull()?.rawValue ?: return@addOnSuccessListener
                if (!handled.compareAndSet(false, true)) return@addOnSuccessListener
                onCodeScanned(raw)
            }
            ?.addOnCompleteListener { imageProxy.close() }
    }

    private fun onCodeScanned(raw: String) {
        // Always keep the raw payload: the head unit's own QR is not in our format, and
        // seeing its exact contents is what lets us support it later. Silently rejecting a
        // foreign code was the reason "the app does not read the QR".
        Diag.log.info(TAG, "QR_SCANNED len=${raw.length} text=${raw.take(300)}")
        Diag.markStep("QR scanned")

        when (val result = PairingCode.parse(raw)) {
            is PairingCode.ParseResult.Invalid -> {
                // Head-unit QR (Jetta J-Link / FAW VW Link): WIFI:T:P2P;S:...;M:...;H:...;;
                // or JSON with P2P_Name. Parse it and show what was found.
                val wifiTarget = WifiQrTargetParser.parse(raw)
                if (wifiTarget != null) {
                    Diag.log.info(
                        TAG,
                        "WIFI_QR_TARGET name=${wifiTarget.name} mac=${wifiTarget.address} board=${wifiTarget.board}",
                    )
                    WifiTargetStore.save(applicationContext, wifiTarget)
                    pendingWifiTarget = wifiTarget
                    if (WifiDirectConnector.hasPermission(this)) {
                        startWifiDirect(wifiTarget)
                    } else {
                        LinkStatus.update {
                            it.copy(
                                lastError = "QR магнитолы найден (${wifiTarget.label()}). Разрешите поиск Wi-Fi Direct…",
                            )
                        }
                        Diag.log.info(
                            TAG,
                            "QR_WIFI_PERMISSION_REQUEST permission=${WifiDirectConnector.requiredPermission()} api=${android.os.Build.VERSION.SDK_INT}",
                        )
                        wifiPermissionLauncher.launch(
                            arrayOf(WifiDirectConnector.requiredPermission()),
                        )
                    }
                    return
                }
                // Show the payload itself instead of a generic parse error.
                val shown = if (raw.length > 160) raw.take(160) + "…" else raw
                Diag.log.info(TAG, "QR_NOT_RECOGNIZED text=$shown")
                LinkStatus.update { it.copy(lastError = "QR: $shown") }
                finish()
            }
            is PairingCode.ParseResult.Ok -> {
                if (result.code.isExpired()) {
                    handled.set(false)
                    LinkStatus.update { it.copy(lastError = getString(R.string.error_qr_expired)) }
                    return
                }
                LinkService.connectWifi(applicationContext, result.code.host, result.code.port)
                finish()
            }
        }
    }

    private fun startWifiDirect(target: dev.carbridge.jetabridge.core.link.WifiQrTarget) {
        Diag.log.info(TAG, "WIFI_DIRECT_START target=${target.label()}")
        LinkStatus.update { it.copy(lastError = null) }
        QingLinkClient.connectWifiDirect(applicationContext, target)
        finish()
    }

    override fun onDestroy() {
        analyzerExecutor.shutdown()
        scanner?.close()
        scanner = null
        super.onDestroy()
    }

    private companion object {
        private const val TAG = "QrScan"
    }
}
