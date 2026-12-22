package dev.carbridge.jetabridge.core.link

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Coarse transport choice, used only for display. */
enum class LinkMode { USB, WIFI }

/**
 * UI-facing status of the live link.
 *
 * The service writes it, the UI reads it. Keeping this as a process-wide observable means
 * an Activity can be recreated at any moment without touching the socket.
 */
data class LinkStatusSnapshot(
    val connected: Boolean = false,
    val mirroring: Boolean = false,
    val peerBuild: String? = null,
    val mode: LinkMode? = null,
    val lastError: String? = null,
    val touchBridgeEnabled: Boolean = false,
    /** True when the OS is allowed to kill the app to save power. */
    val batteryOptimised: Boolean = true,
    /** True when mirroring stopped because the screen turned off or capture was revoked. */
    val mirrorStoppedByScreen: Boolean = false,
)

object LinkStatus {
    private val _snapshot = MutableStateFlow(LinkStatusSnapshot())
    val snapshot: StateFlow<LinkStatusSnapshot> = _snapshot.asStateFlow()

    fun update(transform: (LinkStatusSnapshot) -> LinkStatusSnapshot) {
        _snapshot.value = transform(_snapshot.value)
    }

    fun reset() {
        _snapshot.value = LinkStatusSnapshot(touchBridgeEnabled = _snapshot.value.touchBridgeEnabled)
    }
}
