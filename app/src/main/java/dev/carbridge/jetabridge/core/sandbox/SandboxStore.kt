package dev.carbridge.jetabridge.core.sandbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SandboxApp(
    val packageName: String,
    val label: String,
    val iconBase64: String? = null,
)

/** Persistent list of apps shown by the sandbox launcher. */
object SandboxStore {
    private const val PREFS = "sandbox_prefs"
    private const val KEY_APPS = "apps"
    private const val KEY_FORCE_LANDSCAPE = "force_landscape"
    private const val KEY_AUTO_CONNECT = "auto_connect"
    private const val KEY_MUTE_AUDIO = "mute_audio"
    private const val KEY_DIM_SCREEN = "dim_screen"
    private const val KEY_BLUETOOTH_TRIGGER = "bluetooth_trigger"
    private const val KEY_BLUETOOTH_MAC = "bluetooth_mac"
    private const val KEY_BLUETOOTH_NAME = "bluetooth_name"
    private const val KEY_ISOLATION = "isolation"

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoConnect(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_CONNECT, true)
    fun setAutoConnect(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
    }

    fun muteAudio(context: Context): Boolean = prefs(context).getBoolean(KEY_MUTE_AUDIO, true)
    fun setMuteAudio(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MUTE_AUDIO, enabled).apply()
    }

    fun dimScreen(context: Context): Boolean = prefs(context).getBoolean(KEY_DIM_SCREEN, true)
    fun setDimScreen(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DIM_SCREEN, enabled).apply()
    }

    fun isolation(context: Context): Boolean = prefs(context).getBoolean(KEY_ISOLATION, false)
    fun setIsolation(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ISOLATION, enabled).apply()
    }

    fun bluetoothTrigger(context: Context): Boolean = prefs(context).getBoolean(KEY_BLUETOOTH_TRIGGER, false)
    fun setBluetoothTrigger(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BLUETOOTH_TRIGGER, enabled).apply()
    }

    fun bluetoothDeviceMac(context: Context): String = prefs(context).getString(KEY_BLUETOOTH_MAC, "") ?: ""
    fun bluetoothDeviceName(context: Context): String = prefs(context).getString(KEY_BLUETOOTH_NAME, "") ?: ""
    fun setBluetoothDevice(context: Context, mac: String, name: String) {
        prefs(context).edit().putString(KEY_BLUETOOTH_MAC, mac).putString(KEY_BLUETOOTH_NAME, name).apply()
    }

    fun load(context: Context): List<SandboxApp> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_APPS, null)
            ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val pkg = item.optString("package", "")
                    if (pkg.isBlank()) continue
                    add(
                        SandboxApp(
                            packageName = pkg,
                            label = item.optString("label", pkg),
                            iconBase64 = item.optString("icon", "").takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, apps: List<SandboxApp>) {
        val array = JSONArray()
        apps.forEach { app ->
            array.put(
                JSONObject()
                    .put("package", app.packageName)
                    .put("label", app.label)
                    .put("icon", app.iconBase64 ?: ""),
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APPS, array.toString())
            .apply()
    }

    fun forceLandscape(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_FORCE_LANDSCAPE, false)

    fun setForceLandscape(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FORCE_LANDSCAPE, enabled)
            .apply()
    }
}
