package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.protocol.Channel
import dev.carbridge.jetabridge.core.protocol.Frame
import dev.carbridge.jetabridge.core.protocol.FrameCodec
import dev.carbridge.jetabridge.core.protocol.ProtocolException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException

class FrameCodecTest {

    @Test
    fun `round trips a frame without losing payload bytes`() {
        val payload = byteArrayOf(1, 2, 3, 4, 5, -1, 0, 127, -128)
        val original = Frame(Channel.TOUCH, payload, sequence = 7, flags = 0)

        val encoded = FrameCodec.encode(original)
        val decoded = FrameCodec.readFrame(ByteArrayInputStream(encoded))

        assertEquals(Channel.TOUCH, decoded.channel)
        assertEquals(7, decoded.sequence)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun `round trips an empty payload`() {
        val original = Frame(Channel.CONTROL, ByteArray(0))
        val decoded = FrameCodec.readFrame(ByteArrayInputStream(FrameCodec.encode(original)))
        assertEquals(0, decoded.payload.size)
        assertEquals(Channel.CONTROL, decoded.channel)
    }

    @Test
    fun `reads two consecutive frames from one stream`() {
        val stream = ByteArrayOutputStream().apply {
            write(FrameCodec.encode(Frame(Channel.VIDEO, byteArrayOf(9, 9))))
            write(FrameCodec.encode(Frame(Channel.AUDIO, byteArrayOf(1))))
        }.toByteArray()

        val input = ByteArrayInputStream(stream)
        val first = FrameCodec.readFrame(input)
        val second = FrameCodec.readFrame(input)

        assertEquals(Channel.VIDEO, first.channel)
        assertEquals(Channel.AUDIO, second.channel)
        assertEquals(2, first.payload.size)
        assertEquals(1, second.payload.size)
    }

    @Test(expected = ProtocolException::class)
    fun `rejects a corrupted checksum`() {
        val encoded = FrameCodec.encode(Frame(Channel.CANBUS, byteArrayOf(10, 20, 30)))
        // Flip a payload byte; the trailer no longer matches.
        encoded[FrameCodec.HEADER_SIZE] = 99
        FrameCodec.readFrame(ByteArrayInputStream(encoded))
    }

    @Test(expected = ProtocolException::class)
    fun `rejects a bad magic value`() {
        val encoded = FrameCodec.encode(Frame(Channel.SYSTEM, byteArrayOf(1)))
        encoded[0] = 0
        encoded[1] = 0
        FrameCodec.readFrame(ByteArrayInputStream(encoded))
    }

    @Test(expected = ProtocolException::class)
    fun `rejects an oversized declared length before allocating`() {
        val encoded = FrameCodec.encode(Frame(Channel.VIDEO, byteArrayOf(1)))
        // Overwrite the declared payload length with a value far above the cap.
        val huge = FrameCodec.MAX_PAYLOAD_BYTES + 1
        encoded[10] = ((huge shr 24) and 0xFF).toByte()
        encoded[11] = ((huge shr 16) and 0xFF).toByte()
        encoded[12] = ((huge shr 8) and 0xFF).toByte()
        encoded[13] = (huge and 0xFF).toByte()
        FrameCodec.readFrame(ByteArrayInputStream(encoded))
    }

    @Test(expected = ProtocolException::class)
    fun `rejects an incompatible major version`() {
        val encoded = FrameCodec.encode(Frame(Channel.TOUCH, byteArrayOf(1)))
        encoded[2] = (encoded[2] + 1).toByte()
        FrameCodec.readFrame(ByteArrayInputStream(encoded))
    }

    @Test(expected = EOFException::class)
    fun `reports a truncated stream as end of file`() {
        val encoded = FrameCodec.encode(Frame(Channel.TOUCH, byteArrayOf(1, 2, 3)))
        FrameCodec.readFrame(ByteArrayInputStream(encoded.copyOf(encoded.size - 2)))
    }

    @Test
    fun `marks video key frames from the flag bit`() {
        val keyFrame = Frame(Channel.VIDEO, byteArrayOf(1), flags = Frame.FLAG_KEY_FRAME)
        val deltaFrame = Frame(Channel.VIDEO, byteArrayOf(1), flags = 0)

        assertTrue(keyFrame.isKeyFrame)
        assertFalse(deltaFrame.isKeyFrame)
        // A non-video frame never reports itself as a key frame.
        assertFalse(Frame(Channel.AUDIO, byteArrayOf(1), flags = Frame.FLAG_KEY_FRAME).isKeyFrame)
    }

    @Test
    fun `frame payload is defensively copied`() {
        val source = byteArrayOf(1, 2, 3)
        val frame = Frame(Channel.TOUCH, source)
        source[0] = 42
        assertEquals(1, frame.payload[0].toInt())
    }

    @Test
    fun `unknown channel ids decode as UNKNOWN instead of failing`() {
        val encoded = FrameCodec.encode(Frame(Channel.TOUCH, byteArrayOf(1)))
        encoded[4] = 99 // channel id
        val decoded = FrameCodec.readFrame(ByteArrayInputStream(encoded))
        assertEquals(Channel.UNKNOWN, decoded.channel)
    }
}
