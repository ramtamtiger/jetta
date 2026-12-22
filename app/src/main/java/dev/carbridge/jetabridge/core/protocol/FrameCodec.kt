package dev.carbridge.jetabridge.core.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** Thrown when the peer sends something that is not a frame this build can trust. */
class ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Wire format:
 *
 * ```
 * offset  size  field
 *      0     2  magic 0x4A42 ("JB")
 *      2     1  protocol major
 *      3     1  protocol minor
 *      4     1  channel id
 *      5     1  flags
 *      6     4  sequence (big endian)
 *     10     4  payload length (big endian)
 *     14     n  payload
 *   14+n     4  CRC32 of the payload (big endian)
 * ```
 *
 * The length field is validated *before* any allocation, so a hostile or corrupted
 * header cannot make the process allocate a huge buffer.
 */
object FrameCodec {
    const val MAGIC: Int = 0x4A42
    const val HEADER_SIZE: Int = 14
    const val TRAILER_SIZE: Int = 4

    /** Hard ceiling for one payload. Mirrors what the dispatcher is willing to buffer. */
    const val MAX_PAYLOAD_BYTES: Int = 1 shl 20

    private val headerOrder = ByteOrder.BIG_ENDIAN

    fun encode(frame: Frame): ByteArray {
        val payload = frame.payload
        val header = ByteBuffer.allocate(HEADER_SIZE + payload.size + TRAILER_SIZE).order(headerOrder)
        header.putShort(MAGIC.toShort())
        header.put(ProtocolVersion.MAJOR.toByte())
        header.put(ProtocolVersion.MINOR.toByte())
        header.put(frame.channel.id.toByte())
        header.put(frame.flags.toByte())
        header.putInt(frame.sequence)
        header.putInt(payload.size)
        header.put(payload)
        header.putInt(crc32(payload))
        return header.array()
    }

    /**
     * Reads exactly one frame. Blocks until a full frame arrives or the stream ends.
     *
     * @throws ProtocolException on a bad magic value, an incompatible major version,
     *   an oversized declared length, or a checksum mismatch.
     * @throws EOFException when the peer closed the stream between frames.
     */
    fun readFrame(input: InputStream): Frame {
        val header = ByteArray(HEADER_SIZE)
        readFully(input, header, HEADER_SIZE)

        val buffer = ByteBuffer.wrap(header).order(headerOrder)
        val magic = buffer.short.toInt() and 0xFFFF
        if (magic != MAGIC) {
            throw ProtocolException("Bad frame magic: 0x${magic.toString(16)}")
        }

        val major = buffer.get().toInt() and 0xFF
        buffer.get() // minor is informational; additive changes stay readable
        val channel = Channel.fromId(buffer.get().toInt() and 0xFF)
        val flags = buffer.get().toInt() and 0xFF
        val sequence = buffer.int
        val declaredLength = buffer.int

        if (!ProtocolVersion.isCompatible(major)) {
            throw ProtocolException("Incompatible protocol major $major (this build speaks ${ProtocolVersion.MAJOR})")
        }
        if (declaredLength < 0 || declaredLength > MAX_PAYLOAD_BYTES) {
            throw ProtocolException("Refusing payload length $declaredLength (limit $MAX_PAYLOAD_BYTES)")
        }

        val payload = ByteArray(declaredLength)
        if (declaredLength > 0) {
            readFully(input, payload, declaredLength)
        }

        val trailer = ByteArray(TRAILER_SIZE)
        readFully(input, trailer, TRAILER_SIZE)
        val expected = ByteBuffer.wrap(trailer).order(headerOrder).int
        val actual = crc32(payload)
        if (expected != actual) {
            throw ProtocolException(
                "Checksum mismatch on $channel: declared 0x${expected.toString(16)}, computed 0x${actual.toString(16)}",
            )
        }

        return Frame(channel = channel, payload = payload, sequence = sequence, flags = flags)
    }

    fun writeFrame(output: OutputStream, frame: Frame) {
        output.write(encode(frame))
        output.flush()
    }

    private fun readFully(input: InputStream, target: ByteArray, length: Int) {
        var read = 0
        while (read < length) {
            val n = input.read(target, read, length - read)
            if (n < 0) {
                throw EOFException("Stream ended after $read of $length bytes")
            }
            read += n
        }
    }

    private fun crc32(payload: ByteArray): Int {
        val crc = CRC32()
        crc.update(payload)
        return crc.value.toInt()
    }
}
