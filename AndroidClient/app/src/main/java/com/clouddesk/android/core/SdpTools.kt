package com.clouddesk.android.core

/**
 * SDP munging helpers. PROTOCOL.md section 4 wants H.264 (packetization-mode=1, profile-level-id 42e01f = Constrained Baseline 3.1)
 * preferred. We only REORDER the payload types of the video m-line (H.264 first); nothing is removed, so negotiation can still
 * fall back if the host cannot do H.264. The host must not send a codec its answer did not select.
 */
object SdpTools {
    private val RTPMAP = Regex("^a=rtpmap:(\\d+) ([^/\\s]+)/")
    private val FMTP = Regex("^a=fmtp:(\\d+) (.*)$")

    fun hasH264(sdp: String): Boolean = sdp.contains("H264/90000", ignoreCase = true)

    fun preferH264(sdp: String): String {
        val sep = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(sep).toMutableList()
        val mIndex = lines.indexOfFirst { it.startsWith("m=video") }
        if (mIndex < 0) return sdp
        var end = lines.size
        for (i in mIndex + 1 until lines.size) if (lines[i].startsWith("m=")) { end = i; break }

        val codecOf = HashMap<String, String>()
        val params = HashMap<String, String>()
        for (i in mIndex + 1 until end) {
            RTPMAP.find(lines[i])?.let { codecOf[it.groupValues[1]] = it.groupValues[2].uppercase() }
            FMTP.find(lines[i])?.let { params[it.groupValues[1]] = it.groupValues[2].lowercase() }
        }

        val tokens = lines[mIndex].split(' ')
        if (tokens.size < 4) return sdp
        val header = tokens.subList(0, 3)
        val payloadTypes = tokens.subList(3, tokens.size)
        val h264 = payloadTypes.filter { codecOf[it] == "H264" }
        if (h264.isEmpty()) return sdp

        fun score(pt: String): Int {
            val p = params[pt] ?: ""
            val mode1 = p.contains("packetization-mode=1")
            return when {
                mode1 && p.contains("profile-level-id=42e01f") -> 0
                mode1 -> 1
                else -> 2
            }
        }

        val sortedH264 = h264.sortedBy { score(it) }   // sortedBy is stable
        val others = payloadTypes.filter { it !in h264 }
        lines[mIndex] = (header + sortedH264 + others).joinToString(" ")
        return lines.joinToString(sep)
    }
}
