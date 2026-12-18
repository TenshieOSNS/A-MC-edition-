package com.clouddesk.android.core

/** Lower-case hex helpers (no dependency on java.util.HexFormat, which needs a newer JDK/Android). */
object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off): String {
        val sb = StringBuilder(len * 2)
        for (i in off until off + len) {
            val b = bytes[i].toInt() and 0xff
            sb.append(DIGITS[b ushr 4]).append(DIGITS[b and 0x0f])
        }
        return sb.toString()
    }

    /** Returns null for odd length or non-hex characters. */
    fun decode(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[2 * i], 16)
            val lo = Character.digit(hex[2 * i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/** UUID text <-> the 16 raw bytes in RFC 4122 order (big-endian fields), exactly as written to the chunk header. */
object Uuids {
    /** Null if [uuid] is not a canonical 8-4-4-4-12 hexadecimal UUID. */
    fun toBytes(uuid: String): ByteArray? {
        if (uuid.length != 36) return null
        for (i in intArrayOf(8, 13, 18, 23)) if (uuid[i] != '-') return null
        val hex = uuid.replace("-", "")
        if (hex.length != 32) return null
        return Hex.decode(hex)
    }

    fun fromBytes(b: ByteArray, off: Int = 0): String {
        val h = Hex.encode(b, off, 16)
        return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
    }

    fun random(): String = java.util.UUID.randomUUID().toString()
}

/**
 * Binary frame on the cd-files channel (PROTOCOL.md section 6):
 * `[16 bytes xid, RFC 4122 order][8 bytes big-endian file offset][payload of at most 15 000 bytes]`.
 * Tested against Shared/test-vectors/chunks.json (the same file the host and the JS reference use).
 */
object ChunkFrame {
    const val HEADER_SIZE = 24
    const val MAX_PAYLOAD = 15_000
    /** 2^53 - 1: portable across JS / Kotlin / C#. */
    const val MAX_OFFSET = 9_007_199_254_740_991L

    sealed interface Decoded {
        data class Ok(val xid: String, val offset: Long, val payloadOffset: Int, val payloadLength: Int) : Decoded
        data class Rejected(val reason: String) : Decoded
    }

    fun encode(xid: String, offset: Long, payload: ByteArray, payloadOff: Int = 0, payloadLen: Int = payload.size - payloadOff): ByteArray {
        val id = Uuids.toBytes(xid) ?: throw IllegalArgumentException("bad uuid")
        require(offset in 0..MAX_OFFSET) { "offset out of range" }
        require(payloadLen in 0..MAX_PAYLOAD) { "payload too large" }
        require(payloadOff >= 0 && payloadOff + payloadLen <= payload.size) { "payload range" }
        val frame = ByteArray(HEADER_SIZE + payloadLen)
        System.arraycopy(id, 0, frame, 0, 16)
        var o = offset
        for (i in 23 downTo 16) {          // big-endian
            frame[i] = (o and 0xff).toByte()
            o = o ushr 8
        }
        System.arraycopy(payload, payloadOff, frame, HEADER_SIZE, payloadLen)
        return frame
    }

    fun decode(frame: ByteArray, length: Int = frame.size): Decoded {
        if (length < HEADER_SIZE) return Decoded.Rejected("too_short")
        if (length - HEADER_SIZE > MAX_PAYLOAD) return Decoded.Rejected("payload_too_large")
        var off = 0L
        for (i in 16 until 24) off = (off shl 8) or (frame[i].toLong() and 0xff)
        // A set top bit makes the Long negative (>= 2^63): reject it together with everything above 2^53 - 1.
        if (off < 0 || off > MAX_OFFSET) return Decoded.Rejected("offset_out_of_range")
        return Decoded.Ok(Uuids.fromBytes(frame, 0), off, HEADER_SIZE, length - HEADER_SIZE)
    }
}
