package org.gnosisvpn.stub

import org.gnosisvpn.stub.CoreStart.Next
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CoreStartTest {
    @Test fun aNodeThatNeverLetsGoGetsANewProcess() {
        assertEquals(Next.RETRY, CoreStart.next(CoreStart.NODE_STOPPING, 0))
        assertEquals(Next.RETRY, CoreStart.next(CoreStart.NODE_STOPPING, 29_000))
        assertEquals(Next.NEW_PROCESS, CoreStart.next(CoreStart.NODE_STOPPING, 30_000))
    }

    @Test fun everythingElseIsAsBefore() {
        assertEquals(Next.RETRY, CoreStart.next(CoreStart.RUNNING, 19_000))
        assertEquals(Next.FAIL, CoreStart.next(CoreStart.RUNNING, 20_000))
        assertEquals(Next.FAIL, CoreStart.next("config: bad", 0))
    }

    @Test fun theTextsAreTheNativeOnes() {
        val rust = File("../rust/gnosis_vpn-android/src/lib.rs").readText()
        assertTrue(rust.contains("\"${CoreStart.RUNNING}\"")); assertTrue(rust.contains("\"${CoreStart.NODE_STOPPING}\""))
    }
}
