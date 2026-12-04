package org.gnosisvpn.stub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.gnosisvpn.stub.Tunnel as T

/**
 * The phone on 2026-12-03 (finding R8-1): connected to Germany, the current best location, the full
 * location list no longer had Germany. The list dropped the exit in use, and in the simple view also
 * the best one. Every usable exit stays in the list, in every view and on every tab.
 */
class R8_1BestExitInListTest {
    private fun loc(id: String, cc: String, pv: Double, ping: Int) =
        T.Location(id, "Exit $id", "City $id", T.ExitHealth(cc, pingMs = ping, slotsTotal = 10, slotsFree = 6, pathValue = pv))
    private val ger = loc("0xger", "DE", 1.0, 120)
    private val others = listOf(loc("0xfra", "FR", 0.9, 300), loc("0xlt", "LT", 0.8, 400), loc("0xuk", "GB", 0.7, 500))
    private class Hooks : EngineHooks { override fun connectVpn() {}; override fun disconnectVpn() {} }
    private fun GnosisEngine.tick(n: Int = 1) = repeat(n) { t += 1; step(1.0) }

    private fun connectedToTheBest(): GnosisEngine {
        val tn = FakeTunnel(); val e = GnosisEngine({ tn }); e.hooks = Hooks(); e.start()
        tn.phase = "running"; tn.locations = listOf(ger) + others; e.tick()
        tn.state = T.State.CONNECTED
        tn.session = T.Session(ger.id, 1, step = 9, steps = 10, bytesLeft = 600_000_000, payment = T.Payment.FUNDED); e.tick()
        return e
    }

    @Test fun theExitInUseAndTheBestAreListed() {
        val e = connectedToTheBest()
        assertEquals(ger.id, e.loc); assertEquals(ger.id, e.best()?.id)
        for (simple in listOf(true, false)) for (tab in listOf("best", "rel", "alpha")) {
            e.simple = simple; e.ptab = tab; e.pall = true
            val ids = e.pickList().first.map { it.id }
            assertTrue("simple=$simple tab=$tab: $ids", ger.id in ids)
            assertEquals("simple=$simple tab=$tab", 4, ids.size)
        }
    }

    @Test fun theBestLeadsTheBestTab() {
        val e = connectedToTheBest()
        e.ptab = "best"; e.pall = false
        assertEquals(ger.id, e.pickList().first.first().id)
    }

    @Test fun searchFindsTheExitInUse() {
        val e = connectedToTheBest()
        e.q = e.ex(ger.id).country.take(4)   // "Germ"
        assertEquals(listOf(ger.id), e.pickList().first.map { it.id })
    }
}
