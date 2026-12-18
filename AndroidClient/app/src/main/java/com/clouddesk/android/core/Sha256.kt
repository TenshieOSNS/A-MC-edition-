package com.clouddesk.android.core

import java.security.MessageDigest

/** Incremental SHA-256 producing lower-case hex (the format `end.sha256` and `transfer_report` use). */
class Sha256 {
    private val md: MessageDigest = MessageDigest.getInstance("SHA-256")

    fun update(buf: ByteArray, off: Int = 0, len: Int = buf.size - off) {
        md.update(buf, off, len)
    }

    /** Finishes the hash and resets this instance. */
    fun hexDigest(): String = Hex.encode(md.digest())

    companion object {
        fun hex(bytes: ByteArray): String {
            val h = Sha256()
            h.update(bytes)
            return h.hexDigest()
        }

        fun isValidHex(s: String?): Boolean =
            s != null && s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
    }
}
