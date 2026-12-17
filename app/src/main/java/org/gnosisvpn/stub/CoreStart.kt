package org.gnosisvpn.stub

/**
 * What to do when `GnosisNative.startCore` refuses because the core before it is not quite gone: try again for a while. A node
 * that never lets go of its ticket store (a task of it hangs) needs a new process, as the desktop gives its worker after every
 * final connection error: without it the app stayed at "Connecting" for good (emulator, 2026-12-16, after 30 min of a dead exit).
 */
internal object CoreStart {
    enum class Next { RETRY, FAIL, NEW_PROCESS }

    /** The texts of rust/gnosis_vpn-android (start_core). */
    const val RUNNING = "core already running"
    const val NODE_STOPPING = "the last node is still stopping"

    private const val RUNNING_MS = 20_000
    private const val STOPPING_MS = 30_000

    fun next(error: String, waitedMs: Int): Next = when {
        error == RUNNING && waitedMs < RUNNING_MS -> Next.RETRY
        error == NODE_STOPPING -> if (waitedMs < STOPPING_MS) Next.RETRY else Next.NEW_PROCESS
        else -> Next.FAIL
    }
}
