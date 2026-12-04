package org.gnosisvpn.stub

/**
 * Stops the Gnosis core while the app is in the background and no VPN is wanted, and starts it
 * again when the app is shown (R10-1).
 *
 * Why: with the VPN down, TunnelService is not a foreground service, and Android 15+ blocks the
 * network of an app that is not in the foreground (netpolicy `APP_BACKGROUND`, sends fail with
 * EPERM). A core left running then sees every peer and Blokli go silent, and its channel strategy
 * starts closing channels after 3 ticks (emulator, Android 17, 2026-12-04). A connect from the
 * Quick Settings tile or Always-on VPN starts the core itself (GnosisTunnel.connect), so nothing
 * needs it while stopped.
 *
 * Main thread only. [schedule] runs its block after the delay unless [cancel] is called first.
 */
internal class IdleCore(
    private val graceMs: Long,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val cancel: () -> Unit,
    /** Whether no VPN is wanted now (the tunnel is disconnected or failed). */
    private val idle: () -> Boolean,
    private val stop: () -> Unit,
    private val start: () -> Unit,
) {
    private var shown = 0
    private var pending = false

    val inBackground get() = shown == 0

    fun activityStarted() {
        shown++
        if (shown == 1) {
            if (pending) { cancel(); pending = false }
            start()   // idempotent: a running core is kept
        }
    }

    fun activityStopped() {
        if (shown > 0) shown--
        check()
    }

    /** After a tunnel state change, and at process start (which may be in the background). */
    fun check() {
        if (!inBackground || !idle() || pending) return
        pending = true
        schedule(graceMs) {
            pending = false
            if (inBackground && idle()) stop()
        }
    }

    companion object {
        /** Long enough for a rotation, a share sheet or a quick look at another app. */
        const val GRACE_MS = 30_000L
    }
}
