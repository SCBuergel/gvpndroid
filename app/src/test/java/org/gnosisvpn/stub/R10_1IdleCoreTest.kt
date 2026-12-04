package org.gnosisvpn.stub

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * IdleCore: the core stops 30 s after the app went to the background with no VPN wanted, where
 * Android blocks its network, and starts again when the app is shown (R10-1).
 */
class R10_1IdleCoreTest {
    private var idle = true
    private val log = mutableListOf<String>()
    private var timer: (() -> Unit)? = null
    private val core = IdleCore(
        IdleCore.GRACE_MS,
        schedule = { ms, block -> assertEquals(IdleCore.GRACE_MS, ms); log += "schedule"; timer = block },
        cancel = { log += "cancel"; timer = null },
        idle = { idle },
        stop = { log += "stop" },
        start = { log += "start" },
    )
    private fun fire() { val t = timer!!; timer = null; t() }

    @Test fun aProcessStartedInTheBackgroundStopsTheCoreAfterTheGrace() {
        core.check()
        fire()
        assertEquals(listOf("schedule", "stop"), log)
    }

    @Test fun showingTheAppWithinTheGraceKeepsTheCore() {
        core.check()
        core.activityStarted()
        assertEquals(listOf("schedule", "cancel", "start"), log)
        assertEquals(null, timer)
    }

    @Test fun leavingTheAppWhileConnectedKeepsTheCoreAndADisconnectThenStopsIt() {
        core.activityStarted(); idle = false
        core.activityStopped()
        assertEquals(listOf("start"), log)
        idle = true; core.check()   // disconnected from the notification
        fire()
        assertEquals(listOf("start", "schedule", "stop"), log)
    }

    @Test fun aConnectDuringTheGraceKeepsTheCore() {
        core.check()
        idle = false   // Quick Settings tile or Always-on VPN
        fire()
        assertEquals(listOf("schedule"), log)
    }

    @Test fun switchingBetweenTheAppsOwnActivitiesIsNotTheBackground() {
        core.activityStarted(); core.activityStarted(); core.activityStopped()
        assertEquals(listOf("start"), log)
        assertEquals(null, timer)
    }

    @Test fun repeatedChecksScheduleOnce() {
        core.check(); core.check(); core.activityStopped()
        assertEquals(listOf("schedule"), log)
    }

    @Test fun theAppShownAgainStartsTheCore() {
        core.check(); fire()
        core.activityStarted()
        assertEquals(listOf("schedule", "stop", "start"), log)
    }
}
