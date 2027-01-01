package dev.carbridge.jetabridge.core.transport

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import dev.carbridge.jetabridge.core.diagnostics.Diag

/**
 * Keeps the link alive while the phone screen is off and optionally keeps the screen dim
 * (plus Wi-Fi radio active) for screen mirroring.
 */
class LinkWakeLock(private val context: Context) {
    private var cpuLock: PowerManager.WakeLock? = null
    private var dimLock: PowerManager.WakeLock? = null
    private val wifiLocks = mutableListOf<WifiManager.WifiLock>()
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
            // 1.17.0: keep the phone screen fully awake while casting. SCREEN_DIM_WAKE_LOCK
            // let HyperOS turn the panel effectively dark, and the Wi-Fi Direct link died
            // together with the display. A bright wake lock also wakes the screen on acquire.
            val created = power.newWakeLock(
                @Suppress("DEPRECATION")
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "$TAG:screen-bright",
            )
            created.setReferenceCounted(false)
            runCatching {
                created.acquire()
                dimLock = created
                dimHeld = true
                Diag.log.info(TAG, "SCREEN_WAKE_LOCK_ACQUIRED mode=bright")
            }.onFailure { Diag.log.warn(TAG, "SCREEN_WAKE_LOCK_FAILED ${it.message}") }
        }
        if (!dimScreen) releaseDim()
        if (wifi && !wifiHeld) {
            val wm = context.getSystemService(WifiManager::class.java)
            // LOW_LATENCY (API 29+) is the modern replacement for HIGH_PERF and is better
            // suited to a long-lived Wi-Fi Direct casting link while the screen is off.
            // 1.23.5: exact Jetta Link 0.8.5 pattern. It holds no screen wake lock; for Wi-Fi it
            // uses WifiLock(3) HIGH_PERF twice: the QingLink SDK's "qinglink" lock plus
            // SessionPower's "vehicle-wifi" lock. LOW_LATENCY is not used there at all.
            // Our transport does not initialize SDK WifiUtils, so hold both HIGH_PERF locks here.
            @Suppress("DEPRECATION")
            val modes = listOf(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF to "full-high-perf:qinglink",
                WifiManager.WIFI_MODE_FULL_HIGH_PERF to "full-high-perf:vehicle",
            )
            if (wm == null) Diag.log.warn(TAG, "WIFI_LOCK_FAILED no WifiManager")
            modes.forEach { (mode, modeName) ->
                val created = runCatching { wm?.createWifiLock(mode, "$TAG:$modeName") }.getOrNull()
                if (created != null) {
                    created.setReferenceCounted(false)
                    runCatching {
                        created.acquire()
                        wifiLocks.add(created)
                        Diag.log.info(TAG, "WIFI_LOCK_ACQUIRED mode=$modeName")
                    }.onFailure { Diag.log.warn(TAG, "WIFI_LOCK_FAILED mode=$modeName ${it.message}") }
                } else if (wm != null) {
                    Diag.log.warn(TAG, "WIFI_LOCK_FAILED mode=$modeName no lock")
                }
            }
            wifiHeld = wifiLocks.isNotEmpty()
            if (wifiHeld) Diag.log.info(TAG, "SESSION_POWER_ACQUIRED screenWake=false wifi=true highPerfLocks=${wifiLocks.size}")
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
        wifiLocks.forEach { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wifiLocks.clear()
        wifiHeld = false
        Diag.log.info(TAG, "WIFI_LOCK_RELEASED")
    }

    val isHeld: Boolean get() = cpuHeld

    private companion object {
        const val TAG = "LinkWakeLock"
    }
}
