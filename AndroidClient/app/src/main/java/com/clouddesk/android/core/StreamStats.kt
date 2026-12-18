package com.clouddesk.android.core

/** A snapshot of the video receiver's cumulative counters (from WebRTC `inbound-rtp` stats). */
data class InboundSample(
    val timeMs: Long,
    val bytesReceived: Long,
    val framesDecoded: Long,
    val packetsReceived: Long,
    val packetsLost: Long,
    val frameWidth: Int? = null,
    val frameHeight: Int? = null,
)

/**
 * MEASURED values only, computed on this phone from what it actually received. A value is null until it can be measured.
 * Nothing here is ever taken from a preset or from what the host merely advertises.
 */
data class MeasuredStats(
    val fps: Double? = null,
    val kbps: Double? = null,
    val lossPercent: Double? = null,
    val rttMs: Double? = null,
    val width: Int? = null,
    val height: Int? = null,
)

object StreamStatsMath {
    /**
     * Rates between two samples. Returns nulls for the rate fields if the interval is not positive or a counter went backwards
     * (e.g. the receiver was recreated), instead of reporting nonsense.
     */
    fun compute(prev: InboundSample?, cur: InboundSample, rttMs: Double?): MeasuredStats {
        val base = MeasuredStats(rttMs = rttMs?.takeIf { it >= 0 }, width = cur.frameWidth, height = cur.frameHeight)
        if (prev == null) return base
        val dtMs = cur.timeMs - prev.timeMs
        if (dtMs <= 0) return base
        val dBytes = cur.bytesReceived - prev.bytesReceived
        val dFrames = cur.framesDecoded - prev.framesDecoded
        val dRecv = cur.packetsReceived - prev.packetsReceived
        val dLost = cur.packetsLost - prev.packetsLost
        if (dBytes < 0 || dFrames < 0 || dRecv < 0) return base
        val seconds = dtMs / 1000.0
        // packetsLost can legitimately go down (late/duplicate packets): treat a negative delta as 0.
        val lost = if (dLost < 0) 0L else dLost
        val total = lost + dRecv
        return base.copy(
            fps = dFrames / seconds,
            kbps = dBytes * 8.0 / seconds / 1000.0,
            lossPercent = if (total > 0) lost * 100.0 / total else null,
        )
    }
}

/** One ICE candidate pair as reported by `getStats`, reduced to what the transport badge needs. */
data class CandidatePairInfo(
    val localType: String?,
    val remoteType: String?,
    val selected: Boolean,
    val nominated: Boolean,
    val state: String?,
    val rttMs: Double?,
)

/** Maps the selected candidate pair to the protocol's transport label (PROTOCOL.md section 3): host->lan, srflx/prflx->p2p, relay->relay. */
object TransportClassifier {
    /** `lan`, `p2p` or `relay`; null if neither candidate type is known yet. */
    fun classify(localType: String?, remoteType: String?): String? {
        val l = localType?.lowercase()
        val r = remoteType?.lowercase()
        if (l == null && r == null) return null
        if (l == "relay" || r == "relay") return "relay"
        if (l == "srflx" || l == "prflx" || r == "srflx" || r == "prflx") return "p2p"
        if (l == "host" && r == "host") return "lan"
        // one side unknown: prefer not to claim "lan" on partial information
        return if (l == "host" || r == "host") null else "p2p"
    }

    /** The pair actually in use: the transport's selected pair, else a nominated succeeded pair. */
    fun pick(pairs: List<CandidatePairInfo>): CandidatePairInfo? =
        pairs.firstOrNull { it.selected }
            ?: pairs.firstOrNull { it.nominated && it.state == "succeeded" }
}
