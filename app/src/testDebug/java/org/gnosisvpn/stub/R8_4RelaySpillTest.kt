package org.gnosisvpn.stub

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * DEBUG ONLY (log relay). The phone on 2026-12-03 (finding R8-4): the process ended about 5 minutes
 * after the relay's last send and those lines were lost. Unsent lines are kept in a spill file and
 * the next process sends them first.
 */
class R8_4RelaySpillTest {
    @Test fun spillKeepsEveryLineExactly() {
        val lines = listOf("00:41:40  plain", "with \\ backslash", "two\nlines", "cr\r here", "", "trailing \\n literal")
        assertEquals(lines, DebugLogRelayCore.decodeSpill(DebugLogRelayCore.encodeSpill(lines)))
        assertEquals(emptyList<String>(), DebugLogRelayCore.decodeSpill(DebugLogRelayCore.encodeSpill(emptyList())))
    }

    @Test fun restoredLinesGoOutFirstUnderAMarker() {
        val q = DebugLogRelayCore.Queue(maxPending = 10)
        q.take(listOf("new 1", "new 2"), 2, 0)
        q.restore(listOf("old 1", "old 2"))
        assertEquals(listOf(DebugLogRelayCore.PREVIOUS, "old 1", "old 2", "new 1", "new 2"), q.pending.toList())
        val sent = mutableListOf<ByteArray>()
        q.flush("h", DebugLogRelayCore.Budget(), force = true) { plain, _, _ -> sent += plain; 200 }
        val text = String(java.util.zip.GZIPInputStream(sent.single().inputStream()).readBytes())
        assertEquals(listOf("h", DebugLogRelayCore.PREVIOUS, "old 1", "old 2", "new 1", "new 2"), text.lines().filter { it.isNotEmpty() })
    }

    @Test fun aFullQueueDropsTheOldestAndCountsThem() {
        val q = DebugLogRelayCore.Queue(maxPending = 3)
        q.take(listOf("a", "b"), 2, 0)
        q.restore(listOf("x", "y"))
        assertEquals(listOf("y", "a", "b"), q.pending.toList())
        assertEquals(2L, q.dropped)
    }
}
