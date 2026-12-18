package com.clouddesk.android.core

import kotlin.math.min
import kotlin.math.pow

/**
 * Reconnect delay: 1 s, 2 s, 4 s ... capped at 30 s, each multiplied by a random 0.5 to 1.0 jitter
 * (same schedule as the Windows host's Backoff.cs and PROTOCOL.md section 2.1).
 */
class Backoff(private val random: () -> Double = { Math.random() }) {
    private var attempt = 0

    /** The next delay in milliseconds; advances the schedule. */
    fun nextMs(): Long {
        val nominal = nominalMs(attempt++)
        return (nominal * (0.5 + random() * 0.5)).toLong()
    }

    /** Like [nextMs] but never shorter than [floorMs] (used after close code 4429 "rate limited"). */
    fun nextMsAtLeast(floorMs: Long): Long = maxOf(floorMs, nextMs())

    fun reset() {
        attempt = 0
    }

    companion object {
        const val MAX_MS = 30_000.0

        fun nominalMs(attempt: Int): Double =
            min(MAX_MS, 1000.0 * 2.0.pow(min(attempt.coerceAtLeast(0), 10).toDouble()))
    }
}
