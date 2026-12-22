package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.link.HostAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostAddressTest {

    private fun valid(raw: String): String {
        val result = HostAddress.parse(raw)
        assertTrue("expected valid, got $result", result is HostAddress.Result.Valid)
        return (result as HostAddress.Result.Valid).host
    }

    private fun invalid(raw: String): String {
        val result = HostAddress.parse(raw)
        assertTrue("expected invalid, got $result", result is HostAddress.Result.Invalid)
        return (result as HostAddress.Result.Invalid).reason
    }

    @Test
    fun `accepts a normal ipv4 address`() {
        assertEquals("10.46.0.237", valid("10.46.0.237"))
    }

    @Test
    fun `trims surrounding whitespace`() {
        assertEquals("192.168.1.35", valid("  192.168.1.35  "))
    }

    @Test
    fun `strips a pasted scheme and path`() {
        assertEquals("10.0.0.5", valid("http://10.0.0.5:5000/"))
        assertEquals("10.0.0.5", valid("https://10.0.0.5/"))
        assertEquals("10.0.0.5", valid("tcp://10.0.0.5"))
    }

    @Test
    fun `strips a pasted port`() {
        assertEquals("10.46.0.237", valid("10.46.0.237:5000"))
    }

    @Test
    fun `rejects an empty address`() {
        assertTrue(invalid("").contains("empty"))
    }

    @Test
    fun `rejects an octet above 255`() {
        assertTrue(invalid("10.46.0.300").contains("0-255"))
    }

    @Test
    fun `explains a missing dot instead of a generic failure`() {
        // The exact value from the user's log: one dot lost while typing.
        val reason = invalid("10.46.0237")
        assertTrue("reason was: $reason", reason.contains("dot") || reason.contains("not a valid"))
    }

    @Test
    fun `rejects four numeric groups with a missing dot`() {
        val reason = invalid("10.460.237")
        assertTrue(reason.isNotEmpty())
    }

    @Test
    fun `accepts a hostname`() {
        assertEquals("headunit.local", valid("headunit.local"))
        assertEquals("my-car", valid("my-car"))
    }

    @Test
    fun `rejects a hostname with spaces`() {
        assertTrue(invalid("my car").isNotEmpty())
    }

    @Test
    fun `parses a valid port`() {
        assertEquals(5000, HostAddress.parsePort("5000"))
        assertEquals(1, HostAddress.parsePort("1"))
        assertEquals(65535, HostAddress.parsePort("65535"))
    }

    @Test
    fun `rejects an out-of-range or non-numeric port`() {
        assertNull(HostAddress.parsePort("0"))
        assertNull(HostAddress.parsePort("70000"))
        assertNull(HostAddress.parsePort(""))
        assertNull(HostAddress.parsePort("abc"))
    }
}
