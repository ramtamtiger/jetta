package dev.carbridge.jetabridge.core.mirror

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.link.TouchEvent
import dev.carbridge.jetabridge.core.sandbox.SandboxIsolation
import dev.carbridge.jetabridge.ui.SandboxActivity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility service that replays head-unit touches as local gestures.
 *
 * Scope is deliberately narrow: [android:canRetrieveWindowContent] is false in
 * `res/xml/mirror_touch_service.xml`, so the service can inject gestures but cannot read
 * what is on screen. Nothing about other apps' content is available to it.
 *
 * A stroke needs a path and a duration up front, so a finger-down is buffered until the
 * matching finger-up (or a timeout) arrives; only then is one gesture dispatched. That keeps
 * swipe velocity and long-press timing correct instead of guessing per sample.
 */
class MirrorTouchService : AccessibilityService() {

    private data class PendingGesture(
        val gestureId: Int,
        val points: MutableList<TouchCoordinateMapper.Point> = mutableListOf(),
        val startedAtMs: Long = System.currentTimeMillis(),
        var lastEventMs: Long = System.currentTimeMillis(),
    )

    private val pending = ConcurrentHashMap<Int, PendingGesture>()
    private val log = Diag.log
    private val gestureInFlight = AtomicBoolean(false)
    private val overlayHandler = Handler(Looper.getMainLooper())
    private var overlayView: View? = null
    private var virtualOverlayView: View? = null
    private var virtualOverlayWm: WindowManager? = null
    private var virtualOverlayDisplayId: Int = -1

    override fun onServiceConnected() {
        instance = this
        log.info(TAG, "Touch bridge service connected")
        syncSandboxOverlay()
        syncVirtualOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally unused: this service never inspects other apps' windows.
    }

    override fun onInterrupt() {
        pending.clear()
        log.warn(TAG, "Touch bridge interrupted, pending gestures dropped")
    }

    override fun onDestroy() {
        removeSandboxOverlay()
        removeVirtualOverlay()
        instance = null
        pending.clear()
        super.onDestroy()
    }

    /** Adds the ⌂ button on the isolated VirtualDisplay shown on the head unit. */
    private fun syncVirtualOverlay() {
        val wanted = virtualOverlayWantedId
        if (wanted < 0) {
            removeVirtualOverlay()
            return
        }
        if (virtualOverlayView != null && virtualOverlayDisplayId == wanted) return
        removeVirtualOverlay()
        runCatching {
            val dm = getSystemService(DisplayManager::class.java)
                ?: throw IllegalStateException("no DisplayManager")
            val display = dm.getDisplay(wanted) ?: throw IllegalStateException("display $wanted not found")
            val displayContext = createDisplayContext(display)
            val wm = displayContext.getSystemService(WINDOW_SERVICE) as? WindowManager
                ?: throw IllegalStateException("no WindowManager for display $wanted")
            val displayDensity = displayContext.resources.displayMetrics.density
            val size = (52 * displayDensity).toInt()
            val button = TextView(displayContext).apply {
                text = "☰"
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                contentDescription = "Меню приложений"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 26 * displayDensity
                    setColor(Color.argb(225, 20, 58, 120))
                }
                elevation = 8f
                setOnClickListener {
                    Diag.log.info(TAG, "SANDBOX_HOME_OVERLAY_VIRTUAL clicked display=$wanted")
                    SandboxIsolation.launchHome(this@MirrorTouchService)
                }
            }
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (10 * displayDensity).toInt()
                y = (10 * displayDensity).toInt()
            }
            wm.addView(button, params)
            virtualOverlayView = button
            virtualOverlayWm = wm
            virtualOverlayDisplayId = wanted
            Diag.log.info(TAG, "SANDBOX_HOME_OVERLAY_VIRTUAL shown display=$wanted")
        }.onFailure {
            Diag.log.warn(TAG, "SANDBOX_HOME_OVERLAY_VIRTUAL_ERROR display=$wanted ${it.javaClass.simpleName}: ${it.message}")
            SandboxIsolation.onOverlayFailure("${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun removeVirtualOverlay() {
        val view = virtualOverlayView
        val wm = virtualOverlayWm
        virtualOverlayView = null
        virtualOverlayWm = null
        virtualOverlayDisplayId = -1
        if (view != null && wm != null) {
            runCatching {
                wm.removeView(view)
                Diag.log.info(TAG, "SANDBOX_HOME_OVERLAY_VIRTUAL removed")
            }
        }
    }

    private fun syncSandboxOverlay() {
        if (overlayWanted) showSandboxOverlay() else removeSandboxOverlay()
    }

    private fun showSandboxOverlay() {
        if (overlayView != null) return
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
        val size = (48 * resources.displayMetrics.density).toInt()
        val button = TextView(this).apply {
            text = "⌂"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = "Песочница: домой"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(210, 20, 40, 90))
            }
            elevation = 8f
            setOnClickListener {
                Diag.log.info(TAG, "SANDBOX_HOME_OVERLAY clicked")
                val intent = Intent(this@MirrorTouchService, SandboxActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                runCatching { startActivity(intent) }
                    .onFailure { Diag.log.warn(TAG, "SANDBOX_HOME_OVERLAY_ERROR ${it.message}") }
            }
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (16 * resources.displayMetrics.density).toInt()
            y = (16 * resources.displayMetrics.density).toInt()
        }
        runCatching { wm.addView(button, params) }
            .onSuccess {
                overlayView = button
                Diag.log.info(TAG, "SANDBOX_HOME_OVERLAY shown")
            }
            .onFailure { Diag.log.warn(TAG, "SANDBOX_HOME_OVERLAY_ERROR ${it.message}") }
    }

    private fun removeSandboxOverlay() {
        val view = overlayView ?: return
        overlayView = null
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
            wm?.removeView(view)
            Diag.log.info(TAG, "SANDBOX_HOME_OVERLAY removed")
        }
    }

    /** Applies one touch sample from the head unit. Safe to call from any thread. */
    fun applyTouch(event: TouchEvent) {
        val mapper = currentMapper() ?: run {
            log.warn(TAG, "No display metrics yet, dropping touch")
            return
        }

        when (event.phase) {
            TouchEvent.Phase.DOWN -> {
                pending[event.gestureId] = PendingGesture(
                    gestureId = event.gestureId,
                    points = mutableListOf(mapper.toScreen(event.x, event.y)),
                )
            }

            TouchEvent.Phase.MOVE -> {
                val gesture = pending[event.gestureId] ?: return
                gesture.points.add(mapper.toScreen(event.x, event.y))
                gesture.lastEventMs = System.currentTimeMillis()
                // Bound the buffer so a peer that never sends UP cannot grow it forever.
                if (gesture.points.size > MAX_POINTS) {
                    pending.remove(event.gestureId)
                    log.warn(TAG, "Gesture ${event.gestureId} exceeded $MAX_POINTS points, dropped")
                }
            }

            TouchEvent.Phase.UP -> {
                val gesture = pending.remove(event.gestureId) ?: return
                gesture.points.add(mapper.toScreen(event.x, event.y))
                dispatchGestureFor(gesture, event.durationMs)
            }

            TouchEvent.Phase.CANCEL -> {
                pending.remove(event.gestureId)
                log.debug(TAG, "Gesture ${event.gestureId} cancelled by head unit")
            }
        }
    }

    private fun dispatchGestureFor(gesture: PendingGesture, declaredDurationMs: Int) {
        if (gesture.points.isEmpty()) return

        val path = Path().apply {
            val first = gesture.points.first()
            moveTo(first.x.toFloat(), first.y.toFloat())
            gesture.points.drop(1).forEach { point -> lineTo(point.x.toFloat(), point.y.toFloat()) }
        }

        // A tap has one point and no travel: give it a short, explicit duration so Android
        // treats it as a click rather than a zero-length no-op.
        val duration = if (gesture.points.size == 1) {
            TAP_DURATION_MS
        } else {
            declaredDurationMs.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS).toLong()
        }

        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()

        if (!gestureInFlight.compareAndSet(false, true)) {
            log.warn(TAG, "Dropping gesture ${gesture.gestureId}: another gesture is in flight")
            return
        }

        val accepted = dispatchGesture(
            description,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    gestureInFlight.set(false)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gestureInFlight.set(false)
                    log.warn(TAG, "System cancelled gesture ${gesture.gestureId}")
                }
            },
            null,
        )

        if (!accepted) {
            gestureInFlight.set(false)
            log.warn(TAG, "dispatchGesture refused gesture ${gesture.gestureId}")
        }
    }

    private fun currentMapper(): TouchCoordinateMapper? {
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return null
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return null
        return TouchCoordinateMapper(metrics.widthPixels, metrics.heightPixels)
    }

    companion object {
        private const val TAG = "MirrorTouch"
        private const val MAX_POINTS = 512
        private const val TAP_DURATION_MS = 60L
        private const val MIN_GESTURE_MS = 40
        private const val MAX_GESTURE_MS = 3_000

        @Volatile
        private var instance: MirrorTouchService? = null

        @Volatile
        private var overlayWanted = false

        @Volatile
        private var virtualOverlayWantedId: Int = -1

        /** Shows/hides the ⌂ overlay on the isolated VirtualDisplay; null removes it. */
        fun setVirtualDisplayOverlay(displayId: Int?) {
            virtualOverlayWantedId = displayId ?: -1
            val service = instance ?: return
            service.overlayHandler.post { service.syncVirtualOverlay() }
        }

        /** Null until the user enables the service in accessibility settings. */
        val current: MirrorTouchService? get() = instance

        val isEnabled: Boolean get() = instance != null

        /** Shows/hides the floating "return to sandbox" button when touch access is enabled. */
        fun setSandboxOverlay(wanted: Boolean) {
            overlayWanted = wanted
            val service = instance ?: return
            service.overlayHandler.post { service.syncSandboxOverlay() }
        }

        /** Entry point used by the link layer; no-ops when the service is disabled. */
        fun dispatch(event: TouchEvent): Boolean {
            val service = instance ?: return false
            service.applyTouch(event)
            return true
        }
    }
}
