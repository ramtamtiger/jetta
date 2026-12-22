package dev.carbridge.jetabridge.core.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * One snapshot of the conditions the app is running under.
 *
 * Foreground services get killed by the battery optimiser and by background restrictions far
 * more often than by bugs. When a user reports "it stops working after a while", these are
 * the numbers that explain why, so they belong in the log next to the connection state.
 */
data class HealthSnapshot(
    val heapUsedMb: Long,
    val heapMaxMb: Long,
    val backgroundRestricted: Boolean,
    val batteryOptimisationIgnored: Boolean,
    val powerSaveMode: Boolean,
    val linkIdleMs: Long,
) {
    fun format(): String = buildString {
        append("HEALTH heapMb=")
        append(heapUsedMb)
        append('/')
        append(heapMaxMb)
        append(" backgroundRestricted=")
        append(backgroundRestricted)
        append(" batteryExempt=")
        append(batteryOptimisationIgnored)
        append(" powerSave=")
        append(powerSaveMode)
        append(" linkIdleMs=")
        append(linkIdleMs)
    }

    companion object {
        fun capture(context: Context, linkIdleMs: Long): HealthSnapshot {
            val runtime = Runtime.getRuntime()
            val heapUsed = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
            val heapMax = runtime.maxMemory() / (1024 * 1024)

            val activityManager = context.getSystemService(ActivityManager::class.java)
            val restricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                activityManager?.isBackgroundRestricted ?: false
            } else {
                false
            }

            val power = context.getSystemService(PowerManager::class.java)
            val exempt = power?.isIgnoringBatteryOptimizations(context.packageName) ?: false
            val powerSave = power?.isPowerSaveMode ?: false

            return HealthSnapshot(
                heapUsedMb = heapUsed,
                heapMaxMb = heapMax,
                backgroundRestricted = restricted,
                batteryOptimisationIgnored = exempt,
                powerSaveMode = powerSave,
                linkIdleMs = linkIdleMs,
            )
        }
    }
}
