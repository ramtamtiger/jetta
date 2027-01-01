package dev.carbridge.jetabridge.core.bluetooth

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.sandbox.SandboxStore
import dev.carbridge.jetabridge.ui.SandboxActivity
import dev.carbridge.jetabridge.LinkService
import dev.carbridge.jetabridge.core.qinglink.QingLinkClient
import dev.carbridge.jetabridge.core.qinglink.QingLinkMirror
import dev.carbridge.jetabridge.core.sandbox.SandboxIsolation

/**
 * Starts JettaBridge when the user-selected Bluetooth device (usually the head unit) connects.
 *
 * Android 10+ blocks background activity starts, so the broadcast first tries to open the
 * sandbox activity directly and always posts a notification whose tap opens it with the
 * BLUETOOTH_TRIGGER flag (which starts auto-connect + mirror consent).
 */
class BluetoothTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val isConnected = action == BluetoothDevice.ACTION_ACL_CONNECTED
        val isDisconnected = action == BluetoothDevice.ACTION_ACL_DISCONNECTED
        if (!isConnected && !isDisconnected) return
        val device = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        }.onFailure {
            Diag.log.warn(TAG, "BLUETOOTH_TRIGGER_EXTRA_FAILED ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull() ?: return
        val address = runCatching { device.address }.getOrNull() ?: "?"
        val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "?"
        if (isDisconnected) {
            Diag.log.info(TAG, "BLUETOOTH_ACL_DISCONNECTED name=$name mac=$address")
        } else {
            Diag.log.info(TAG, "BLUETOOTH_ACL_CONNECTED name=$name mac=$address")
        }
        if (!SandboxStore.bluetoothTrigger(context)) {
            Diag.log.info(TAG, "BLUETOOTH_TRIGGER_DISABLED reason=${if (isConnected) "acl-connected" else "acl-disconnected"}")
            return
        }
        val wantedMac = SandboxStore.bluetoothDeviceMac(context)
        if (wantedMac.isBlank()) {
            Diag.log.info(TAG, "BLUETOOTH_TRIGGER ignored (no device selected) connectedMac=$address")
            return
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Diag.log.warn(TAG, "BLUETOOTH_TRIGGER ignored (BLUETOOTH_CONNECT not granted)")
            return
        }
        if (!address.equals(wantedMac, ignoreCase = true)) {
            Diag.log.info(TAG, "BLUETOOTH_TRIGGER other device name=$name mac=$address wanted=$wantedMac")
            return
        }
        if (isDisconnected) {
            Diag.log.info(TAG, "BLUETOOTH_TRIGGER_LOST device=$name mac=$address action=acl-disconnected")
            runCatching {
                QingLinkClient.disconnect()
                QingLinkMirror.stopCasting()
                SandboxIsolation.releaseExternal()
                LinkService.stopQingLinkSession(context)
            }.onFailure {
                Diag.log.warn(TAG, "BLUETOOTH_TRIGGER_LOST_STOP_FAILED ${it.javaClass.simpleName}: ${it.message}")
            }
            orCatchCancel(context)
            return
        }
        Diag.log.info(TAG, "BLUETOOTH_TRIGGER device=$name mac=$address action=acl-connected")
        triggerNow(context, name, "acl")
    }

    private fun orCatchCancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }

    companion object {
        private const val TAG = "BluetoothTrigger"
        const val CHANNEL_ID = "jetta_bt_trigger"
        const val NOTIFICATION_ID = 41741

        /** Shared by the real broadcast and the "Проверить" button in settings. */
        fun triggerNow(context: Context, name: String, source: String) {
            val launch = Intent(context, SandboxActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                .putExtra(SandboxActivity.EXTRA_BLUETOOTH_TRIGGER, true)
            val started = runCatching { context.startActivity(launch) }
                .onFailure {
                    Diag.log.warn(TAG, "BLUETOOTH_TRIGGER_ACTIVITY_FAILED ${it.javaClass.simpleName}: ${it.message}")
                }
                .isSuccess
            Diag.log.info(TAG, "BLUETOOTH_TRIGGER source=$source activityStarted=$started")
            showConnectNotification(context, name)
        }

        private fun showConnectNotification(context: Context, name: String) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java)
                    ?: throw IllegalStateException("no NotificationManager")
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Автоподключение по Bluetooth",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "Магнитола подключилась по Bluetooth — нажмите, чтобы открыть JettaBridge" }
                nm.createNotificationChannel(channel)
                val tap = Intent(context, SandboxActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(SandboxActivity.EXTRA_BLUETOOTH_TRIGGER, true)
                val pi = PendingIntent.getActivity(
                    context,
                    1001,
                    tap,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val notification = Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentTitle("JettaBridge: подключение к магнитоле")
                    .setContentText(if (name.isNotBlank()) "$name подключён — нажмите, чтобы подключиться" else "Нажмите, чтобы подключиться")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .build()
                nm.notify(NOTIFICATION_ID, notification)
                Diag.log.info(TAG, "BLUETOOTH_TRIGGER_NOTIFICATION shown device=$name")
            }.onFailure {
                Diag.log.warn(TAG, "BLUETOOTH_TRIGGER_NOTIFICATION_FAILED ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }
}
