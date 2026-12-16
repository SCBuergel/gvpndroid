package org.gnosisvpn.stub

/**
 * Notices a connect the core forgot (R11-1). A connect to a full exit waits for a free slot, but the core
 * (gnosis_vpn-client d43e49f, core/mod.rs `Results::Probe`) only goes on when its probe session becomes
 * ready, not when a later load check finds a slot: it then stays at "checking the exit" although the exit
 * is ready, until something else moves it. Sending the same connect again does (GnosisTunnel.statusLoop).
 *
 * Fed with every status; true once the exit was ready for [AFTER_MS] in a row while the core still waited,
 * and again every [AFTER_MS] while nothing changes. Longer than the core's own retry delays (about 15 s).
 */
class StuckConnect {
    private var since = -1L

    fun check(waiting: Boolean, nowMs: Long): Boolean {
        if (!waiting) { since = -1L; return false }
        if (since < 0) since = nowMs
        if (nowMs - since < AFTER_MS) return false
        since = nowMs
        return true
    }

    companion object { const val AFTER_MS = 20_000L }
}
