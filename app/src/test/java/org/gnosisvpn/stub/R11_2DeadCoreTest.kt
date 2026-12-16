package org.gnosisvpn.stub

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R11-2: a node that stays cut off after a bad network is replaced by a new core. */
class R11_2DeadCoreTest {
    private fun DeadCore.run(fromS: Int, toS: Int, connected: Boolean = false, unreachable: Boolean = true, internet: Boolean = true) =
        (fromS until toS step 2).filter { check(connected, unreachable, internet, it * 1000L) }

    @Test fun restartsAfterThreeMinutesAndThenLessAndLessOften() {
        val fired = DeadCore().run(0, 7200)
        assertEquals(180, fired[0])
        assertEquals(listOf(362, 722, 1442, 1802), fired.zipWithNext { a, b -> b - a }.take(4))
    }

    @Test fun aConnectionOrMissingInternetStartsTheWaitOver() {
        val d = DeadCore()
        assertTrue(d.run(0, 170).isEmpty())
        assertTrue("no internet: a new core could not reach anything either", d.run(170, 400, internet = false).isEmpty())
        assertTrue(d.run(400, 570).isEmpty())
        d.run(570, 572, connected = true)
        assertEquals(listOf(752), d.run(572, 754))
    }

    private fun status(type: String, issue: String?, step: String = "checking_exit") = JSONObject(
        """{"connection":{"type":"$type","destination":"x","step":{"type":"$step"},"issue":${issue?.let { """{"kind":{"type":"$it"},"message":"m","attempts":7}""" }}}}""")

    @Test fun onlyAnUnreachableExitCounts() {
        assertTrue(GnosisProtocol.exitUnreachable(status("reconnecting", "exit_unreachable")))
        assertTrue(GnosisProtocol.exitUnreachable(status("connecting", "registration_failed", "securing")))
        assertFalse("a full or slow exit has no issue", GnosisProtocol.exitUnreachable(status("connecting", null)))
        assertFalse("a new core can't pay either", GnosisProtocol.exitUnreachable(status("connecting", "payment_failed", "paying")))
        assertFalse(GnosisProtocol.exitUnreachable(status("connecting", "insufficient_funds", "paying")))
        assertFalse(GnosisProtocol.exitUnreachable(JSONObject("""{"connection":{"type":"connected","issue":null}}""")))
    }
}
