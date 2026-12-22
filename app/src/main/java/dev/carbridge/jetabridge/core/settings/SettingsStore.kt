package dev.carbridge.jetabridge.core.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Typed application settings.
 *
 * Every value has a schema-level default, so a fresh install and an upgraded install with
 * missing keys behave identically — there is no "unset" branch to forget.
 */
class SettingsStore(private val context: Context) {

    data class MirrorSettings(
        val width: Int = 1280,
        val height: Int = 720,
        val bitrate: Int = 4_000_000,
        val keepScreenOn: Boolean = true,
    )

    data class WifiEndpoint(val host: String, val port: Int)

    val mirror: Flow<MirrorSettings> = context.dataStore.data.map { prefs ->
        MirrorSettings(
            width = prefs[KEY_MIRROR_WIDTH] ?: 1280,
            height = prefs[KEY_MIRROR_HEIGHT] ?: 720,
            bitrate = prefs[KEY_MIRROR_BITRATE] ?: 4_000_000,
            keepScreenOn = prefs[KEY_KEEP_SCREEN_ON] ?: true,
        )
    }

    val lastWifiEndpoint: Flow<WifiEndpoint?> = context.dataStore.data.map { prefs ->
        val host = prefs[KEY_WIFI_HOST] ?: return@map null
        val port = prefs[KEY_WIFI_PORT] ?: return@map null
        WifiEndpoint(host, port)
    }

    suspend fun setMirrorResolution(width: Int, height: Int) {
        context.dataStore.edit { prefs ->
            prefs[KEY_MIRROR_WIDTH] = width
            prefs[KEY_MIRROR_HEIGHT] = height
        }
    }

    suspend fun setBitrate(bitrate: Int) {
        context.dataStore.edit { prefs -> prefs[KEY_MIRROR_BITRATE] = bitrate.coerceIn(500_000, 20_000_000) }
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[KEY_KEEP_SCREEN_ON] = enabled }
    }

    suspend fun setLastWifiEndpoint(host: String, port: Int) {
        context.dataStore.edit { prefs ->
            prefs[KEY_WIFI_HOST] = host
            prefs[KEY_WIFI_PORT] = port
        }
    }

    private companion object {
        val KEY_MIRROR_WIDTH = intPreferencesKey("mirror_width")
        val KEY_MIRROR_HEIGHT = intPreferencesKey("mirror_height")
        val KEY_MIRROR_BITRATE = intPreferencesKey("mirror_bitrate")
        val KEY_KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val KEY_WIFI_HOST = stringPreferencesKey("wifi_host")
        val KEY_WIFI_PORT = intPreferencesKey("wifi_port")
    }
}
