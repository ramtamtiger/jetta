package dev.carbridge.jetabridge.core.sandbox

import android.content.Context
import android.content.pm.PackageManager
import dev.carbridge.jetabridge.core.diagnostics.Diag

/** Thin Shizuku wrapper used by the sandbox settings and privileged shell helper. */
object ShizukuSupport {
    private const val TAG = "Shizuku"
    const val REQUEST_CODE = 4107

    fun isAvailable(): Boolean = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean {
        if (!isAvailable()) return false
        return runCatching {
            rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestPermission() {
        if (!isAvailable()) return
        runCatching { rikka.shizuku.Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { Diag.log.warn(TAG, "SHIZUKU_REQUEST_FAILED ${it.message}") }
    }

    fun addPermissionListener(listener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener) {
        if (!isAvailable()) return
        runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(listener) }
    }

    fun removePermissionListener(listener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener) {
        runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(listener) }
    }

    fun openManager(context: Context) {
        val intent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.manager")
        if (intent != null) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
                .onFailure { Diag.log.warn(TAG, "SHIZUKU_MANAGER_OPEN_FAILED ${it.message}") }
        } else {
            Diag.log.warn(TAG, "SHIZUKU_MANAGER_NOT_INSTALLED")
        }
    }

    /** Runs a shell command with Shizuku privileges. Blocking; call from a background thread. */
    fun shell(command: String): String? {
        if (!isAvailable() || !hasPermission()) return null
        return runCatching {
            // Shizuku.newProcess is a private helper in API 13; invoke it reflectively so
            // the shell helper does not depend on a hidden Java API.
            val method = rikka.shizuku.Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                arrayOf<String>()::class.java,
                arrayOf<String>()::class.java,
                String::class.java,
            )
            method.isAccessible = true
            val process = method.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null,
            ) as Process
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            output.trim()
        }.onFailure { Diag.log.warn(TAG, "SHIZUKU_SHELL_FAILED ${it.message}") }.getOrNull()
    }
}
