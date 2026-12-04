package org.gnosisvpn.stub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone on 2026-12-03 (finding R8-3): the process ended around the disconnect and its last
 * minutes of log never arrived, with no hint why. The next start logs Android's recorded reason.
 */
class R8_3ExitReasonsTest {
    private fun exit(at: Long, reason: Int, importance: Int = 400, status: Int = 0, desc: String? = null) =
        ExitReasons.Exit(at, reason, status, importance, desc, pssKb = 512_000, rssKb = 700_000)

    @Test fun eachExitIsReportedOnceOldestFirst() {
        val exits = listOf(exit(300, 10), exit(200, 3), exit(100, 16))   // as Android lists them, newest first
        assertEquals(listOf(200L, 300L), ExitReasons.unseen(exits, 100).map { it.timestamp })
        assertTrue(ExitReasons.unseen(exits, 300).isEmpty())
    }

    @Test fun theLineSaysWhyAndHowVisible() {
        assertEquals("previous process ended T: low memory, while cached, memory 500 MB pss / 683 MB rss",
            ExitReasons.describe(exit(1, 3)) { "T" })
        assertEquals("previous process ended T: crash (native) (signal 6), while foreground service, memory 500 MB pss / 683 MB rss, \"crash\"",
            ExitReasons.describe(exit(1, 5, 125, 6, "crash")) { "T" })
        assertTrue(ExitReasons.describe(exit(1, 10, 100)) { "T" }.contains("stopped by the user"))
    }

    @Test fun aRustPanicShowsInTheHints() {
        val tomb = byteArrayOf(8, 1) + "Abort message: 'panicked at gnosis_vpn-lib/src/core/mod.rs:42: boom'".toByteArray() +
            byteArrayOf(0, 2) + "SIGABRT".toByteArray() + byteArrayOf(0) + "unrelated text here".toByteArray()
        val hints = ExitReasons.nativeHints(tomb)
        assertEquals(1, hints.size)
        assertTrue(hints[0].contains("panicked at gnosis_vpn-lib"))
    }
}
