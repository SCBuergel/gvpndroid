package org.gnosisvpn.stub.ui

import java.math.BigDecimal

/**
 * Tells a payment from outside from the node's own money coming back: a payment channel that closes returns its wxHOPR to the
 * Safe, and that looked like "Payment received" (the owner's phone, 2026-12-16: 30 wxHOPR from two closed channels).
 *
 * A rise of the Safe counts only if Safe and channels together rose. The two are not read at the same moment, so a rise is
 * judged once it is [SETTLE_MS] old. Pure code; the caller feeds every wallet reading.
 */
class TopUps {
    private data class Rise(val at: Long, val safe: BigDecimal, val channels: BigDecimal)

    private var last: Rise? = null
    private var rise: Rise? = null

    /** A new reading: the Safe's wxHOPR and what is in channels (closing ones too), null if unknown. The payment, once sure of one. */
    fun reading(now: Long, safe: BigDecimal, channels: BigDecimal?): BigDecimal? {
        val ch = channels ?: last?.channels ?: BigDecimal.ZERO
        val before = last
        last = Rise(now, safe, ch)
        if (before == null) return null
        if (rise == null && safe > before.safe + LEAST) rise = before.copy(at = now)
        val r = rise ?: return null
        if (now - r.at < SETTLE_MS) return null
        rise = null
        // never more than the Safe's own rise: channels that were only listed late are no payment
        return minOf(safe + ch - r.safe - r.channels, safe - r.safe).takeIf { it > LEAST }
    }

    companion object {
        val LEAST = BigDecimal("0.5")
        /** The wallet is read every 20 s; a closed channel leaves the list one or two readings after the Safe has the money. */
        const val SETTLE_MS = 45_000L
    }
}
