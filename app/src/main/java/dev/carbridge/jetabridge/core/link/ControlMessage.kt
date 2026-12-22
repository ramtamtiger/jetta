package dev.carbridge.jetabridge.core.link

import dev.carbridge.jetabridge.core.protocol.ProtocolVersion
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Control-channel messages exchanged once the byte stream is open.
 *
 * The handshake is deliberately tiny and versioned: the phone sends HELLO with its build
 * id, the head unit answers HELLO_ACK with its own. A mismatch in the major version is
 * reported as a protocol error instead of being retried forever.
 */
sealed interface ControlMessage {
    data class Hello(val buildId: String) : ControlMessage

    data class HelloAck(
        val protocolMajor: Int,
        val protocolMinor: Int,
        val buildId: String,
        val role: String,
    ) : ControlMessage

    data class Ping(val nonce: Int) : ControlMessage

    data class Pong(val nonce: Int) : ControlMessage

    data class Error(val code: Int, val text: String) : ControlMessage

    companion object {
        const val TYPE_HELLO = 1
        const val TYPE_HELLO_ACK = 2
        const val TYPE_PING = 3
        const val TYPE_PONG = 4
        const val TYPE_ERROR = 5

        fun encode(message: ControlMessage): ByteArray {
            val buffer = when (message) {
                is Hello -> {
                    val bytes = message.buildId.toByteArray(Charsets.UTF_8)
                    ByteBuffer.allocate(1 + bytes.size).order(ByteOrder.BIG_ENDIAN)
                        .put(TYPE_HELLO.toByte())
                        .put(bytes)
                }
                is HelloAck -> {
                    val bytes = message.buildId.toByteArray(Charsets.UTF_8)
                    val role = message.role.toByteArray(Charsets.UTF_8)
                    // type(1) + major(1) + minor(1) + buildLen(2) + build + roleLen(2) + role
                    ByteBuffer.allocate(1 + 1 + 1 + 2 + bytes.size + 2 + role.size)
                        .order(ByteOrder.BIG_ENDIAN)
                        .put(TYPE_HELLO_ACK.toByte())
                        .put(message.protocolMajor.toByte())
                        .put(message.protocolMinor.toByte())
                        .putShort(bytes.size.toShort())
                        .put(bytes)
                        .putShort(role.size.toShort())
                        .put(role)
                }
                is Ping -> ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
                    .put(TYPE_PING.toByte()).putInt(message.nonce)
                is Pong -> ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
                    .put(TYPE_PONG.toByte()).putInt(message.nonce)
                is Error -> {
                    val bytes = message.text.toByteArray(Charsets.UTF_8)
                    ByteBuffer.allocate(1 + 2 + bytes.size).order(ByteOrder.BIG_ENDIAN)
                        .put(TYPE_ERROR.toByte())
                        .putShort(message.code.toShort())
                        .put(bytes)
                }
            }
            return buffer.array()
        }

        /** Returns null for a truncated or unknown message; the caller logs and continues. */
        fun decode(payload: ByteArray): ControlMessage? {
            if (payload.isEmpty()) return null
            val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
            return when (buffer.get().toInt() and 0xFF) {
                TYPE_HELLO -> Hello(readString(buffer, buffer.remaining()))
                TYPE_HELLO_ACK -> {
                    if (buffer.remaining() < 4) return null
                    val major = buffer.get().toInt() and 0xFF
                    val minor = buffer.get().toInt() and 0xFF
                    val buildLen = buffer.short.toInt() and 0xFFFF
                    if (buffer.remaining() < buildLen + 2) return null
                    val buildId = readString(buffer, buildLen)
                    val roleLen = buffer.short.toInt() and 0xFFFF
                    if (buffer.remaining() < roleLen) return null
                    HelloAck(major, minor, buildId, readString(buffer, roleLen))
                }
                TYPE_PING -> if (buffer.remaining() < 4) null else Ping(buffer.int)
                TYPE_PONG -> if (buffer.remaining() < 4) null else Pong(buffer.int)
                TYPE_ERROR -> {
                    if (buffer.remaining() < 2) return null
                    val code = buffer.short.toInt()
                    Error(code, readString(buffer, buffer.remaining()))
                }
                else -> null
            }
        }

        fun localHello(buildId: String): Hello = Hello("$buildId/${ProtocolVersion.MAJOR}.${ProtocolVersion.MINOR}")

        private fun readString(buffer: ByteBuffer, length: Int): String {
            if (length <= 0) return ""
            val bytes = ByteArray(length)
            buffer.get(bytes)
            return String(bytes, Charsets.UTF_8)
        }
    }
}
