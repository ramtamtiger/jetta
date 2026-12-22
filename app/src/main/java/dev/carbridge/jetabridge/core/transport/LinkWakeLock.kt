package dev.carbridge.jetabridge.core.transport

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import dev.carbridge.jetabridge.core.diagnostics.Diag

/**
 * Keeps the link alive while the phone screen is off and optionally keeps the screen dim
 * (plus Wi-Fi radio active) for screen mirroring.
 */
class LinkWakeLock(private val context: Context) {
    private var cpuLock: PowerManager.WakeLock? = null
    private var dimLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuHeld = false
    private var dimHeld = false
    private var wifiHeld = false

    fun acquire(wifi: Boolean = false, dimScreen: Boolean = false) {
        val power = context.getSystemService(PowerManager::class.java)
        if (!cpuHeld && power != null) {
            val created = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$TAG:jetta-bridge",
            )
            created.setReferenceCounted(false)
            runCatching {
                created.acquire()
                cpuLock = created
                cpuHeld = true
                Diag.log.info(TAG, "WAKE_LOCK acquired")
            }.onFailure { Diag.log.error(TAG, "WAKE_LOCK failed: ${it.message}") }
        }
        if (dimScreen && !dimHeld && power != null) {
            val created = power.newWakeLock(
                @Suppress("DEPRECATION")
                PowerManager.SCREEN_DIM_WAKE_LOCK,
                "$TAG:dim",
            )
            created.setReferenceCounted(false)
            runCatching {
                created.acquire()
                dimLock = created
                dimHeld = true
                Diag.log.info(TAG, "SCREEN_WAKE_LOCK_ACQUIRED mode=dim")
            }.onFailure { Diag.log.warn(TAG, "SCREEN_WAKE_LOCK_FAILED ${it.message}") }
        }
        if (!dimScreen) releaseDim()
        if (wifi && !wifiHeld) {
            val wm = context.getSystemService(WifiManager::class.java)
            val created = runCatching {
                wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$TAG:wifi")
            }.getOrNull()
            if (created != null) {
                created.setReferenceCounted(false)
                runCatching {
                    created.acquire()
                    wifiLock = created
                    wifiHeld = true
                    Diag.log.info(TAG, "WIFI_LOCK_ACQUIRED mode=full-high-perf")
                }.onFailure { Diag.log.warn(TAG, "WIFI_LOCK_FAILED ${it.message}") }
            } else {
                Diag.log.warn(TAG, "WIFI_LOCK_FAILED no WifiManager")
            }
        }
        if (!wifi) releaseWifi()
    }

    fun release() {
        if (cpuHeld) {
            runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
            cpuLock = null
            cpuHeld = false
            Diag.log.info(TAG, "WAKE_LOCK released")
        }
        releaseDim()
        releaseWifi()
    }

    private fun releaseDim() {
        if (!dimHeld) return
        runCatching { dimLock?.takeIf { it.isHeld }?.release() }
        dimLock = null
        dimHeld = false
        Diag.log.info(TAG, "SCREEN_WAKE_LOCK_RELEASED")
    }

    private fun releaseWifi() {
        if (!wifiHeld) return
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
        wifiHeld = false
        Diag.log.info(TAG, "WIFI_LOCK_RELEASED")
    }

    val isHeld: Boolean get() = cpuHeld

    private companion object {
        const val TAG = "LinkWakeLock"
    }
}
