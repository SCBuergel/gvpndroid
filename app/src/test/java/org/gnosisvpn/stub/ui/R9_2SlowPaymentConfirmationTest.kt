package org.gnosisvpn.stub.ui

import org.gnosisvpn.stub.GnosisProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.gnosisvpn.stub.Tunnel as T

/**
 * Phone, 2026-12-04: a reconnect to GVPN-LT-1 waited 3 min for the exit to see its payment, over a
 * route that had gone dead, and the core reported no issue all that time, so the screen said only
 * "Payment sent, waiting for the exit to see it" until the user disconnected. After
 * [PAY_WAIT_SHOWN_S] the app says so and points at another exit.
 */
class R9_2SlowPaymentConfirmationTest {
    private val lt = T.Location("0xlt", "GVPN-LT-1", "LT", T.ExitHealth("LT", pingMs = 120, slotsTotal = 10, slotsFree = 6, pathValue = 1.0))
    private val waiting = T.Session(lt.id, 1, step = 3, steps = 6, stepName = GnosisProtocol.PAYMENT_SENT, payment = T.Payment.FUNDED, reconnecting = true)
    private class Hooks : EngineHooks { override fun connectVpn() {}; override fun disconnectVpn() {} }
    private fun GnosisEngine.tick(n: Int = 1) = repeat(n) { t += 1; step(1.0) }

    @Test fun aLongWaitIsSaidAndEndsWithTheWait() {
        val tn = FakeTunnel(); val e = GnosisEngine({ tn }); e.hooks = Hooks(); e.start()
        tn.phase = "running"; tn.locations = listOf(lt); e.tick()
        tn.state = T.State.CONNECTED; tn.session = waiting; e.tick()
        e.tick(PAY_WAIT_SHOWN_S.toInt() - 5)
        assertNull("a normal wait says nothing", e.connectIssue())
        e.tick(90)
        val msg = e.connectIssue()!!
        assertTrue(msg, msg.startsWith("The exit hasn’t confirmed the payment after 3 min."))
        tn.session = waiting.copy(issue = "The payment didn’t go through. Retrying.")
        e.tick()
        assertEquals("the core's own issue comes first", "The payment didn’t go through. Retrying.", e.connectIssue())
        tn.session = waiting.copy(stepName = "Connected", step = 5, reconnecting = false); e.tick()
        assertNull(e.connectIssue())
        tn.session = waiting; e.tick(10)
        assertNull("a new wait starts from zero", e.connectIssue())
    }
}
