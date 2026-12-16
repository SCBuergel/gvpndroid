package org.gnosisvpn.stub

/**
 * Notices a core that can't reach any exit any more although the phone has internet (R11-2).
 *
 * After some minutes of a bad network the node may stay unable to open a session for good: on 2026-12-15
 * (emulator, UDP with 1-3 % loss and reordering for 6 min) it kept retrying for more than 10 min on a clean
 * network, none of its path probes came back, and only a new core connected again (within 71 s).
 * GnosisTunnel.statusLoop restarts the core when this says so, and keeps the tun (traffic stays blocked).
 *
 * Fed with every status. [check] is true once the core was [unreachable] for [FIRST_MS] in a row with
 * internet; the wait doubles with every restart up to [MAX_MS], until a connection was reached: a restart
 * gives up the paid session, so one that did not help must not repeat quickly.
 */
class DeadCore {
    private var since = -1L
    private var wait = FIRST_MS

    fun check(connected: Boolean, unreachable: Boolean, internet: Boolean, nowMs: Long): Boolean {
        if (connected) wait = FIRST_MS
        if (connected || !unreachable || !internet) { since = -1L; return false }
        if (since < 0) since = nowMs
        if (nowMs - since < wait) return false
        since = -1L
        wait = minOf(wait * 2, MAX_MS)
        return true
    }

    companion object {
        const val FIRST_MS = 180_000L
        const val MAX_MS = 1_800_000L
    }
}
