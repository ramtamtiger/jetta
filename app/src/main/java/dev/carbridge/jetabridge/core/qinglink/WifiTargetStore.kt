package dev.carbridge.jetabridge.core.qinglink

import android.content.Context
import dev.carbridge.jetabridge.core.link.WifiQrTarget

/** Keeps the last head-unit Wi-Fi Direct target scanned from its QR code. */
object WifiTargetStore {
    private const val PREFS = "qinglink_wifi_target"
    private const val KEY_NAME = "name"
    private const val KEY_ADDRESS = "address"
    private const val KEY_BOARD = "board"

    fun save(context: Context, target: WifiQrTarget) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_NAME, target.name)
            .putString(KEY_ADDRESS, target.address)
            .putString(KEY_BOARD, target.board)
            .apply()
    }

    fun load(context: Context): WifiQrTarget? {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val name = p.getString(KEY_NAME, null) ?: return null
        return WifiQrTarget(
            name = name,
            address = p.getString(KEY_ADDRESS, "") ?: "",
            board = p.getString(KEY_BOARD, "") ?: "",
        )
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
