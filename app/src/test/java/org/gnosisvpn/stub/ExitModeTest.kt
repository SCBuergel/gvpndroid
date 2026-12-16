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
}
