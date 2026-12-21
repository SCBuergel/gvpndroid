package org.gnosisvpn.stub

import org.gnosisvpn.stub.DeadCore.Action
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R11-2: a node that stays cut off after a bad network is replaced by a new core; a node whose exit is down is not. */
class R11_2DeadCoreTest {
    private val wall0 = 1_797_000_000_000L

    /** Feeds a status every 2 s and returns the second of each action. */
    private fun DeadCore.run(fromS: Int, toS: Int, wanted: Boolean = true, connected: Boolean = false, unreachable: Boolean = true,
                             internet: Boolean = true, answers: Boolean = false) =
        (fromS until toS step 2).mapNotNull { s ->
            val a = check(wanted, connected, unreachable, { internet }, { asked -> answers && wall0 + s * 1000L > asked }, s * 1000L, wall0 + s * 1000L)
            if (a == Action.NONE) null else s to a
        }

    @Test fun asksOtherExitsAfterThreeMinutesAndRestartsWhenNoneAnswers() {
        val fired = DeadCore().run(0, 7200)
        assertEquals(listOf(180 to Action.ASK, 226 to Action.RESTART), fired.take(2))
        val restarts = fired.filter { it.second == Action.RESTART }.map { it.first }
        assertEquals("the wait doubles", listOf(408, 768, 1488), restarts.zipWithNext { a, b -> b - a }.take(3))
    }

    @Test fun aNodeThatReachesAnotherExitIsNeverRestarted() {
        val fired = DeadCore().run(0, 3600, answers = true)
        assertTrue(fired.isNotEmpty())
        assertTrue("$fired", fired.all { it.second == Action.ASK })
    }

    @Test fun aConnectionMissingInternetOrADisconnectStartsOver() {
        val d = DeadCore()
        assertTrue(d.run(0, 170).isEmpty())
        assertTrue("no internet: a new core could not reach anything either", d.run(170, 400, internet = false).isEmpty())
        assertTrue(d.run(400, 570).isEmpty())
        d.run(570, 572, connected = true)
        assertEquals(752 to Action.ASK, d.run(572, 900).first())
        // After restarts the wait is long; a new connect by the user starts with the short one.
        val e = DeadCore(); e.run(0, 2000)
        e.run(2000, 2002, wanted = false)
        assertEquals(2182 to Action.ASK, e.run(2002, 2400).first())
    }

    @Test fun internetIsOnlyLookedUpWhenNeeded() {
        DeadCore().check(true, false, unreachable = false, { error("asked for nothing") }, { false }, 0, wall0)
    }

    /** A core the watchdog replaced is started again even after the core's own failures used up their restarts. */
    @Test fun aReplacedCoreNeverEndsTheVpn() {
        assertEquals(CoreExit.GIVE_UP, CoreExit.decide(connecting = true, restartsSinceConnected = CoreExit.MAX_RESTARTS))
        assertEquals(CoreExit.RESTART, CoreExit.decide(connecting = true, restartsSinceConnected = CoreExit.MAX_RESTARTS, replaced = true))
        assertEquals(CoreExit.IDLE, CoreExit.decide(connecting = false, restartsSinceConnected = 0, replaced = true))
        assertEquals(2, CoreExit.countAfter(2, replaced = true))
        assertEquals(3, CoreExit.countAfter(2, replaced = false))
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

    @Test fun asksTheTwoBestOtherExitsAndReadsTheirAnswer() {
        fun dest(id: String, state: String, best: Int, qp: String) =
            """{"destination":{"id":"$id"},"route_health":{"state":{"type":"$state"},"quality":{"score":$best},"quick_probe":$qp}}"""
        val old = """{"type":"checked","checked_at":1000}"""; val new = """{"type":"checked","checked_at":3000}"""
        fun data(qpY: String, qpX: String = "null") = JSONObject("""{"connection":{"type":"reconnecting","destination":"x"},"destinations":[
            ${dest("x", "check_failed", 100, qpX)},${dest("a", "routable", 40, "null")},${dest("y", "routable", 90, qpY)},
            ${dest("z", "routable", 70, """{"type":"failed","checked_at":3000,"error":"e"}""")},${dest("n", "no_route", 99, "null")}]}""")
        assertEquals(listOf("y", "z"), GnosisProtocol.otherExits(data("null"), 2))
        assertFalse(GnosisProtocol.otherExitAnswered(data("null"), 2000))
        assertFalse("an answer from before the question", GnosisProtocol.otherExitAnswered(data(old), 2000))
        assertFalse("the wanted exit itself", GnosisProtocol.otherExitAnswered(data("null", new), 2000))
        assertTrue(GnosisProtocol.otherExitAnswered(data(new), 2000))
    }
}
