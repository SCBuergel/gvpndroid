package org.gnosisvpn.stub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.gnosisvpn.stub.Tunnel as T

/**
 * The phone on 2026-12-03 (finding R8-2): the core reported 24 stalls in 40 minutes (inbound quiet
 * or one missed tunnel ping) and reconnected once. The app showed every stall as "Reconnecting",
 * then "Back online", and restarted the session's time. A stall is connected; only the core's
 * reconnect is a reconnect, and the session's time runs on through it.
 */
class R8_2StallIsNotReconnectTest {
    private val ger = T.Location("0xger", "GVPN-GER-1", "DE", T.ExitHealth("DE", pingMs = 120, slotsTotal = 10, slotsFree = 6, pathValue = 1.0))
    private val live = T.Session(ger.id, 1, step = 9, steps = 10, bytesLeft = 600_000_000, payment = T.Payment.FUNDED)
    private class Hooks : EngineHooks { override fun connectVpn() {}; override fun disconnectVpn() {} }
    private fun GnosisEngine.tick(n: Int = 1) = repeat(n) { t += 1; step(1.0) }

    private fun connected(): Pair<FakeTunnel, GnosisEngine> {
        val tn = FakeTunnel(); val e = GnosisEngine({ tn }); e.hooks = Hooks(); e.start()
        tn.phase = "running"; tn.locations = listOf(ger); e.tick()
        tn.state = T.State.CONNECTED; tn.session = live; e.tick()
        return tn to e
    }

    @Test fun aStallStaysConnectedWithoutAFlash() {
        val (tn, e) = connected()
        e.tick(120)
        val before = e.sessionRows().toMap()["Connected for"]
        e.flash = null
        tn.session = live.copy(stalled = true); e.tick(5)
        assertEquals(Conn.CONNECTED, e.conn)
        tn.session = live; e.tick()
        assertEquals(Conn.CONNECTED, e.conn)
        assertNull("no Back online for a stall", e.flash)
        assertEquals(before, e.sessionRows().toMap()["Connected for"])
    }

    @Test fun theCoresReconnectIsShownAndTheSessionTimeRunsOn() {
        val (tn, e) = connected()
        e.tick(180)
        tn.session = T.Session(ger.id, 1, reconnecting = true); e.tick(3)
        assertEquals(Conn.RECONNECTING, e.conn)
        tn.session = live; e.tick()
        assertEquals(Conn.CONNECTED, e.conn)
        assertEquals("Back online.", e.flash?.lead)
        assertEquals("the session time restarted", "3 min", e.sessionRows().toMap()["Connected for"])
    }
}
