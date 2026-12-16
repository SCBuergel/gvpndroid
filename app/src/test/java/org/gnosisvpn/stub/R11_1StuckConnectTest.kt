package org.gnosisvpn.stub

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R11-1: the core leaves a connect waiting after a full exit got a free slot; the app sends it again. */
class R11_1StuckConnectTest {
    private fun status(health: String, step: String = "checking_exit", type: String = "connecting", issue: String = "null", id: String = "x") = JSONObject(
        """{"run_mode":{"type":"running"},"connection":{"type":"$type","destination":"x","since":1,"phase":{"type":"init"},"step":{"type":"$step"},"issue":$issue,"pix":null},
           "destinations":[{"destination":{"id":"$id"},"route_health":{"state":{"type":"$health"}}}]}""")

    @Test fun onlyAReadyExitThatIsStillBeingCheckedIsStuck() {
        assertTrue(GnosisProtocol.waitsOnReadyExit(status("ready")))
        assertFalse("a reconnect resumes its paid session; a connect would drop it", GnosisProtocol.waitsOnReadyExit(status("ready", type = "reconnecting")))
        assertFalse("full: rightly waiting", GnosisProtocol.waitsOnReadyExit(status("full")))
        assertFalse(GnosisProtocol.waitsOnReadyExit(status("probing")))
        assertFalse("past the check", GnosisProtocol.waitsOnReadyExit(status("ready", step = "securing")))
        assertFalse("another exit is ready", GnosisProtocol.waitsOnReadyExit(status("ready", id = "y")))
        assertFalse("the core says what it waits for and retries by itself",
            GnosisProtocol.waitsOnReadyExit(status("ready", issue = """{"kind":{"type":"payment_failed"},"message":"x","attempts":2}""")))
        assertFalse(GnosisProtocol.waitsOnReadyExit(JSONObject("""{"connection":{"type":"disconnected"},"destinations":[]}""")))
    }

    @Test fun firesOnceTheWaitLastedAndAgainOnlyAfterAnotherWait() {
        val s = StuckConnect()
        assertFalse(s.check(true, 1_000))
        assertFalse(s.check(true, 20_999))
        assertTrue(s.check(true, 21_000))
        assertFalse(s.check(true, 23_000))
        assertTrue(s.check(true, 41_000))
    }

    @Test fun anyProgressStartsOver() {
        val s = StuckConnect()
        s.check(true, 0)
        s.check(false, 19_000)
        assertFalse(s.check(true, 21_000))
        assertTrue(s.check(true, 41_000))
    }
}
