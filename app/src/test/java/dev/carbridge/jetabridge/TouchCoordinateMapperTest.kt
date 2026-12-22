package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.mirror.TouchCoordinateMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchCoordinateMapperTest {

    @Test
    fun `maps the origin to the top-left corner`() {
        val mapper = TouchCoordinateMapper(1080, 1920)
        assertEquals(TouchCoordinateMapper.Point(0, 0), mapper.toScreen(0f, 0f))
    }

    @Test
    fun `maps the far edge inside the display bounds`() {
        val mapper = TouchCoordinateMapper(1080, 1920)
        val point = mapper.toScreen(1f, 1f)
        assertTrue("x=${point.x}", point.x in 0 until 1080)
        assertTrue("y=${point.y}", point.y in 0 until 1920)
    }

    @Test
    fun `maps the centre to the middle of the screen`() {
        val mapper = TouchCoordinateMapper(1000, 2000)
        val point = mapper.toScreen(0.5f, 0.5f)
        assertEquals(500, point.x)
        assertEquals(1000, point.y)
    }

    @Test
    fun `honours system insets`() {
        val mapper = TouchCoordinateMapper(
            displayWidth = 1000,
            displayHeight = 2000,
            insetLeft = 50,
            insetTop = 100,
            insetRight = 50,
            insetBottom = 100,
        )
        // Full-width tap lands at the usable edges, not on the inset area.
        assertEquals(50, mapper.toScreen(0f, 0f).x)
        assertEquals(100, mapper.toScreen(0f, 0f).y)
        val bottomRight = mapper.toScreen(1f, 1f)
        assertEquals(949, bottomRight.x)
        assertEquals(1899, bottomRight.y)
    }

    @Test
    fun `clamps out-of-range coordinates instead of overflowing`() {
        val mapper = TouchCoordinateMapper(500, 500)
        val point = mapper.toScreen(5f, -3f)
        assertTrue(point.x in 0 until 500)
        assertTrue(point.y in 0 until 500)
    }

    @Test
    fun `rotated mapper swaps inset axes`() {
        val mapper = TouchCoordinateMapper.forRotation(
            width = 1000,
            height = 2000,
            rotationDegrees = 90,
            insetLeft = 10,
            insetTop = 20,
            insetRight = 30,
            insetBottom = 40,
        )
        // After a 90-degree rotation the top inset becomes the left inset.
        val origin = mapper.toScreen(0f, 0f)
        assertEquals(20, origin.x)
        assertEquals(30, origin.y)
    }

    @Test
    fun `negative rotation normalises like a positive equivalent`() {
        val mapper = TouchCoordinateMapper.forRotation(800, 600, -90)
        assertEquals(TouchCoordinateMapper.Point(0, 0), mapper.toScreen(0f, 0f))
    }
}
