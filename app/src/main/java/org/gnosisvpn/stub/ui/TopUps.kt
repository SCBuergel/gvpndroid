package org.gnosisvpn.stub.ui

import java.math.BigDecimal

/**
 * Tells a payment from outside from the node's own money coming back: a payment channel that closes returns its wxHOPR to the
 * Safe, and that looked like "Payment received" (the owner's phone, 2026-12-16: 30 wxHOPR from two closed channels).
 *
 * A rise of the Safe counts only if Safe and channels together rose. The two are not read at the same moment, so a rise is
 * judged once it is [SETTLE_MS] old, against the Safe just before it and the most the channels held in the [SETTLE_MS] before it. Pure code; the caller feeds every wallet reading.
 */
class TopUps {
    private data class Reading(val at: Long, val safe: BigDecimal, val channels: BigDecimal)
    private data class Rise(val at: Long, val safe: BigDecimal, val total: BigDecimal)

    /** The readings of the last [SETTLE_MS]. */
    private val recent = ArrayDeque<Reading>()
    private var channels = BigDecimal.ZERO
    private var rise: Rise? = null

    /** A new reading: the Safe's wxHOPR and what is in channels (closing ones too), null if unknown. The payment, once sure of one. */
    fun reading(now: Long, safe: BigDecimal, inChannels: BigDecimal?): BigDecimal? {
        inChannels?.let { channels = it }
        val before = recent.lastOrNull()
        if (before != null && rise == null && safe > before.safe + LEAST) rise = Rise(now, before.safe, before.safe + recent.maxOf { it.channels })
        while (recent.size > 1 && now - recent.first().at > SETTLE_MS) recent.removeFirst()
        recent.addLast(Reading(now, safe, channels))
        val r = rise ?: return null
        if (now - r.at < SETTLE_MS) return null
        rise = null
        // never more than the Safe's own rise: channels that were only listed late are no payment
        return minOf(safe + channels - r.total, safe - r.safe).takeIf { it > LEAST }
    }

    companion object {
        val LEAST = BigDecimal("0.5")
        /** The wallet is read every 20 s; Safe and channel list may be a reading or two apart. */
        const val SETTLE_MS = 45_000L
    }
}
