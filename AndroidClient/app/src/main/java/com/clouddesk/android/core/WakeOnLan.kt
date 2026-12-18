package com.clouddesk.android.core

/** Wake-on-LAN magic packet (pure logic; sending needs a UDP socket on the same LAN). */
object WakeOnLan {
    /** Parses "AA:BB:CC:DD:EE:FF" / "AA-BB-..." / "AABBCCDDEEFF"; null if invalid. */
    fun parseMac(s: String): ByteArray? {
        val hex = s.trim().replace(":", "").replace("-", "").replace(".", "")
        if (hex.length != 12 || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        return ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    fun formatMac(mac: ByteArray): String = mac.joinToString(":") { "%02X".format(it) }
    /** 102 bytes: 6x 0xFF + MAC repeated 16 times. Optional SecureOn password appends 6 bytes. */
    fun magicPacket(mac: ByteArray, secureOn: ByteArray? = null): ByteArray {
        require(mac.size == 6) { "MAC must be 6 bytes" }
        val out = ByteArray(102 + (secureOn?.size ?: 0)) { 0xFF.toByte() }
        for (i in 0 until 16) mac.copyInto(out, 6 + i * 6)
        secureOn?.copyInto(out, 102)
        return out
    }
    /** Directed broadcast for an IPv4 address + prefix length, e.g. 192.168.1.50/24 -> 192.168.1.255. */
    fun broadcastAddress(ipv4: String, prefixLen: Int): String? {
        val parts = ipv4.split(".").map { it.toIntOrNull() ?: return null }
        if (parts.size != 4 || parts.any { it !in 0..255 } || prefixLen !in 0..32) return null
        val ip = parts.fold(0L) { a, b -> (a shl 8) or b.toLong() }
        val hostMask = if (prefixLen == 32) 0L else (1L shl (32 - prefixLen)) - 1
        val bc = ip or hostMask
        return (24 downTo 0 step 8).joinToString(".") { ((bc shr it) and 0xFF).toString() }
    }
    const val DEFAULT_PORT = 9
}
