package dev.carbridge.jetabridge.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.sandbox.SandboxApp
import dev.carbridge.jetabridge.core.sandbox.SandboxIsolation
import dev.carbridge.jetabridge.core.sandbox.SandboxStore

/**
 * 1.22.0: the Jetta Play car-UI (jetta_face.html) rendered on the isolated VirtualDisplay.
 * Started by SandboxIsolation via privileged shell (`am start --display <id> ...`) and kept
 * behind real multi-window applications. JS actions are bridged to SandboxIsolation.
 */
class CarFaceActivity : ComponentActivity() {
    private var web: WebView? = null

    @Volatile
    private var pageReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        Diag.log.info("CarFace", "CAR_FACE_ACTIVITY_CREATED display=${display?.displayId}")
        val view = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(4, 6, 12))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "JettaHost")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(w: WebView, url: String?) {
                    super.onPageFinished(w, url)
                    pageReady = true
                    val hook = runCatching {
                        assets.open("car_face_bridge.js").bufferedReader().use { it.readText() }
                    }.getOrNull() ?: return
                    w.evaluateJavascript(hook, null)
                    Diag.log.info("CarFace", "CAR_FACE_BRIDGE_INJECTED url=$url")
                }
            }
            loadUrl("file:///android_asset/jetta_face.html")
        }
        web = view
        setContentView(view)
    }

    override fun onDestroy() {
        if (current === this) current = null
        web?.removeJavascriptInterface("JettaHost")
        web?.destroy()
        web = null
        super.onDestroy()
    }

    private inner class Bridge {
        @JavascriptInterface
        fun mediaKey(action: String) {
            val code = when (action) {
                "prev" -> 88
                "next" -> 87
                else -> 85
            }
            Diag.log.info("CarFace", "CAR_FACE_MEDIA action=$action code=$code")
            SandboxIsolation.sendMediaKey(code)
        }

        @JavascriptInterface
        fun showAppDrawer() {
            runOnUiThread { showDrawer() }
        }

        @JavascriptInterface
        fun launchShortcut(shortcut: String) {
            runOnUiThread { launchShortcutInternal(shortcut) }
        }

        @JavascriptInterface
        fun launchApp(pkg: String) {
            runOnUiThread { launchPackage(pkg) }
        }

        @JavascriptInterface
        fun openSettings() {
            runOnUiThread {
                Diag.log.info("CarFace", "CAR_FACE_SETTINGS_TAP")
                val res = runCatching {
                    dev.carbridge.jetabridge.core.sandbox.ShizukuSupport.exec(
                        "am start --user 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                            "-n $packageName/dev.carbridge.jetabridge.ui.SandboxActivity",
                    )
                }.getOrNull()
                Diag.log.info("CarFace", "CAR_FACE_SETTINGS_OPEN exit=${res?.first} output=${res?.second?.take(100)}")
            }
        }
    }

    private fun loadApp(pkg: String, label: String): SandboxApp {
        val selected = SandboxStore.load(this).firstOrNull { it.packageName == pkg }
        if (selected != null) return selected
        val pm = packageManager
        val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(label.ifBlank { pkg })
        return SandboxApp(pkg, name, null)
    }

    private fun launchPackage(pkg: String) {
        val app = loadApp(pkg, pkg)
        Diag.log.info("CarFace", "CAR_FACE_LAUNCH pkg=$pkg label=${app.label}")
        if (SandboxIsolation.launch(this, app)) return
        // fallback: open on the default display (e.g. Dialer)
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { Diag.log.warn("CarFace", "CAR_FACE_LAUNCH_FAILED pkg=$pkg ${it.message}") }
        }
    }

    private fun launchShortcutInternal(shortcut: String) {
        Diag.log.info("CarFace", "CAR_FACE_SHORTCUT shortcut=$shortcut")
        if (shortcut != "settings") {
            val mapped = SandboxStore.shortcutApp(this, shortcut)
            if (!mapped.isNullOrBlank()) {
                Diag.log.info("CarFace", "CAR_FACE_SHORTCUT_MAPPED shortcut=$shortcut pkg=$mapped")
                launchPackage(mapped)
                return
            }
        }
        if (shortcut == "phone") {
            // 1.23.6: never open the system dialer implicitly. The old ACTION_DIAL stub opened
            // Xiaomi's dialer with its saved/test number 1000000 on every tap of the phone tile.
            Diag.log.info("CarFace", "CAR_FACE_DIALER_SUPPRESSED shortcut=phone -> app drawer")
            showDrawer()
            return
        }
        if (shortcut == "settings") {
            Bridge().openSettings()
            return
        }
        val candidates = when (shortcut) {
            "nav" -> listOf("ru.yandex.yandexnavi", "ru.yandex.yandexmaps", "ru.dublgis.dgismobile", "com.google.android.apps.maps", "com.waze", "ru.navikey")
            "music" -> listOf("ru.yandex.music", "com.uma.musicvk", "com.spotify.music", "com.google.android.apps.youtube.music", "com.soundcloud.android", "com.deezer.android.app", "com.aspiro.tidal")
            else -> emptyList()
        }
        val pkg = candidates.firstOrNull { p -> packageManager.getLaunchIntentForPackage(p) != null }
        if (pkg == null) {
            showDrawer()
            return
        }
        launchPackage(pkg)
    }

    private fun showDrawer() {
        val apps = SandboxStore.load(this)
        if (apps.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Jetta Play")
                .setMessage("Добавьте приложения в Jetta Play на телефоне.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        Diag.log.info("CarFace", "CAR_FACE_DRAWER apps=${apps.size}")
        AlertDialog.Builder(this)
            .setTitle("Jetta Play")
            .setItems(apps.map { it.label }.toTypedArray()) { _, which ->
                launchPackage(apps[which].packageName)
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    companion object {
        @Volatile
        private var current: CarFaceActivity? = null

        /** 1.23.8: stop WebView animation/GPU work whenever real apps cover the home face. */
        @JvmStatic
        fun setFaceOccluded(occluded: Boolean) {
            val activity = current ?: return
            activity.runOnUiThread {
                val w = activity.web ?: return@runOnUiThread
                if (occluded) {
                    w.onPause()
                    w.visibility = View.GONE
                } else {
                    w.visibility = View.VISIBLE
                    w.onResume()
                    w.resumeTimers()
                }
                Diag.log.info("CarFace", "CAR_FACE_OCCLUDED hidden=$occluded")
            }
        }

        /** Called when the isolated display is released. */
        fun finishInstance() {
            val activity = current ?: return
            activity.runOnUiThread {
                runCatching { activity.finish() }
            }
        }
    }
}
