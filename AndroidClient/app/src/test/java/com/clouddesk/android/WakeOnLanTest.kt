package com.clouddesk.android

import com.clouddesk.android.core.WakeOnLan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeOnLanTest {

    @Test
    fun parseMacFormats() {
        val expected = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        assertArrayEquals(expected, WakeOnLan.parseMac("AA:BB:CC:DD:EE:FF"))
        assertArrayEquals(expected, WakeOnLan.parseMac("aa-bb-cc-dd-ee-ff"))
        assertArrayEquals(expected, WakeOnLan.parseMac("AABBCCDDEEFF"))
        assertEquals("AA:BB:CC:DD:EE:FF", WakeOnLan.formatMac(expected))
    }

    @Test
    fun parseMacRejectsGarbage() {
        assertNull(WakeOnLan.parseMac(""))
        assertNull(WakeOnLan.parseMac("AA:BB:CC:DD:EE"))
        assertNull(WakeOnLan.parseMac("AA:BB:CC:DD:EE:GG"))
        assertNull(WakeOnLan.parseMac("not a mac"))
    }

    @Test
    fun magicPacketShape() {
        val mac = WakeOnLan.parseMac("01:23:45:67:89:AB")!!
        val packet = WakeOnLan.magicPacket(mac)
        assertEquals(102, packet.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), packet[i])
        for (rep in 0 until 16) {
            assertArrayEquals(mac, packet.copyOfRange(6 + rep * 6, 6 + rep * 6 + 6))
        }
        assertEquals(9, WakeOnLan.DEFAULT_PORT)
    }

    @Test
    fun broadcastAddressCalc() {
        assertEquals("192.168.1.255", WakeOnLan.broadcastAddress("192.168.1.50", 24))
        assertEquals("10.0.255.255", WakeOnLan.broadcastAddress("10.0.3.4", 16))
        assertEquals("172.16.0.255", WakeOnLan.broadcastAddress("172.16.0.9", 24))
        assertNull(WakeOnLan.broadcastAddress("999.1.1.1", 24))
        assertNull(WakeOnLan.broadcastAddress("192.168.1.1", 33))
    }
}
