package dev.carbridge.jetabridge.core.protocol

/**
 * Logical channels multiplexed over a single transport connection.
 *
 * The numeric ids are part of the wire format: they must never be renumbered, only
 * appended. A channel this build does not understand is surfaced as [UNKNOWN] so the
 * dispatcher can count it instead of dropping bytes silently.
 */
enum class Channel(val id: Int) {
    UNKNOWN(0),
    CONTROL(1),
    CAST(2),
    TOUCH(3),
    VIDEO(4),
    AUDIO(5),
    CANBUS(6),
    RADIO(7),
    SYSTEM(8),
    ;

    companion object {
        private val byId = entries.associateBy(Channel::id)

        fun fromId(id: Int): Channel = byId[id] ?: UNKNOWN
    }
}

/** Protocol version carried by every frame header. */
object ProtocolVersion {
    /** Bumped when the frame layout or an existing channel's payload changes. */
    const val MAJOR = 1

    /** Bumped for additive changes the peer can ignore. */
    const val MINOR = 0

    fun isCompatible(major: Int): Boolean = major == MAJOR
}

/**
 * One protocol frame.
 *
 * Immutable on purpose: [payload] is copied at construction so a reader buffer can be
 * reused without corrupting frames already handed to the dispatcher.
 */
class Frame(
    val channel: Channel,
    payload: ByteArray,
    val sequence: Int = 0,
    val flags: Int = 0,
) {
    val payload: ByteArray = payload.copyOf()

    val isKeyFrame: Boolean
        get() = channel == Channel.VIDEO && (flags and FLAG_KEY_FRAME) != 0

    /** Small, log-safe description. Never renders payload bytes. */
    override fun toString(): String =
        "Frame(channel=$channel, seq=$sequence, flags=0x${flags.toString(16)}, bytes=${payload.size})"

    companion object {
        const val FLAG_KEY_FRAME: Int = 0x01
    }
}
