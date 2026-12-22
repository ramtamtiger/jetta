package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.link.PairingCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class PairingCodeTest {

    private val secret = "test-shared-secret".toByteArray()

    private fun sign(code: PairingCode, key: ByteArray = secret): PairingCode {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val signature = mac.doFinal(code.canonical().toByteArray()).joinToString("") { "%02x".format(it) }
        return code.copy(signatureHex = signature)
    }

    private fun sample(expiresAt: Long = Long.MAX_VALUE / 2): PairingCode = PairingCode(
        host = "192.168.49.1",
        port = 5000,
        groupId = "jetta-vs5",
        saltHex = "0123456789abcdef",
        expiresAtEpochSeconds = expiresAt,
        signatureHex = null,
    )

    @Test
    fun `parses a well-formed payload`() {
        val raw = PairingCode.encode(sample())
        val result = PairingCode.parse(raw)

        assertTrue(result is PairingCode.ParseResult.Ok)
        val code = (result as PairingCode.ParseResult.Ok).code
        assertEquals("192.168.49.1", code.host)
        assertEquals(5000, code.port)
        assertEquals("jetta-vs5", code.groupId)
        assertEquals("0123456789abcdef", code.saltHex)
    }

    @Test
    fun `rejects a payload with the wrong scheme`() {
        val result = PairingCode.parse("https://pair?host=1.2.3.4&port=1&group=g&salt=0123456789abcdef&exp=1&v=1")
        assertTrue(result is PairingCode.ParseResult.Invalid)
    }

    @Test
    fun `rejects an unknown payload version`() {
        val raw = PairingCode.encode(sample()).replace("v=1", "v=2")
        assertTrue(PairingCode.parse(raw) is PairingCode.ParseResult.Invalid)
    }

    @Test
    fun `rejects a malformed host`() {
        val raw = PairingCode.encode(sample().copy(host = "not a host"))
        assertTrue(PairingCode.parse(raw) is PairingCode.ParseResult.Invalid)
    }

    @Test
    fun `rejects an out-of-range port`() {
        val raw = PairingCode.encode(sample().copy(port = 70000))
        assertTrue(PairingCode.parse(raw) is PairingCode.ParseResult.Invalid)
    }

    @Test
    fun `rejects a salt that is not hex`() {
        val raw = PairingCode.encode(sample().copy(saltHex = "zzzzzzzz"))
        assertTrue(PairingCode.parse(raw) is PairingCode.ParseResult.Invalid)
    }

    @Test
    fun `accepts a payload without a signature but reports it unsigned`() {
        val result = PairingCode.parse(PairingCode.encode(sample()))
        val code = (result as PairingCode.ParseResult.Ok).code
        assertNull(code.signatureHex)
        assertFalse(code.verifyHmac(secret))
    }

    @Test
    fun `verifies a correct hmac`() {
        val signed = sign(sample())
        val parsed = (PairingCode.parse(PairingCode.encode(signed)) as PairingCode.ParseResult.Ok).code
        assertTrue(parsed.verifyHmac(secret))
    }

    @Test
    fun `rejects a signature made with a different key`() {
        val signed = sign(sample(), key = "another-secret".toByteArray())
        val parsed = (PairingCode.parse(PairingCode.encode(signed)) as PairingCode.ParseResult.Ok).code
        assertFalse(parsed.verifyHmac(secret))
    }

    @Test
    fun `rejects a payload whose fields were altered after signing`() {
        val signed = sign(sample())
        val tampered = signed.copy(host = "10.0.0.1")
        val parsed = (PairingCode.parse(PairingCode.encode(tampered)) as PairingCode.ParseResult.Ok).code
        assertFalse(parsed.verifyHmac(secret))
    }

    @Test
    fun `detects expiry`() {
        val code = sample(expiresAt = 1_000)
        assertTrue(code.isExpired(nowEpochSeconds = 1_001))
        assertFalse(code.isExpired(nowEpochSeconds = 999))
    }
}
