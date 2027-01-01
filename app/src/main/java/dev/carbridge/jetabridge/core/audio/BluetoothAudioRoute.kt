package dev.carbridge.jetabridge.core.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import dev.carbridge.jetabridge.core.diagnostics.Diag
import kotlin.math.roundToInt

/**
 * 1.22.1: send ALL media sound over Bluetooth (A2DP/BLE), never PCM capture or phone-only route.
 * Android chooses the actual output; an app cannot force A2DP if the BT media profile is absent,
 * so we clear mute remnants, raise a zero music stream and put audio into NORMAL media mode.
 */
object BluetoothAudioRoute {
    private const val TAG = "AudioRoute"

    fun routeAllToBluetooth(context: Context): Boolean {
        val app = context.applicationContext
        val am = app.getSystemService(AudioManager::class.java) ?: return false
        runCatching { AudioRouteMute.restore(app) }
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val before = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (before == 0 && max > 0) {
            val target = (max * 0.7f).roundToInt().coerceIn(1, max)
            val set = runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
            Diag.log.info(
                TAG,
                "MEDIA_VOLUME_RESTORED before=$before after=${am.getStreamVolume(AudioManager.STREAM_MUSIC)} " +
                    "target=$target max=$max ok=${set.isSuccess}",
            )
        }
        // 1.23.7: NEVER touch SCO, speakerphone or AudioManager.mode here. The old SCO fallback
        // (startBluetoothSco + MODE_IN_COMMUNICATION) made the car HFP kit place a call to
        // 1000000 on every launch/shortcut. Media is routed to A2DP/BLE by the system only.
        val devices = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
        val a2dp = devices.any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
        val names = devices.joinToString(",") { "${it.type}:${it.productName}" }
        Diag.log.info(
            TAG,
            "AUDIO_ROUTE_POLICY target=bluetooth a2dp=$a2dp stream=${AudioManager.STREAM_MUSIC} " +
                "volume=${am.getStreamVolume(AudioManager.STREAM_MUSIC)} max=$max mode=${am.mode} outputs=$names",
        )
        Diag.log.info(TAG, "AUDIO_ROUTE_BT connected=$a2dp scoFallback=disabled outputs=${devices.size} isMusicActive=${am.isMusicActive}")
        if (!a2dp) {
            Diag.log.warn(TAG, "AUDIO_ROUTE_BT_UNAVAILABLE hint=enable-JETTA-BT-media-profile-A2DP-and-select-BT-audio-on-HU")
        }
        return a2dp
    }

    /** True when media is currently flowing to a Bluetooth A2DP/BLE output. */
    fun bluetoothConnected(context: Context): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            }
        }.getOrDefault(false)
    }
}
