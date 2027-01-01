package dev.carbridge.jetabridge.core.qinglink

internal fun startPcmChannel(initAndAwait: () -> Boolean, play: () -> Boolean): Boolean {
    // Some units accept Play without an ACK. Keep that fallback after one retry.
    if (!initAndAwait()) initAndAwait()
    return play()
}
