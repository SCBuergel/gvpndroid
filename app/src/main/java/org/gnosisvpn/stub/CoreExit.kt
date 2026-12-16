package org.gnosisvpn.stub

/**
 * What GnosisTunnel does when its current core exits by itself (core_stopped or core_error not
 * caused by our stopCore), or that [DeadCore] had stopped to replace it. Upstream's core returns
 * after a final connection error or when Blokli moved, expecting its root process to start a new
 * one; on Android nothing else does.
 */
internal enum class CoreExit {
    /** No connection is wanted or under way: stay idle, the next connect starts a core. */
    IDLE,
    /** Start a new core and connect it to the same target, keeping the tun (traffic stays blocked). */
    RESTART,
    /** Restarted too often without reaching a connection: end the attempt with a reason. */
    GIVE_UP;

    companion object {
        /** Restarts in a row without a connection before giving up. */
        const val MAX_RESTARTS = 3

        /**
         * [connecting]: the user wants the VPN and the tunnel is connecting or connected. [replaced]: the
         * watchdog stopped this core for a new one; that never gives up (which would close the tun).
         */
        fun decide(connecting: Boolean, restartsSinceConnected: Int, replaced: Boolean = false): CoreExit = when {
            !connecting -> IDLE
            replaced -> RESTART
            restartsSinceConnected < MAX_RESTARTS -> RESTART
            else -> GIVE_UP
        }

        /** The restart count after a RESTART: a [replaced] core did not fail by itself. */
        fun countAfter(restartsSinceConnected: Int, replaced: Boolean) = if (replaced) restartsSinceConnected else restartsSinceConnected + 1
    }
}
