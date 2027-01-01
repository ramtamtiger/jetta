package dev.carbridge.jetabridge.core.sandbox

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.drawable.toBitmap
import dev.carbridge.jetabridge.core.diagnostics.Diag

/**
 * Persistent bottom dock shown on the head-unit side of the isolated VirtualDisplay.
 *
 * 1.19.0: the rich dock is built defensively (per-tile fallback, staged logs and exception stack)
 * and, if it still cannot be built or attached, a minimal text-only dock is created with the
 * application context. This avoids one bad view/icon taking out the whole car-UI dock.
 */
class CarDock(
    private val context: Context,
    private val displayId: Int,
    private val dockHeightPx: Int,
    private val apps: List<SandboxApp>,
    private val onAppClick: (SandboxApp) -> Unit,
    private val onMediaKey: (Int) -> Unit,
    private val onAppClose: (SandboxApp) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: View? = null
    @Volatile private var runningPkgs: Set<String> = emptySet()
    private val tileBadges = mutableMapOf<String, TextView>()
    private val simpleTiles = mutableMapOf<String, TextView>()
    private var presentation: DockPresentation? = null
    private var shown = false

    @Volatile
    private var density: Float = 1.5f

    fun show(): Boolean {
        if (shown) return true
        val display: Display
        val displayContext: Context
        try {
            val dm = context.getSystemService(DisplayManager::class.java)
                ?: throw IllegalStateException("no DisplayManager")
            display = dm.getDisplay(displayId)
                ?: throw IllegalStateException("display $displayId not found")
            displayContext = context.createDisplayContext(display)
            density = displayContext.resources.displayMetrics.density.takeIf { it > 0f } ?: 1.5f
            Diag.log.info(TAG, "CAR_DOCK_STAGE display-context display=$displayId density=$density")
        } catch (t: Throwable) {
            logFailure("DISPLAY_CONTEXT", t)
            Diag.log.warn(TAG, "CAR_DOCK_CREATE_FAILED display=$displayId stage=display-context")
            return false
        }

        val heightPx = dockHeightPx.coerceAtLeast(px(50f))

        // 1) Rich dock with icons and horizontal scrolling. Every tile is isolated so that one
        // problematic label/icon cannot crash the complete dock (the 1.18.0 IndexOutOfBounds).
        var rich: View? = null
        try {
            rich = buildRich(displayContext)
            Diag.log.info(TAG, "CAR_DOCK_STAGE rich-built display=$displayId children=${(rich as? LinearLayout)?.childCount ?: -1}")
        } catch (t: Throwable) {
            logFailure("RICH_BUILD", t)
        }
        if (rich != null && attachDock(displayContext, display, rich, heightPx, "rich")) {
            return true
        }

        // 2) Minimal text-only dock built with the application context. No ImageView,
        // HorizontalScrollView or per-app drawable/typeface is touched here.
        var simple: View? = null
        try {
            simple = buildSimpleDock()
            Diag.log.info(TAG, "CAR_DOCK_STAGE simple-built display=$displayId children=${(simple as? LinearLayout)?.childCount ?: -1}")
        } catch (t: Throwable) {
            logFailure("SIMPLE_BUILD", t)
        }
        if (simple != null && attachDock(displayContext, display, simple, heightPx, "simple")) {
            return true
        }

        Diag.log.warn(TAG, "CAR_DOCK_CREATE_FAILED display=$displayId stage=both-builds")
        return false
    }

    private fun attachDock(
        displayContext: Context,
        display: Display,
        bar: View,
        heightPx: Int,
        kind: String,
    ): Boolean {
        val canDraw = runCatching { android.provider.Settings.canDrawOverlays(context) }.getOrDefault(false)
        try {
            val manager = displayContext.getSystemService(WindowManager::class.java)
                ?: throw IllegalStateException("no WindowManager for display $displayId")
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                heightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                x = 0
                y = 0
            }
            manager.addView(bar, params)
            wm = manager
            root = bar
            shown = true
            Diag.log.info(TAG, "CAR_DOCK_MODE overlay display=$displayId kind=$kind canDraw=$canDraw")
            return true
        } catch (t: Throwable) {
            Diag.log.warn(
                TAG,
                "CAR_DOCK_ADD_FAILED display=$displayId kind=$kind canDraw=$canDraw ${t.javaClass.simpleName}: ${t.message}",
            )
            logFailure("OVERLAY_ADD_$kind", t)
        }

        // Fallback that needs no SYSTEM_ALERT_WINDOW: Presentation window
        // (TYPE_PRESENTATION) on our own virtual display.
        if (bar.parent != null) {
            Diag.log.warn(TAG, "CAR_DOCK_PRESENTATION_SKIP display=$displayId reason=view-still-attached")
            return false
        }
        try {
            val pres = DockPresentation(displayContext, display, bar, heightPx)
            pres.show()
            presentation = pres
            root = bar
            shown = true
            Diag.log.info(TAG, "CAR_DOCK_MODE presentation display=$displayId kind=$kind")
            return true
        } catch (t: Throwable) {
            Diag.log.warn(
                TAG,
                "CAR_DOCK_PRESENTATION_FAILED display=$displayId kind=$kind ${t.javaClass.simpleName}: ${t.message}",
            )
            logFailure("PRESENTATION_$kind", t)
            return false
        }
    }

    private fun buildRich(displayContext: Context): View {
        val density = displayContext.resources.displayMetrics.density
        val bar = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(14, 22, 38))
            setPadding(dp(displayContext, 6f), dp(displayContext, 4f), dp(displayContext, 6f), dp(displayContext, 4f))
        }
        Diag.log.info(TAG, "CAR_DOCK_STAGE bar display=$displayId")

        // Scrollable app icon strip ("carousel").
        val scroll = HorizontalScrollView(displayContext).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
        }
        val iconRow = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        Diag.log.info(TAG, "CAR_DOCK_STAGE icon-row display=$displayId apps=${apps.size}")
        apps.forEachIndexed { index, app ->
            try {
                iconRow.addView(buildDockItem(displayContext, app, density))
                Diag.log.info(TAG, "CAR_DOCK_VIEW_ADDED pkg=${app.packageName} index=$index count=${iconRow.childCount}")
            } catch (t: Throwable) {
                logFailure("ITEM_${app.packageName}", t)
                try {
                    val fallback = TextView(displayContext).apply {
                        text = app.label
                        setTextColor(Color.WHITE)
                        textSize = 10f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER
                        setPadding(dp(displayContext, 4f), 0, dp(displayContext, 4f), 0)
                        isClickable = true
                        setOnClickListener {
                            Diag.log.info(TAG, "CAR_DOCK_ICON_TAP pkg=${app.packageName} label=${app.label} fallback=true")
                            onAppClick(app)
                        }
                    }
                    iconRow.addView(fallback, LinearLayout.LayoutParams(dp(displayContext, 92f), LinearLayout.LayoutParams.MATCH_PARENT))
                    Diag.log.info(TAG, "CAR_DOCK_VIEW_ADDED pkg=${app.packageName} index=$index count=${iconRow.childCount} fallback=true")
                } catch (t2: Throwable) {
                    logFailure("ITEM_FALLBACK_${app.packageName}", t2)
                }
            }
        }
        if (apps.isEmpty()) {
            val empty = TextView(displayContext).apply {
                text = "Нет приложений — выберите их в песочнице на телефоне"
                setTextColor(Color.argb(200, 255, 255, 255))
                textSize = 11f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(displayContext, 12f), 0, dp(displayContext, 12f), 0)
            }
            iconRow.addView(empty)
        }
        scroll.addView(
            iconRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL,
            ),
        )
        bar.addView(scroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        Diag.log.info(TAG, "CAR_DOCK_STAGE scroll-attached display=$displayId")

        // Divider + compact music control panel.
        val divider = View(displayContext).apply { setBackgroundColor(Color.argb(80, 255, 255, 255)) }
        bar.addView(
            divider,
            LinearLayout.LayoutParams(dp(displayContext, 1f), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                leftMargin = dp(displayContext, 6f)
                rightMargin = dp(displayContext, 4f)
            },
        )
        val mediaRow = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // addView(child, int) is an INDEX overload, not a width! Always pass explicit LayoutParams.
        mediaRow.addView(
            mediaButton(displayContext, "⏮", "Предыдущий трек") { onMediaKey(88) },
            LinearLayout.LayoutParams(dp(displayContext, 40f), LinearLayout.LayoutParams.MATCH_PARENT),
        )
        mediaRow.addView(
            mediaButton(displayContext, "⏯", "Пауза / воспроизведение") { onMediaKey(85) },
            LinearLayout.LayoutParams(dp(displayContext, 46f), LinearLayout.LayoutParams.MATCH_PARENT),
        )
        mediaRow.addView(
            mediaButton(displayContext, "⏭", "Следующий трек") { onMediaKey(87) },
            LinearLayout.LayoutParams(dp(displayContext, 40f), LinearLayout.LayoutParams.MATCH_PARENT),
        )
        bar.addView(mediaRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        Diag.log.info(TAG, "CAR_DOCK_STAGE media-attached display=$displayId")
        return bar
    }

    /** Last-resort dock: plain clickable text tiles, application context, no icons/scroll. */
    private fun buildSimpleDock(): View {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(14, 22, 38))
            setPadding(px(4f), px(3f), px(4f), px(3f))
        }
        if (apps.isEmpty()) {
            val empty = TextView(context).apply {
                text = "Нет приложений"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 12f * density)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(8f), 0, px(8f), 0)
            }
            bar.addView(empty, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        apps.forEachIndexed { index, app ->
            val tile = TextView(context).apply {
                text = app.label.take(12)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 11f * density)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(px(3f), 0, px(3f), 0)
                setBackgroundColor(Color.rgb(24, 38, 62))
                isClickable = true
                isFocusable = true
                contentDescription = app.label
                setOnClickListener {
                    if (app.packageName in runningPkgs) {
                        Diag.log.info(TAG, "CAR_DOCK_CLOSE pkg=${app.packageName} label=${app.label} simple=true gesture=icon-tap-running")
                        onAppClose(app)
                    } else {
                        Diag.log.info(TAG, "CAR_DOCK_ICON_TAP pkg=${app.packageName} label=${app.label} simple=true")
                        onAppClick(app)
                    }
                }
                setOnLongClickListener {
                    Diag.log.info(TAG, "CAR_DOCK_CLOSE pkg=${app.packageName} label=${app.label} gesture=long-press")
                    onAppClose(app)
                    true
                }
            }
            addPressFeedback(tile)
            simpleTiles[app.packageName] = tile
            if (app.packageName in runningPkgs) tile.text = "× ${app.label.take(10)}"
            bar.addView(tile, LinearLayout.LayoutParams(px(92f), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                leftMargin = px(1f)
                rightMargin = px(1f)
            })
            Diag.log.info(TAG, "CAR_DOCK_VIEW_ADDED pkg=${app.packageName} index=$index count=${bar.childCount} mode=simple")
        }
        val spacer = View(context)
        bar.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        val media = listOf(
            Triple("⏮", "Предыдущий трек", 88),
            Triple("⏯", "Пауза / воспроизведение", 85),
            Triple("⏭", "Следующий трек", 87),
        )
        media.forEach { (label, description, key) ->
            val button = TextView(context).apply {
                text = label
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 21f * density)
                gravity = Gravity.CENTER
                contentDescription = description
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = px(8f).toFloat()
                    setColor(Color.rgb(28, 48, 84))
                }
                setOnClickListener {
                    Diag.log.info(TAG, "CAR_DOCK_MEDIA_TAP key=$description simple=true")
                    onMediaKey(key)
                }
            }
            bar.addView(button, LinearLayout.LayoutParams(px(42f), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        return bar
    }

    private class DockPresentation(
        context: Context,
        display: Display,
        private val content: View,
        private val heightPx: Int,
    ) : Presentation(context, display) {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                )
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, heightPx)
                setGravity(Gravity.BOTTOM or Gravity.START)
            }
            setContentView(content)
            setCanceledOnTouchOutside(false)
        }
    }

    private fun buildDockItem(displayContext: Context, app: SandboxApp, density: Float): View {
        val container = LinearLayout(displayContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = app.label
            setPadding(dp(displayContext, 3f), dp(displayContext, 2f), dp(displayContext, 3f), dp(displayContext, 1f))
        }
        val iconView = ImageView(displayContext).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(loadIcon(displayContext, app))
        }
        val iconBox = android.widget.FrameLayout(displayContext)
        iconBox.addView(iconView, android.widget.FrameLayout.LayoutParams(dp(displayContext, 38f), dp(displayContext, 38f)))
        val badge = TextView(displayContext).apply {
            text = "×"
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(214, 48, 48))
            }
            visibility = if (app.packageName in runningPkgs) View.VISIBLE else View.GONE
        }
        iconBox.addView(
            badge,
            android.widget.FrameLayout.LayoutParams(dp(displayContext, 17f), dp(displayContext, 17f), Gravity.TOP or Gravity.END),
        )
        tileBadges[app.packageName] = badge
        container.addView(iconBox, LinearLayout.LayoutParams(dp(displayContext, 38f), dp(displayContext, 38f)))
        val label = TextView(displayContext).apply {
            text = app.label
            setTextColor(Color.WHITE)
            textSize = 10f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            typeface = Typeface.DEFAULT
        }
        container.addView(label, LinearLayout.LayoutParams(dp(displayContext, 80f), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(displayContext, 1f)
        })
        container.setOnClickListener {
            if (app.packageName in runningPkgs) {
                Diag.log.info(TAG, "CAR_DOCK_CLOSE pkg=${app.packageName} label=${app.label} gesture=icon-tap-running")
                onAppClose(app)
            } else {
                Diag.log.info(TAG, "CAR_DOCK_ICON_TAP pkg=${app.packageName} label=${app.label}")
                onAppClick(app)
            }
        }
        container.setOnLongClickListener {
            Diag.log.info(TAG, "CAR_DOCK_CLOSE pkg=${app.packageName} label=${app.label} gesture=long-press")
            onAppClose(app)
            true
        }
        addPressFeedback(container)
        // 92 x 60 dp = 138 x 90 px at 1280x720 / 240 dpi; comfortably above the enlarged
        // 136 x 60 px Jetta Link launcher hit area the user asked to match.
        val lp = LinearLayout.LayoutParams(dp(displayContext, 92f), LinearLayout.LayoutParams.MATCH_PARENT)
        container.layoutParams = lp
        return container
    }

    private fun mediaButton(displayContext: Context, label: String, description: String, action: () -> Unit): TextView {
        val tv = TextView(displayContext).apply {
            text = label
            textSize = 21f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = description
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(displayContext, 8f).toFloat()
                setColor(Color.rgb(28, 48, 84))
            }
            setOnClickListener {
                Diag.log.info(TAG, "CAR_DOCK_MEDIA_TAP key=$description")
                action()
            }
        }
        addPressFeedback(tv)
        return tv
    }

    /** 1.23.9: open apps get a red × badge and tapping their icon closes them. */
    fun setRunningPackages(pkgs: Set<String>) {
        runningPkgs = pkgs.toSet()
        main.post {
            val running = runningPkgs
            tileBadges.forEach { (pkg, badge) ->
                badge.visibility = if (pkg in running) View.VISIBLE else View.GONE
            }
            simpleTiles.forEach { (pkg, tile) ->
                val label = apps.firstOrNull { it.packageName == pkg }?.label ?: pkg
                tile.text = if (pkg in running) "× ${label.take(10)}" else label.take(12)
            }
            Diag.log.info(TAG, "CAR_DOCK_RUNNING_BADGES pkg=${running.joinToString(",")}")
        }
    }

    /** 1.23.1: press animation + audible click for native dock buttons. */
    private fun addPressFeedback(view: View) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.92f).scaleY(0.92f).alpha(0.72f).setDuration(60).start()
                    v.playSoundEffect(android.view.SoundEffectConstants.CLICK)
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(90).start()
                }
            }
            false
        }
    }

    private fun loadIcon(displayContext: Context, app: SandboxApp): Bitmap? {
        app.iconBase64?.let { encoded ->
            runCatching {
                val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()?.let { return it }
        }
        return runCatching {
            displayContext.packageManager.getApplicationIcon(app.packageName).toBitmap(48, 48)
        }.getOrNull()
    }

    private fun dp(ctx: Context, value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, ctx.resources.displayMetrics).toInt()

    private fun px(valueDp: Float): Int = (valueDp * density + 0.5f).toInt()

    private fun logFailure(stage: String, t: Throwable) {
        Diag.log.warn(TAG, "CAR_DOCK_BUILD_FAILED stage=$stage display=$displayId ${t.javaClass.simpleName}: ${t.message}")
        t.stackTraceToString().lineSequence().take(18).forEach { line ->
            Diag.log.warn(TAG, "  CAR_DOCK_STACK $line")
        }
    }

    fun setVisible(visible: Boolean) {
        val view = root ?: return
        main.post { view.visibility = if (visible) View.VISIBLE else View.GONE }
    }

    fun remove() {
        shown = false
        val view = root
        val manager = wm
        val pres = presentation
        root = null
        wm = null
        presentation = null
        if (pres != null) {
            runCatching { pres.dismiss() }
        }
        if (view != null && manager != null && pres == null) {
            runCatching { manager.removeView(view) }
        }
    }

    companion object {
        private const val TAG = "CarDock"
    }
}
