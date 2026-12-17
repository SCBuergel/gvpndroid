package org.gnosisvpn.stub.ui

import org.gnosisvpn.stub.ExitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZonedDateTime

class ExitScreenTest {
    @Test fun timesAreForPeople() {
        val now = ZonedDateTime.parse("2026-12-17T00:30:00Z[Europe/London]")
        fun at(s: String) = whenText(ZonedDateTime.parse(s).toEpochSecond(), now)
        assertEquals("Today 00:12", at("2026-12-17T00:12:00Z"))
        assertEquals("Yesterday 23:52", at("2026-12-16T23:52:10Z"))
        assertEquals("12 Dec 14:05", at("2026-12-12T14:05:00Z"))
    }

    @Test fun smallAmountsAreNotZero() {
        assertEquals(listOf("0.00", "0.0075", "5.88", "1,230.50"), listOf(0.0, 0.0075, 5.8828, 1230.5).map(::wx))
    }

    @Test fun nothingHasNoSign() = assertEquals(listOf("0.00", "0.00", "+5.88", "−0.75"), listOf(0.0, -0.0, 5.8828, -0.75).map(::signed))

    /** Every kind the ledger writes has its own words; only money from or to others has a sign. */
    @Test fun everyKindIsDescribed() {
        val rust = File("../rust/gnosis_vpn-exit-node/src/ledger.rs").readText().substringAfter("pub enum Kind {").substringBefore("\n}")
        val kinds = Regex("""^    ([A-Z]\w+),""", RegexOption.MULTILINE).findAll(rust).map { it.groupValues[1].replace(Regex("(?<=.)([A-Z])"), "_$1").lowercase() }.toList()
        assertEquals(9, kinds.size)
        for (k in kinds) assertTrue(k, describe(ExitMode.Entry(0, k, 1.0, null)).first != k)
        assertEquals(mapOf("earned" to "+", "received" to "+", "relay_paid" to "−", "sent" to "−"), kinds.associateWith { describe(ExitMode.Entry(0, it, 1.0, null)).third }.filterValues { it.isNotEmpty() })
    }
}
