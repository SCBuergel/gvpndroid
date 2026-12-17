package org.gnosisvpn.stub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal

class TopUpsTest {
    private fun run(vararg readings: Pair<String, String?>): List<String> {
        val t = TopUps(); var now = 0L
        return readings.toList().plus(List(5) { readings.last() }).mapNotNull { (safe, ch) -> t.reading(now, BigDecimal(safe), ch?.let(::BigDecimal)).also { now += 20_000 } }.map { it.stripTrailingZeros().toPlainString() }
    }

    /** The owner's phone: two channels of 15 closed, the Safe went from 112.2 to 142.2. */
    @Test fun closedChannelsAreNoPayment() {
        assertEquals(emptyList<String>(), run("112.2" to "195", "142.2" to "165"))
        assertEquals("the channels are read a moment later", emptyList<String>(), run("112.2" to "195", "142.2" to "195", "142.2" to "165"))
        assertEquals("or a moment earlier", emptyList<String>(), run("112.2" to "195", "112.2" to "165", "142.2" to "165"))
        assertEquals("one after the other", emptyList<String>(), run("112.2" to "195", "127.2" to "180", "142.2" to "165"))
    }

    @Test fun aPaymentIsOneAndIsSaidOnce() {
        assertEquals(listOf("30"), run("112.2" to "165", "142.2" to "165"))
        assertEquals("from an empty wallet", listOf("240"), run("0" to "0", "240" to "0"))
        assertEquals("right after the app spent some", listOf("27"), run("5" to "30", "0" to "30", "27" to "30"))
        assertEquals("with a channel closing at the same time", listOf("50"), run("100" to "30", "150" to "30", "165" to "15"))
    }

    @Test fun spendingAndLateListsAreNoPayment() {
        assertEquals(emptyList<String>(), run("100" to "30", "85" to "45", "64.65" to "45"))
        assertEquals("the channel list loads late", emptyList<String>(), run("100" to null, "100" to "165"))
        assertNull(TopUps().reading(0, BigDecimal.TEN, null))
    }
}
