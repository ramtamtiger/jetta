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
    private const val KEY_LEGACY_MIRROR = "legacy_mirror"
    private const val KEY_NAV_ON_LEFT = "nav_on_left"
    private const val KEY_NAV_WIDTH_FRACTION = "nav_width_fraction"
    private const val KEY_SLOT_NAV = "slot_nav"
    private const val KEY_SLOT_SECOND = "slot_second"
    private const val KEY_SLOT_MUSIC = "slot_music"
    private const val KEY_AUTO_START_NAV = "auto_start_nav"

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

    // 1.16.2+: isolation is the default when Shizuku is available. If Shizuku is not ready,
    // QingLinkMirror automatically falls back to regular screen mirroring.
    fun isolation(context: Context): Boolean = prefs(context).getBoolean(KEY_ISOLATION, true)
    fun setIsolation(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ISOLATION, enabled).apply()
    }

    /** Legacy screen mirroring via MediaProjection. Off by default: car-UI is the main mode. */
    fun legacyMirror(context: Context): Boolean = prefs(context).getBoolean(KEY_LEGACY_MIRROR, false)
    fun setLegacyMirror(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LEGACY_MIRROR, enabled).apply()
    }

    /** Navigation pane side: left (default) = 2/3 left + 1/3 second on the right. */
    fun navOnLeft(context: Context): Boolean = prefs(context).getBoolean(KEY_NAV_ON_LEFT, true)
    fun setNavOnLeft(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NAV_ON_LEFT, enabled).apply()
    }

    /** Width of the navigation pane when two apps are open (0.55..0.85, default 0.75). */
    fun navWidthFraction(context: Context): Float =
        prefs(context).getFloat(KEY_NAV_WIDTH_FRACTION, 0.75f).coerceIn(0.55f, 0.85f)
    fun setNavWidthFraction(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_NAV_WIDTH_FRACTION, value.coerceIn(0.55f, 0.85f)).apply()
    }

    private fun shortcutKey(slot: String): String? = when (slot) {
        "nav" -> "shortcut_nav"
        "music" -> "shortcut_music"
        "phone" -> "shortcut_phone"
        "radio" -> "shortcut_radio"
        else -> null
    }
    fun shortcutApp(context: Context, shortcut: String): String? =
        shortcutKey(shortcut)?.let { prefs(context).getString(it, "")?.takeIf { v -> v.isNotBlank() } }
    fun setShortcutApp(context: Context, shortcut: String, pkg: String?) {
        val key = shortcutKey(shortcut) ?: return
        prefs(context).edit().putString(key, pkg ?: "").apply()
    }

    /** 1.23.3: launch Yandex Navigator as soon as the car-UI VirtualDisplay is ready. */
    fun autoStartNav(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_START_NAV, true)
    fun setAutoStartNav(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_START_NAV, enabled).apply()
    }

    /** Manual slot assignment: slot is nav|second|music, value is package name or "". */
    fun slotApp(context: Context, slot: String): String? {
        val key = when (slot) {
            "nav" -> KEY_SLOT_NAV
            "second" -> KEY_SLOT_SECOND
            "music" -> KEY_SLOT_MUSIC
            else -> return null
        }
        return prefs(context).getString(key, "")?.takeIf { it.isNotBlank() }
    }
    fun setSlotApp(context: Context, slot: String, pkg: String?) {
        val key = when (slot) {
            "nav" -> KEY_SLOT_NAV
            "second" -> KEY_SLOT_SECOND
            "music" -> KEY_SLOT_MUSIC
            else -> return
        }
        prefs(context).edit().putString(key, pkg ?: "").apply()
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
