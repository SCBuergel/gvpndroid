package org.gnosisvpn.stub

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phone, 2026-12-04: 17 s into a connect to GVPN-LT-1 the app said "The tunnel doesn't answer
 * yet. Retrying." while the payment was still being sent. Under strict prepay the exit answers
 * the gateway ping only once it has seen the deposit (here 80 s later), so that is no issue.
 */
class R9_1UnansweredPingWhilePayingTest {
    private fun status(conn: String) = JSONObject("""{"connection":$conn}""")
    private fun conn(step: String, attempts: Int) = status(
        """{"type":"connecting","destination":"x","since":1,"phase":{"type":"verify_ping"},"step":$step,""" +
            """"issue":{"kind":{"type":"tunnel_unverified"},"attempts":$attempts,"message":"no reply from 10.128.0.1 through the tunnel"},"pix":null}""",
    )

    @Test fun notShownWhilePaying() {
        for (pay in listOf("requested", "sent")) for (n in 1..6) {
            val s = GnosisProtocol.session(conn("""{"type":"paying","payment":{"type":"$pay"}}""", n))!!
            assertNull("paying ($pay), attempt $n", s.issue)
        }
    }

    @Test fun shownWhileCheckingOnlyAfterSeveralPings() {
        for (n in 1 until GnosisProtocol.UNVERIFIED_SHOWN_AT) assertNull(GnosisProtocol.session(conn("""{"type":"verifying"}""", n))!!.issue)
        val n = GnosisProtocol.UNVERIFIED_SHOWN_AT
        assertEquals("The tunnel doesn’t answer yet. Retrying (attempt $n).", GnosisProtocol.session(conn("""{"type":"verifying"}""", n))!!.issue)
    }

    @Test fun otherIssuesStillShowWhilePaying() {
        val o = JSONObject("""{"kind":{"type":"payment_failed"},"attempts":1}""")
        assertEquals("The payment didn’t go through. Retrying.", GnosisProtocol.connectIssue(o, "paying"))
    }
}
