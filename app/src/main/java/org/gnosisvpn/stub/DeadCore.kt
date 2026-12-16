package org.gnosisvpn.stub

/**
 * Notices a node that can't reach any exit any more although the phone has internet (R11-2).
 *
 * After some minutes of a bad network the node may stay unable to open a session for good: once, on
 * 2026-12-16 (emulator, 12 min of UDP with 1-3 % loss and reordering), it kept retrying for more than 10 min
 * on a clean network, none of its path probes came back, and only a new process connected again (71 s).
 *
 * Fed with every status. An exit unreachable for [FIRST_MS] in a row says nothing about the node: the exit
 * may be down, and then a restart would only throw away the paid session the core resumes. So the first
 * answer is [Action.ASK]: GnosisTunnel sends quick checks to other exits. If one answers, the node works and
 * is left alone until the wait has passed again; if none does within [ASK_MS], the answer is
 * [Action.RESTART]. The wait doubles with every restart up to [MAX_MS], until a connection was reached or
 * the user stopped wanting one.
 */
class DeadCore {
    enum class Action { NONE, ASK, RESTART }

    private var since = -1L
    private var asked = -1L
    private var askedWall = 0L
    private var wait = FIRST_MS

    /**
     * [internet] is only called while [unreachable]; [otherAnswered] gets the wall-clock time of the ASK.
     * [nowMs] must not jump (elapsedRealtime), [wallMs] is the clock the core's check times use.
     */
    fun check(wanted: Boolean, connected: Boolean, unreachable: Boolean, internet: () -> Boolean, otherAnswered: (Long) -> Boolean, nowMs: Long, wallMs: Long): Action {
        if (!wanted || connected) wait = FIRST_MS
        if (!wanted || connected || !unreachable || !internet()) { since = -1L; asked = -1L; return Action.NONE }
        if (since < 0) since = nowMs
        if (asked >= 0) {
            if (otherAnswered(askedWall)) { asked = -1L; since = nowMs; return Action.NONE }
            if (nowMs - asked < ASK_MS) return Action.NONE
            asked = -1L; since = -1L
            wait = minOf(wait * 2, MAX_MS)
            return Action.RESTART
        }
        if (nowMs - since < wait) return Action.NONE
        asked = nowMs; askedWall = wallMs
        return Action.ASK
    }

    companion object {
        const val FIRST_MS = 180_000L
        const val MAX_MS = 1_800_000L
        /** The core bounds a quick check at 30 s. */
        const val ASK_MS = 45_000L
    }
}
