package org.gnosisvpn.stub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExitModeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir get() = tmp.root
    private fun config(text: String) = File(ExitMode.home(dir).apply { mkdirs() }, "exit.properties").apply { writeText(text) }
    private fun status(text: String) = File(ExitMode.home(dir).apply { mkdirs() }, "status.json").apply { writeText(text) }

    @Test fun offWithoutAConfigurationOrWithoutEnabledTrue() {
        assertFalse(ExitMode.isOn(dir)); assertFalse(ExitMode.configured(dir))
        config("safe=0x1\n"); assertFalse(ExitMode.isOn(dir)); assertTrue(ExitMode.configured(dir))
        config("enabled=1\n"); assertFalse(ExitMode.isOn(dir))
        config("enabled = true\n"); assertTrue(ExitMode.isOn(dir))
    }

    @Test fun switchingKeepsTheRestOfTheFile() {
        val f = config("# mine\nenabled=true\nsafe=0x1\nslots=2\n")
        ExitMode.set(dir, false)
        assertFalse(ExitMode.isOn(dir))
        assertEquals(listOf("enabled=false", "# mine", "safe=0x1", "slots=2"), f.readLines())
        ExitMode.set(dir, true)
        assertTrue(ExitMode.isOn(dir))
        assertEquals(4, f.readLines().size)
    }

    @Test fun readsWhatTheExitWrites() {
        val f = status("""{"state":"running","uptime_s":61,"node":{"up":true,"address":"0xE6","balances":{"safeHopr":"121.763874064597218791 wxHOPR"},"peers":31},"slots":2,"registered":1,"connected":1,"flows":3,"bytes_from_clients":10,"bytes_to_clients":32}""")
        assertEquals(ExitMode.Status("running", null, 61, "0xE6", "121.76 wxHOPR", 31, 1, 2, 42), ExitMode.status(dir))
        // its process is gone: nothing new was written
        assertEquals("starting", ExitMode.status(dir, f.lastModified() + 21_000).state)
    }

    @Test fun aFailureIsSaidAndHalfAFileIsNot() {
        status("""{"state":"failed","error":"no node identity"}""")
        assertEquals(ExitMode.Status("failed", "no node identity"), ExitMode.status(dir))
        status("""{"state":"runn"""); assertEquals("starting", ExitMode.status(dir).state)
        status("""{"state":"starting","node":{"up":false,"address":null,"balances":null,"peers":null}}"""); assertEquals(ExitMode.Status("starting"), ExitMode.status(dir))
    }

    /** Owner rule (2026-12-16): the log says that the exit runs, and nothing of who uses it, how much or for what. */
    @Test fun theLogSaysNothingAboutTheExitsUsers() {
        val s = ExitMode.Status("running", null, 3600, "0xE6", "59.41 wxHOPR", 176, connected = 2, slots = 3, bytes = 123_456_789)
        assertEquals("exit mode: running, 176 nodes in reach, balance 59.41 wxHOPR", ExitMode.logLine(s))
        assertEquals(ExitMode.logLine(s), ExitMode.logLine(s.copy(connected = 0, bytes = 0)))
        assertEquals("exit mode: failed: no node identity yet", ExitMode.logLine(ExitMode.Status("failed", "no node identity yet")))
    }

    /** ... in the sources too: the exit's process has no log relay, and the native code's log filter is closed for what sees clients. */
    @Test fun theExitsProcessHasNoWayToReportItsUsers() {
        val app = File("src/main/java/org/gnosisvpn/stub/App.kt").readText()
        assertTrue(app.indexOf("if (inExitProcess())") < app.indexOf("DebugLogRelay.start(this)"))
        val service = File("src/main/java/org/gnosisvpn/stub/ExitService.kt").readText()
        assertFalse(service.contains("LogBuffer") || service.contains("DebugLogRelay"))
        val filter = File("../rust/gnosis_vpn-exit-node/src/android.rs").readText().substringAfter("const FILTER").substringBefore(";")
        // an allow list of modules that never see a client; adding one needs a look at all it logs
        val allowed = filter.substringAfter('"').substringBefore('"').split(',')
        assertEquals("off", allowed.first())
        assertEquals(setOf("hoprd", "gvpnexit", "hopr_strategy::channel_lifecycle", "hopr_chain_connector", "blokli_client"), allowed.drop(1).map { it.substringBefore('=') }.toSet())
    }

    /** The exit uses the VPN's own node: every start of the core passes the gate, and waits for the exit's process to be gone. */
    @Test fun theCoreNeverStartsBesideTheExit() {
        val tunnel = File("src/main/java/org/gnosisvpn/stub/GnosisTunnel.kt").readText()
        val start = tunnel.substringAfter("private fun startCoreOnce(").substringBefore("\n    }\n")
        val gate = start.indexOf("if (ExitMode.isOn(dir)) error("); val wait = start.indexOf("exitProcessRuns()"); val go = start.indexOf("GnosisNative.startCore(")
        assertTrue("$gate $wait $go", gate in 0 until wait && wait < go)
        assertEquals("one place starts the core", 1, Regex("""GnosisNative\.startCore\(""").findAll(tunnel).count())
        val service = File("src/main/java/org/gnosisvpn/stub/TunnelService.kt").readText()
        assertTrue(service.contains("val owns = !exitMode && runTunnelCommand("))
    }

    /** status.json as rust/gnosis_vpn-exit-node writes it (ledger.rs, status.rs). */
    private val books = """{"state":"running","uptime_s":61,"open":true,"node":{"up":true,"address":"0xE6","balances":{"safeHopr":"163.12 wxHOPR","native":"0.0098 xDai"},"peers":31},
        "slots":5,"connected":1,"bytes_from_clients":10,"bytes_to_clients":32,"bps_from_clients":100000,"bps_to_clients":9500000,
        "money":{"read":true,"safe":163.12,"in_channels":52.5,"closing":15.0,"waiting":5.94,"since":1797461000,"earned":5.88,"relay_paid":0.75,"earned_24h":5.88,"relay_paid_24h":0.75,
        "channels":[{"peer":"0x00000000000000000000000000000000000000aa","balance":7.5,"closing":false},{"peer":"0x00000000000000000000000000000000000000bb","balance":15.0,"closing":true}],
        "entries":[{"t":1797461600,"kind":"earned","amount":5.88},{"t":1797461500,"kind":"relay_paid","amount":0.75,"peer":"0x00000000000000000000000000000000000000aa"}]}}"""

    @Test fun readsTheOperatorsBooks() {
        val s = ExitMode.parse(books); val m = s.money!!
        assertEquals(listOf(163.12, 52.5, 15.0, 5.94, 5.88, 0.75), listOf(m.safe, m.inChannels, m.closing, m.waiting, m.earned, m.relayPaid))
        assertEquals(230.62, m.total, 1e-9); assertEquals(0.0098, s.gas!!, 1e-9)
        assertEquals(9_500_000L to 100_000L, s.downBps to s.upBps)
        assertEquals(listOf(false, true), m.channels.map { it.closing })
        assertEquals(ExitMode.Entry(1797461600, "earned", 5.88, null), m.entries[0])
        assertEquals("0x00000000000000000000000000000000000000aa", m.entries[1].peer)
        assertEquals(null, ExitMode.parse("""{"state":"starting"}""").money)
        val early = ExitMode.parse("""{"state":"starting","money":{"read":false,"safe":null,"in_channels":0.0,"closing":0.0,"earned":5.88}}""").money!!
        assertEquals("no balance is shown before one was read", false to 5.88, early.read to early.earned)
    }

    @Test fun theBooksStayOnThePhone() = assertEquals("exit mode: running, 31 nodes in reach, balance 163.12 wxHOPR", ExitMode.logLine(ExitMode.parse(books)))

    @Test fun networkUseCountsFromTheSwitchAndSurvivesAReboot() {
        config("enabled=true\n")
        assertEquals(0L, ExitMode.networkUse(dir, 5_000)); assertEquals(2_000L, ExitMode.networkUse(dir, 7_000))
        assertEquals("the phone restarted, its counter began anew", 0L, ExitMode.networkUse(dir, 100)); assertEquals(50L, ExitMode.networkUse(dir, 150))
        assertEquals("not supported", null, ExitMode.networkUse(dir, -1))
        ExitMode.set(dir, true); assertEquals("switched on again", 0L, ExitMode.networkUse(dir, 900))
    }
}
