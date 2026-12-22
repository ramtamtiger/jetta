package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.diagnostics.DiagLog
import dev.carbridge.jetabridge.core.link.ControlMessage
import dev.carbridge.jetabridge.core.link.TouchEvent
import dev.carbridge.jetabridge.core.link.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadCodecTest {

    @Test
    fun `touch events round trip`() {
        val event = TouchEvent(
            pointerId = 0,
            phase = TouchEvent.Phase.MOVE,
            x = 0.25f,
            y = 0.75f,
            durationMs = 120,
            gestureId = 3,
        )
        val decoded = TouchEvent.decode(TouchEvent.encode(event))
        assertEquals(event, decoded)
    }

    @Test
    fun `touch decode rejects a short payload`() {
        assertNull(TouchEvent.decode(ByteArray(TouchEvent.SIZE_BYTES - 1)))
    }

    @Test
    fun `touch decode rejects an unknown phase`() {
        val encoded = TouchEvent.encode(
            TouchEvent(0, TouchEvent.Phase.DOWN, 0.5f, 0.5f, 0, 1),
        )
        encoded[4] = 99 // phase byte
        assertNull(TouchEvent.decode(encoded))
    }

    @Test
    fun `touch constructor refuses unnormalised coordinates`() {
        val failed = runCatching { TouchEvent(0, TouchEvent.Phase.DOWN, 2f, 0.5f, 0, 1) }.isFailure
        assertTrue(failed)
    }

    @Test
    fun `vehicle state round trips`() {
        val state = VehicleState(
            speedKph = 87,
            engineRpm = 2100,
            doorsOpen = setOf(VehicleState.Door.FRONT_LEFT, VehicleState.Door.TRUNK),
            handbrake = true,
            reverse = false,
            outsideTempC = -12.5f,
            fuelPercent = 64,
            headlightsOn = true,
        )
        val decoded = VehicleState.decode(VehicleState.encode(state))
        assertEquals(state, decoded)
    }

    @Test
    fun `vehicle decode rejects an unknown message type`() {
        val encoded = VehicleState.encode(VehicleState())
        encoded[0] = 42
        assertNull(VehicleState.decode(encoded))
    }

    @Test
    fun `control messages round trip`() {
        val hello = ControlMessage.Hello("1.0.0/1.0")
        assertEquals(hello, ControlMessage.decode(ControlMessage.encode(hello)))

        val ack = ControlMessage.HelloAck(1, 0, "hu-build", "hu")
        assertEquals(ack, ControlMessage.decode(ControlMessage.encode(ack)))

        assertEquals(ControlMessage.Ping(7), ControlMessage.decode(ControlMessage.encode(ControlMessage.Ping(7))))
        assertEquals(ControlMessage.Pong(7), ControlMessage.decode(ControlMessage.encode(ControlMessage.Pong(7))))

        val error = ControlMessage.Error(4, "nope")
        assertEquals(error, ControlMessage.decode(ControlMessage.encode(error)))
    }

    @Test
    fun `control decode rejects an empty or unknown payload`() {
        assertNull(ControlMessage.decode(ByteArray(0)))
        assertNull(ControlMessage.decode(byteArrayOf(99, 1, 2, 3)))
    }

    @Test
    fun `diagnostics masks credential-looking values`() {
        val masked = DiagLog.maskSecrets("connect token=abc123 host=1.2.3.4")
        assertFalse(masked.contains("abc123"))
        assertTrue(masked.contains("1.2.3.4"))
    }

    @Test
    fun `diagnostics ring buffer drops the oldest entries`() {
        val log = DiagLog(capacity = 3)
        repeat(5) { index -> log.info("test", "line $index") }
        val entries = log.snapshot()
        assertEquals(3, entries.size)
        assertTrue(entries.last().message.endsWith("line 4"))
        assertEquals(2, log.droppedCount())
    }
}
