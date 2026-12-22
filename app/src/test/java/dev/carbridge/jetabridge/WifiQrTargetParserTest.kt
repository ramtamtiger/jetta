package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.link.WifiQrTargetParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WifiQrTargetParserTest {

    @Test
    fun `parses jetta wifi p2p qr`() {
        val t = WifiQrTargetParser.parse("WIFI:T:P2P;S:BU-DEV1;M:02:11:22:33:44:55;H:152;;")
        assertNotNull(t)
        assertEquals("BU-DEV1", t!!.name)
        assertEquals("02:11:22:33:44:55", t.address)
        assertEquals("152", t.board)
    }

    @Test
    fun `parses actual Jetta 152 head unit qr`() {
        val t = WifiQrTargetParser.parse("WIFI:T:P2P;S:DIRECT-014VWC2D2UC170179Z;M:02:15:83:02:4f:bd;;")
        assertNotNull(t)
        assertEquals("DIRECT-014VWC2D2UC170179Z", t!!.name)
        assertEquals("02:15:83:02:4f:bd", t.address)
        assertEquals("", t.board)
    }

    @Test
    fun `parses faw vw link json qr`() {
        val t = WifiQrTargetParser.parse("{\"P2P_Name\":\"J-Link_1234\"}")
        assertNotNull(t)
        assertEquals("J-Link_1234", t!!.name)
    }

    @Test
    fun `rejects wrong transport type`() {
        assertNull(WifiQrTargetParser.parse("WIFI:T:WPA;S:abc;M:02:11:22:33:44:55;;"))
    }

    @Test
    fun `rejects multicast mac`() {
        assertNull(WifiQrTargetParser.parse("WIFI:T:P2P;S:abc;M:03:11:22:33:44:55;;"))
    }

    @Test
    fun `rejects foreign qr`() {
        assertNull(WifiQrTargetParser.parse("https://example.com"))
    }
}
