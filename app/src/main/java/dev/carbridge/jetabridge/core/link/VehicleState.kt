package dev.carbridge.jetabridge.core.link

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decoded vehicle state from the CAN channel.
 *
 * This is a compact, deliberately narrow model: only the values the bridge actually shows
 * or forwards. Extending it means adding a field *and* a decoder branch, so an unknown
 * payload never silently maps onto a wrong field.
 */
data class VehicleState(
    val speedKph: Int = 0,
    val engineRpm: Int = 0,
    val doorsOpen: Set<Door> = emptySet(),
    val handbrake: Boolean = false,
    val reverse: Boolean = false,
    val outsideTempC: Float = 0f,
    val fuelPercent: Int = 0,
    val headlightsOn: Boolean = false,
) {
    enum class Door { FRONT_LEFT, FRONT_RIGHT, REAR_LEFT, REAR_RIGHT, TRUNK }

    companion object {
        const val TYPE_STATE = 1
        /** type(1) + speed(2) + rpm(2) + doors(1) + flags(1) + temp(2) + fuel(1) + reserved(1) */
        const val SIZE_BYTES = 11

        fun decode(payload: ByteArray): VehicleState? {
            if (payload.size < SIZE_BYTES) return null
            val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
            val type = buffer.get().toInt() and 0xFF
            if (type != TYPE_STATE) return null

            val speed = buffer.short.toInt() and 0xFFFF
            val rpm = buffer.short.toInt() and 0xFFFF
            val doorMask = buffer.get().toInt() and 0xFF
            val flags = buffer.get().toInt() and 0xFF
            val tempRaw = buffer.short.toInt()
            val fuel = buffer.get().toInt() and 0xFF
            buffer.get() // reserved byte, keeps the layout stable for additive fields

            val doors = buildSet {
                if (doorMask and 0x01 != 0) add(Door.FRONT_LEFT)
                if (doorMask and 0x02 != 0) add(Door.FRONT_RIGHT)
                if (doorMask and 0x04 != 0) add(Door.REAR_LEFT)
                if (doorMask and 0x08 != 0) add(Door.REAR_RIGHT)
                if (doorMask and 0x10 != 0) add(Door.TRUNK)
            }

            return VehicleState(
                speedKph = speed,
                engineRpm = rpm,
                doorsOpen = doors,
                handbrake = flags and 0x01 != 0,
                reverse = flags and 0x02 != 0,
                outsideTempC = tempRaw / 10f,
                fuelPercent = fuel.coerceIn(0, 100),
                headlightsOn = flags and 0x04 != 0,
            )
        }

        fun encode(state: VehicleState): ByteArray {
            var doorMask = 0
            if (Door.FRONT_LEFT in state.doorsOpen) doorMask = doorMask or 0x01
            if (Door.FRONT_RIGHT in state.doorsOpen) doorMask = doorMask or 0x02
            if (Door.REAR_LEFT in state.doorsOpen) doorMask = doorMask or 0x04
            if (Door.REAR_RIGHT in state.doorsOpen) doorMask = doorMask or 0x08
            if (Door.TRUNK in state.doorsOpen) doorMask = doorMask or 0x10

            var flags = 0
            if (state.handbrake) flags = flags or 0x01
            if (state.reverse) flags = flags or 0x02
            if (state.headlightsOn) flags = flags or 0x04

            return ByteBuffer.allocate(SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
                .put(TYPE_STATE.toByte())
                .putShort(state.speedKph.toShort())
                .putShort(state.engineRpm.toShort())
                .put(doorMask.toByte())
                .put(flags.toByte())
                .putShort((state.outsideTempC * 10).toInt().toShort())
                .put(state.fuelPercent.toByte())
                .put(0)
                .array()
        }
    }
}
