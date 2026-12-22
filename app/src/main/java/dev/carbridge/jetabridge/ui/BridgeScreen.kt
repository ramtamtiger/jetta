package dev.carbridge.jetabridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.carbridge.jetabridge.R
import dev.carbridge.jetabridge.core.link.HostAddress
import dev.carbridge.jetabridge.core.link.LinkStatusSnapshot
import dev.carbridge.jetabridge.core.qinglink.QingLinkMirror

/**
 * One screen, several sections.
 *
 * The whole flow is: connect, mirror, check the touch bridge, read diagnostics. Anything
 * that needs a decision (permission, accessibility) is a visible state with an action
 * button, never a modal that can block the connection path.
 */
@Composable
fun BridgeScreen(
    snapshot: LinkStatusSnapshot,
    qingLinkActive: Boolean,
    onConnectUsb: () -> Unit,
    onConnectWifi: (String, Int) -> Unit,
    onConnectQingLink: (String, Int) -> Unit,
    onConnectWifiDirect: () -> Unit,
    onToggleQingLinkMirror: () -> Unit,
    onDisconnect: () -> Unit,
    onStartMirror: () -> Unit,
    onStopMirror: () -> Unit,
    onScanQr: () -> Unit,
    onOpenSandbox: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onExportLog: () -> Unit,
    onClearLog: () -> Unit,
    onFixBattery: () -> Unit,
) {
    var host by remember { mutableStateOf("192.168.0.196") }
    var port by remember { mutableStateOf("31313") }
    var inputError by remember { mutableStateOf<String?>(null) }
    var simpleSurfaceTest by remember { mutableStateOf(QingLinkMirror.simpleSurfaceTest) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.connect_title),
            style = MaterialTheme.typography.headlineSmall,
        )

        StatusCard(snapshot)

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.connect_usb), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.connect_usb_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = onConnectUsb, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.connect_usb))
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.connect_wifi), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.connect_wifi_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.connect_firmware_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "ПК-эмулятор: Host — IP компьютера (сейчас 192.168.0.196), Port 31313; телефон должен быть в той же Wi-Fi. " +
                        "Для машины не вводите 192.168.49.1 вручную — нажмите «Сопряжение по QR»: этот адрес появляется только после Wi-Fi Direct.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("Host") },
                        singleLine = true,
                        modifier = Modifier.weight(2f),
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit).take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            val portValue = HostAddress.parsePort(port)
                            if (portValue == null) {
                                inputError = "Port must be 1-65535"
                                return@Button
                            }
                            when (val parsed = HostAddress.parse(host)) {
                                is HostAddress.Result.Invalid -> inputError = parsed.reason
                                is HostAddress.Result.Valid -> {
                                    inputError = null
                                    onConnectWifi(parsed.host, portValue)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.connect_wifi))
                    }
                    OutlinedButton(onClick = onScanQr, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.connect_qr))
                    }
                }
                OutlinedButton(
                    onClick = onConnectWifiDirect,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Wi-Fi Direct: подключиться к магнитоле по последнему QR")
                }
                OutlinedButton(
                    onClick = {
                        val portValue = HostAddress.parsePort(port)
                        if (portValue == null) {
                            inputError = "Port must be 1-65535"
                            return@OutlinedButton
                        }
                        when (val parsed = HostAddress.parse(host)) {
                            is HostAddress.Result.Invalid -> inputError = parsed.reason
                            is HostAddress.Result.Valid -> {
                                inputError = null
                                onConnectQingLink(parsed.host, portValue)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("QingLink (SDK) — подключиться")
                }
                val qlStatus by produceState(
                    initialValue = dev.carbridge.jetabridge.core.qinglink.QingLinkClient.lastStatus,
                ) {
                    while (true) {
                        value = dev.carbridge.jetabridge.core.qinglink.QingLinkClient.lastStatus
                        delay(400)
                    }
                }
                Text(
                    text = "QingLink: $qlStatus",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "Служба тача: " + if (snapshot.touchBridgeEnabled) "включена" else "выключена",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (!snapshot.touchBridgeEnabled) {
                    Text(
                        text = "Включите: Настройки → Специальные возможности → Jetta Bridge · тач зеркала",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = onOpenAccessibility,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Включить службу тача")
                    }
                }
                val qlMirroring by produceState(
                    initialValue = dev.carbridge.jetabridge.core.qinglink.QingLinkClient.mirroring,
                ) {
                    while (true) {
                        value = dev.carbridge.jetabridge.core.qinglink.QingLinkClient.mirroring
                        delay(400)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Диагностика: простая заливка surface (без VirtualDisplay/MediaProjection)",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = simpleSurfaceTest,
                        onCheckedChange = {
                            simpleSurfaceTest = it
                            QingLinkMirror.simpleSurfaceTest = it
                        },
                    )
                }
                OutlinedButton(
                    onClick = onToggleQingLinkMirror,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (qlMirroring) {
                            "Остановить трансляцию QingLink"
                        } else {
                            "Начать трансляцию QingLink (видео + тач)"
                        },
                    )
                }
                inputError?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Песочница", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Лаунчер выбранных приложений. Экран всегда ландшафтный, возврат — кнопкой «Домой».",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = onOpenSandbox, modifier = Modifier.fillMaxWidth()) {
                    Text("Открыть песочницу")
                }
            }
        }

        HorizontalDivider()

        if (!qingLinkActive) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.mirror_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (snapshot.mirroring) {
                            stringResource(R.string.mirror_running)
                        } else {
                            stringResource(R.string.mirror_idle)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(
                        onClick = { if (snapshot.mirroring) onStopMirror() else onStartMirror() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(
                                if (snapshot.mirroring) R.string.mirror_stop else R.string.mirror_start,
                            ),
                        )
                    }
                    if (snapshot.mirrorStoppedByScreen) {
                        Text(
                            text = stringResource(R.string.mirror_stopped_by_screen),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }

        if (!snapshot.touchBridgeEnabled) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.touch_service_off), style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = onOpenAccessibility, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.touch_service_open_settings))
                    }
                }
            }
        }

        if (snapshot.batteryOptimised) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.battery_optimised), style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = onFixBattery, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.battery_optimised_fix))
                    }
                }
            }
        }

        HorizontalDivider()

        Text(stringResource(R.string.diagnostics_title), style = MaterialTheme.typography.titleMedium)
        Text(
            text = "peer=${snapshot.peerBuild ?: "—"}  mode=${snapshot.mode ?: "—"}",
            style = MaterialTheme.typography.bodySmall,
        )
        snapshot.lastError?.let { error ->
            Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onExportLog, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.diagnostics_export))
            }
            OutlinedButton(onClick = onClearLog, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.diagnostics_clear))
            }
        }

        if (snapshot.connected) {
            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.connect_disconnect))
            }
        }
    }
}

@Composable
private fun StatusCard(snapshot: LinkStatusSnapshot) {
    val label = when {
        snapshot.connected -> stringResource(R.string.transport_ready)
        snapshot.lastError != null -> stringResource(R.string.error_transport_closed)
        else -> stringResource(R.string.transport_idle)
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Text(label, style = MaterialTheme.typography.titleLarge)
            Text(
                text = snapshot.peerBuild ?: "",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
