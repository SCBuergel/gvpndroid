package org.gnosisvpn.stub

import org.gnosisvpn.stub.ui.shareText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateExitTest {
    @get:Rule val tmp = TemporaryFolder()
    private val address = "0x00000000000000000000000000000000DeaDBeef"
    private val base = "version = 7\n\n[pix_strategy]\nprice_per_byte = \"1 wei wxHOPR\"\n"

    @Test fun findsTheAddressInWhatPeopleSend() {
        assertEquals(address.lowercase(), PrivateExit.parse(" $address\n"))
        assertEquals("what Share sends can be pasted whole", address.lowercase(), PrivateExit.parse(shareText(address)))
        for (bad in listOf("", "0x12", address.dropLast(1), address + "0", "$address 0x${"1".repeat(40)}", "00000000000000000000000000000000DeaDBeef")) assertNull(bad, PrivateExit.parse(bad))
    }

    @Test fun pinsItAsAnOrdinaryOneHopDestinationAndRemovesIt() {
        val dir = tmp.root
        assertEquals(base, PrivateExit.apply(base, dir))
        PrivateExit.set(dir, address)
        val on = PrivateExit.apply(base, dir)
        assertTrue(on, on.contains("[destinations.private]\naddress = \"${address.lowercase()}\"\npath = { hops = 1 }\n"))
        assertEquals("idempotent", on, PrivateExit.apply(on, dir))
        assertEquals("the lab block's handling leaves it alone", on, LabExits.apply(on, false))
        PrivateExit.set(dir, null)
        assertEquals(base.trimEnd(), PrivateExit.apply(on, dir).trimEnd())
    }
}
