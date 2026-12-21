package org.gnosisvpn.stub

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal

/**
 * What the UI shows comes from these parsers: exit health, the session with its data chunks, the
 * wallet and start-up steps. Samples follow client 9c5464d's IPC v11 types
 * (gnosis_vpn-ipc protocol.rs); the running status is a real reply from tests/protocol.json.
 */
class GnosisLiveDataTest {
    private val fixture = JSONObject(File("../rust/gnosis_vpn-android/tests/protocol.json").readText())

    @Test fun newCommandsAreInTheContract() {
        val c = fixture.getJSONObject("commands")
        assertEquals(c.getString("balance"), GnosisProtocol.BALANCE)
        assertEquals(c.getString("nerd_stats"), GnosisProtocol.NERD_STATS)
        assertEquals(c.getString("probing_boost"), GnosisProtocol.PROBING_BOOST)
    }

    @Test fun exitHealthFromARealStatus() {
        val data = GnosisProtocol.statusData(fixture.getJSONObject("status_running").toString())!!
        val d = GnosisProtocol.destinations(data).first { it.name == "GVPN-GER-1" }
        val h = d.health!!
        assertEquals("DE", h.countryCode)
        assertTrue(h.reachable)
        assertEquals("the core's score, 92 of 100", 0.92, h.quality!!, 1e-9)
        val uk = GnosisProtocol.destinations(data).first { it.name == "Bonnie Prince Charlie" }.health!!
        assertEquals(0.69, uk.quality!!, 1e-9)
        assertNull("not checked yet", h.pingMs)
        assertEquals(660160512L, GnosisProtocol.chunkBytes(data))
        assertNull("running: no start-up progress", GnosisProtocol.startup(data))
        assertNull(GnosisProtocol.session(data))
    }

    @Test fun quickCheckGivesLatencyAndLoad() {
        val rh = JSONObject("""{"state":{"type":"routable"},"last_error":null,"walked_at":null,"quality":null,"quick_probing_since":null,
            "quick_probe":{"type":"checked","checked_at":1794944505491,"versions":{"api":[]},"api_version":"v1",
              "load":{"slots":{"total":10,"available":4,"connected":6},"load_avg":{"one":1.0,"five":1.0,"fifteen":1.0,"nproc":4}},
              "status_rtt":412}}""")
        val h = GnosisProtocol.health(rh, "GB")
        assertEquals(412, h.pingMs); assertEquals(10, h.slotsTotal); assertEquals(4, h.slotsFree)
        assertEquals(0.25, h.load!!, 1e-9); assertEquals(1794944505491L, h.checkedAtMs)
        assertFalse(h.checking)
        // IPC v11: a re-check keeps the result it refreshes and is told by quick_probing_since
        val again = GnosisProtocol.health(JSONObject(rh.toString()).put("quick_probing_since", 1794944600000L), "GB")
        assertTrue(again.checking); assertEquals(412, again.pingMs)
        val down = GnosisProtocol.health(JSONObject("""{"state":{"type":"not_allowed"},"last_error":"denied","walked_at":null,"quality":null,"quick_probing_since":null,"quick_probe":null}"""), null)
        assertFalse(down.reachable); assertTrue(down.unrecoverable); assertEquals("denied", down.problem)
    }

    private fun status(conn: String) = JSONObject("""{"run_mode":{"type":"running"},"destinations":[],"connection":$conn,"pix_chunk_bytes":660160512}""")

    @Test fun sessionWhileConnecting() {
        val s = GnosisProtocol.session(status("""{"type":"connecting","destination":"gvpn-ger-1-j9os","since":1794944505000,"phase":{"type":"register_wg"},"pix":null}"""))!!
        assertEquals("gvpn-ger-1-j9os", s.exitId)
        assertEquals(1, s.step); assertEquals("Securing the connection", s.stepName); assertNull(s.issue)
        assertFalse(s.reconnecting)
    }

    @Test fun sessionConnectedWithData() {
        val s = GnosisProtocol.session(status("""{"type":"connected","destination":"gvpn-ger-1-j9os","since":1794944505000,"tunnel_ping_rtt":380,"stall":null,
            "pix":{"phase":{"type":"funded"},"chunk_bytes":660160512,"bytes_bought":1320321024,"bytes_left":620321024}}"""))!!
        assertNull(s.emptyInSec); assertNull(s.bytesSpent); assertNull(s.cost)
        // IPC v9: the counters are in nerd_stats.
        val c = GnosisProtocol.withCounters(s, fixture.getJSONObject("nerd_stats_connected").toString())
        assertEquals(380, s.pingMs)
        assertEquals(620321024L, s.bytesLeft); assertEquals(1320321024L, s.bytesBought)
        assertEquals(1800L, c.emptyInSec); assertEquals(700000000L, c.bytesSpent); assertEquals(Tunnel.Payment.FUNDED, c.payment)
        assertEquals(0, BigDecimal("11.882889216").compareTo(c.cost))
        assertEquals(s.copy(bytesSpent = c.bytesSpent, cost = c.cost, emptyInSec = c.emptyInSec), c)
        assertEquals("no counters yet", s, GnosisProtocol.withCounters(s, """{"type":"nerd_stats","data":{"type":"no_info"}}"""))
        assertEquals("an error reply", s, GnosisProtocol.withCounters(s, """{"error":"core is not running","transient":true}"""))
        assertEquals(s.steps - 1, s.step)
        assertFalse(s.stalled)
    }

    @Test fun stalledWaitingForPayment() {
        val s = GnosisProtocol.session(status("""{"type":"connected","destination":"x","since":1,"tunnel_ping_rtt":null,
            "stall":{"since":2,"failed_pings":3,"reconnect_at":5,"awaiting_payment_since":3},
            "pix":{"phase":{"type":"payment_failed"},"chunk_bytes":10,"bytes_bought":10,"bytes_left":null}}"""))!!
        assertTrue(s.stalled); assertTrue(s.awaitingPayment); assertEquals(Tunnel.Payment.FAILED, s.payment)
        assertNull(s.bytesLeft)
        val r = GnosisProtocol.session(status("""{"type":"reconnecting","destination":"x","since":1,"phase":null}"""))!!
        assertTrue(r.reconnecting); assertNull(r.step)
    }

    @Test fun startupSteps() {
        val w = GnosisProtocol.startup(JSONObject("""{"run_mode":{"type":"warmup","stage":{"type":"connecting_blockchain"},"issue":null}}"""))!!
        assertEquals("Connecting to Gnosis Chain", w.name); assertNull(w.error)
        val stuck = GnosisProtocol.startup(JSONObject("""{"run_mode":{"type":"warmup","stage":{"type":"connecting_blockchain"},
            "issue":{"kind":{"type":"unreachable"},"message":"dns error: failed to lookup address","since":1794944505000}}}"""))!!
        assertEquals("Can’t reach Gnosis Chain. Check your internet connection; retrying.", stuck.error)
        assertEquals("Start-up problem: boom. Retrying.", GnosisProtocol.issue(JSONObject("""{"kind":{"type":"other"},"message":"boom","since":1}""")))
        val later = GnosisProtocol.startup(JSONObject("""{"run_mode":{"type":"warmup","stage":{"type":"announcing_node"},"issue":null}}"""))!!
        assertTrue(later.step > w.step)
        assertNull(GnosisProtocol.startup(JSONObject("""{"run_mode":{"type":"preparing_safe"}}""")))
        assertEquals("Your node stopped", GnosisProtocol.failure(JSONObject("""{"run_mode":{"type":"running","hopr_status":{"type":"failed"}}}""")))
        assertNull(GnosisProtocol.failure(fixture.getJSONObject("status_running").getJSONObject("data")))
    }

    @Test fun walletFromABalanceReply() {
        val reply = """{"type":"balance","data":{"type":"available","node":"4000000000000000","safe":"120500000000000000000","channels_out":[],
            "info":{"node_address":"0xf9f8a1C7aDBb89460F0249A9DC5A9327068EF072","node_peer_id":"12D3","safe_address":"0x01"},
            "capacity_allocations":null,"ideal_balance":null,"pix_pool":null,
            "funding_status":{"traffic":{"type":"low"},"gas":{"type":"good"},"wxhopr_deficit":"20000000000000000000","xdai_deficit":null,"refill_shortfall":null}}}"""
        val w = GnosisProtocol.wallet(reply)!!
        assertEquals(0, BigDecimal("120.5").compareTo(w.traffic)); assertEquals(0, BigDecimal("0.004").compareTo(w.gas))
        assertEquals(Tunnel.Level.LOW, w.trafficLevel); assertEquals(Tunnel.Level.GOOD, w.gasLevel)
        assertEquals(0, BigDecimal(20).compareTo(w.trafficDeficit)); assertNull(w.gasDeficit)
        assertEquals("0xf9f8a1C7aDBb89460F0249A9DC5A9327068EF072", w.address)
        assertNull(GnosisProtocol.wallet("""{"type":"balance","data":{"type":"unavailable","reason":"not running"}}"""))
    }

    @Test fun dataPriceFromTheBundledConfig() {
        val price = GnosisProtocol.pricePerByte(File("src/main/assets/gnosis/config.toml").takeIf { it.exists() }?.readText()
            ?: """price_per_byte = "9 000 000 000 wei wxHOPR"""")!!
        assertEquals(0, BigDecimal("0.000000009").compareTo(price))
        assertNull(GnosisProtocol.pricePerByte("version = 7"))
    }

    @Test fun trafficCounters() {
        val r = GnosisProtocol.rxTx("""{"type":"nerd_stats","data":{"type":"connected","conn":{"wg_stats":{"current":{"at":1,"tx_bytes":500,"rx_bytes":9000,"rtt_ms":null,"estimated_loss":0.0},"history":[]}}}}""")
        assertEquals(9000L to 500L, r)
        assertEquals(9000L to 500L, GnosisProtocol.rxTx(fixture.getJSONObject("nerd_stats_connected").toString()))
        assertNull(GnosisProtocol.rxTx("""{"type":"nerd_stats","data":{"type":"no_info"}}"""))
    }

    @Test fun whyAnExitCannotBeReached() {
        assertEquals("There is no route to this exit right now. Last error: no path found",
            GnosisProtocol.whyNot(JSONObject("""{"state":{"type":"no_route"},"walked_at":1,"quality":null,"quick_probing_since":null,"last_error":"no path found","quick_probe":null}""")))
        assertEquals("The exit did not answer its check: handshake timeout.",
            GnosisProtocol.whyNot(JSONObject("""{"state":{"type":"check_failed","error":"handshake timeout"},"walked_at":null,"quality":null,"quick_probing_since":null,"last_error":null}""")))
        // a connect reply carries only the state
        assertEquals("This exit runs a version this app cannot talk to.",
            GnosisProtocol.whyNot(JSONObject("""{"type":"incompatible","offered":[]}""")))
        // IPC v5: no route search yet (walked_at null) is told apart from no route found
        val h = GnosisProtocol.health(JSONObject("""{"state":{"type":"no_route"},"walked_at":null,"quality":null,"quick_probing_since":null,"last_error":null,"quick_probe":null}"""), null)
        assertEquals("The app is still looking for a route to this exit.", h.why)
        assertNull("no score without a route", h.quality)
        assertNull(GnosisProtocol.health(JSONObject("""{"state":{"type":"routable"},"last_error":null,"walked_at":null,"quality":null,"quick_probing_since":null,"quick_probe":null}"""), null).why)
    }

    /** IPC v10, v11: every phase past no_route has a route, so the exit can be picked; only two can never be used. */
    @Test fun routeHealthPhases() {
        fun h(state: String) = GnosisProtocol.health(JSONObject("""{"state":$state,"last_error":null,"walked_at":1,"quality":{"score":50,"confidence":36,"inputs":[]},"quick_probe":null}"""), null)
        for (t in listOf("routable", "probing", "ready", "full")) assertTrue(t, h("""{"type":"$t"}""").let { it.reachable && !it.unrecoverable })
        assertTrue(h("""{"type":"check_failed","error":"x"}""").reachable)
        for (s in listOf("""{"type":"not_allowed"}""", """{"type":"incompatible","offered":["v2"]}""")) assertTrue(s, h(s).let { !it.reachable && it.unrecoverable })
        assertTrue(h("""{"type":"no_route"}""").let { !it.reachable && !it.unrecoverable })
        assertNull(h("""{"type":"ready"}""").why)
        assertEquals("This exit has no free slot right now.", h("""{"type":"full"}""").why)
    }

    /** The core waits for a slot without reporting an issue; the app says so. */
    @Test fun aConnectToAFullExitSaysItWaits() {
        fun issue(state: String) = GnosisProtocol.session(status("""{"type":"connecting","destination":"x","since":1,"phase":{"type":"init"},"step":{"type":"checking_exit"},"issue":null,"pix":null}""")
            .put("destinations", org.json.JSONArray("""[{"destination":{"id":"x"},"route_health":{"state":{"type":"$state"}}}]""")))!!.issue
        assertEquals("This exit is full. Waiting for a free slot; you can also pick another exit.", issue("full"))
        assertNull(issue("probing"))
    }

    @Test fun connectRefusals() {
        assertNull(GnosisProtocol.connectRefusal("""{"type":"connect","data":{"type":"connecting","destination":{}}}"""))
        assertNull(GnosisProtocol.connectRefusal("""{"type":"connect","data":{"type":"waiting_to_connect","destination":{},"route_health":{"type":"no_route"}}}"""))
        assertEquals("There is no route to this exit right now.",
            GnosisProtocol.connectRefusal("""{"type":"connect","data":{"type":"unable_to_connect","destination":{},"route_health":{"type":"no_route"}}}"""))
        assertEquals("worker offline", GnosisProtocol.connectRefusal("""{"error":"worker offline"}"""))
        // a core that is (re)starting is waited for, not taken as a refusal
        assertNull(GnosisProtocol.connectRefusal("""{"error":"core is not running","transient":true}"""))
        assertEquals("The Gnosis VPN core did not answer.", GnosisProtocol.connectRefusal(null))
    }

    /** IPC v6: the core holds user traffic until the exit answers its pings (verify_ping); only then it carries. */
    @Test fun onlyAdjustToMainAndLaterCountAsConnected() {
        val verifying = GnosisProtocol.session(status("""{"type":"connecting","destination":"x","since":1,"phase":{"type":"verify_ping"},"step":{"type":"verifying"},"issue":null,"pix":null}"""))!!
        assertTrue(verifying.step!! < verifying.steps - 1); assertEquals("Checking the tunnel", verifying.stepName)
        val adjusting = GnosisProtocol.session(status("""{"type":"connecting","destination":"x","since":1,"phase":{"type":"adjust_to_main"},"step":{"type":"verifying"},"issue":null,"pix":null}"""))!!
        assertEquals(adjusting.steps - 1, adjusting.step)
        val early = GnosisProtocol.session(status("""{"type":"connecting","destination":"x","since":1,"phase":{"type":"establish_wg_tunnel"},"pix":null}"""))!!
        assertEquals("Opening the tunnel", early.stepName)
    }

    /** The core's paying step and its typed issue, from the fixture the crate checks against the client's types. */
    @Test fun payingStepAndIssueFromTheFixture() {
        val s = GnosisProtocol.session(fixture.getJSONObject("status_connecting_paying").getJSONObject("data"))!!
        assertEquals(GnosisProtocol.CONNECT_STEPS.indexOfFirst { it.first == "paying" }, s.step)
        assertEquals("Payment sent, waiting for the exit to see it", s.stepName)
        assertEquals("The exit didn’t answer the registration. Retrying (attempt 2).", s.issue)
        assertEquals(Tunnel.Payment.FUNDED, s.payment)
        val requested = GnosisProtocol.session(status("""{"type":"connecting","destination":"x","since":1,"phase":{"type":"awaiting_payment"},"step":{"type":"paying","payment":{"type":"requested"}},"issue":null,"pix":null}"""))!!
        assertEquals("Paying the exit", requested.stepName)
        val broke = GnosisProtocol.connectIssue(JSONObject("""{"kind":{"type":"insufficient_funds"},"attempts":3}"""))
        assertEquals("Not enough funds to pay this exit. Top up your wallet, or pick another exit.", broke)
        assertNull(GnosisProtocol.connectIssue(null))
        val route = GnosisProtocol.connectIssue(JSONObject("""{"kind":{"type":"payment_route_unavailable"},"attempts":1,"message":"x"}"""))
        assertEquals("The exit doesn’t open the route to the payment service. Retrying.", route)
        val peers = GnosisProtocol.connectIssue(JSONObject("""{"kind":{"type":"peers_unavailable"},"attempts":1,"message":"x"}"""))
        assertEquals("Can’t get the list of nodes right now. Retrying.", peers)
        val gone = GnosisProtocol.connectIssue(JSONObject("""{"kind":{"type":"registration_failed","reason":{"type":"not_found"}},"attempts":2,"message":"404"}"""))
        assertEquals("The exit doesn’t know this connection. Retrying (attempt 2).", gone)
        val host = GnosisProtocol.connectIssue(JSONObject("""{"kind":{"type":"internal","reason":{"type":"wire_guard"}},"attempts":1,"message":"x"}"""))
        assertEquals("Something on this phone went wrong setting up the tunnel. Retrying.", host)
    }

    @Test fun theCoreGaveUpOnlyWithoutATarget() {
        // the core dropped the attempt: say why
        assertTrue(GnosisProtocol.coreGaveUp(true, false, "connecting", "disconnected", null))
        assertTrue(GnosisProtocol.coreGaveUp(true, false, "reconnecting", "disconnected", ""))
        // switching exits, probing or waiting for a route: "disconnected" but the core keeps a target
        assertFalse(GnosisProtocol.coreGaveUp(true, false, "connecting", "disconnected", "gvpn-fra-1-xp4e"))
        // a Connect is being sent, the user disconnected, or it was never an attempt
        assertFalse(GnosisProtocol.coreGaveUp(true, true, "connecting", "disconnected", null))
        assertFalse(GnosisProtocol.coreGaveUp(false, false, "connecting", "disconnected", null))
        assertFalse(GnosisProtocol.coreGaveUp(true, false, "disconnected", "disconnected", null))
        assertFalse(GnosisProtocol.coreGaveUp(true, false, "connected", "disconnected", null))
    }
}
