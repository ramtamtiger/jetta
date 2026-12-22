package dev.carbridge.jetabridge.core.mirror

import kotlin.math.roundToInt

/**
 * Maps a normalised touch from the head unit onto phone screen pixels.
 *
 * The head unit sends 0..1 coordinates. The phone applies its own display size, insets and
 * rotation, so the same tap lands on the same logical element regardless of the two
 * screens' resolutions. This class is pure arithmetic on purpose: it is the part of the
 * touch path that is easiest to get subtly wrong, so it is unit-tested without an emulator.
 */
class TouchCoordinateMapper(
    private val displayWidth: Int,
    private val displayHeight: Int,
    private val insetLeft: Int = 0,
    private val insetTop: Int = 0,
    private val insetRight: Int = 0,
    private val insetBottom: Int = 0,
) {
    init {
        require(displayWidth > 0) { "displayWidth must be positive" }
        require(displayHeight > 0) { "displayHeight must be positive" }
    }

    /** Usable width after system insets (status bar, gesture bar, cutout). */
    private val usableWidth: Int = (displayWidth - insetLeft - insetRight).coerceAtLeast(1)

    private val usableHeight: Int = (displayHeight - insetTop - insetBottom).coerceAtLeast(1)

    /**
     * Converts a normalised head-unit point to phone pixels.
     *
     * Values are clamped into the usable area: a tap on the very edge of the head unit's
     * screen must not land on a system gesture zone and be swallowed.
     */
    fun toScreen(x: Float, y: Float): Point {
        val px = insetLeft + (x.coerceIn(0f, 1f) * usableWidth)
        val py = insetTop + (y.coerceIn(0f, 1f) * usableHeight)
        return Point(
            px.roundToInt().coerceIn(insetLeft, displayWidth - insetRight - 1),
            py.roundToInt().coerceIn(insetTop, displayHeight - insetBottom - 1),
        )
    }

    data class Point(val x: Int, val y: Int)

    companion object {
        /**
         * Builds a mapper for a rotated display. [rotationDegrees] is the surface rotation,
         * not the sensor orientation.
         */
        fun forRotation(
            width: Int,
            height: Int,
            rotationDegrees: Int,
            insetLeft: Int = 0,
            insetTop: Int = 0,
            insetRight: Int = 0,
            insetBottom: Int = 0,
        ): TouchCoordinateMapper = when (((rotationDegrees % 360) + 360) % 360) {
            // Landscape rotations swap the axes the head unit sends.
            90, 270 -> TouchCoordinateMapper(
                displayWidth = width,
                displayHeight = height,
                insetLeft = insetTop,
                insetTop = insetRight,
                insetRight = insetBottom,
                insetBottom = insetLeft,
            )
            else -> TouchCoordinateMapper(width, height, insetLeft, insetTop, insetRight, insetBottom)
        }
    }
}
