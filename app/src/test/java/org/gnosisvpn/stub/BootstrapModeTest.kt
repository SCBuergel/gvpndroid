package org.gnosisvpn.stub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Properties

/** Bootstrap mode's settings, against the packaged config (gnosisvpn 1.4.2 and 1.5.0 have a [bootstrap] section). */
class BootstrapModeTest {
    private val toml = """
        version = 7
        [bootstrap]
        relayers = [
          "0x2598c0773e3fa07437de329737d3e1a18f272e8f", # relayer-node-amsterdam-01
        ]

        [bootstrap.exits.Amsterdam-Datacenter]
        address = "0xc9a0ab0f96608b4da489321003070fda0d45f4ac" # exit-node-amsterdam-01

        [bootstrap.exits.Iowa-Datacenter]
        address = "0xd61cb773673dcfe622872f1c7d9965639d6f8f45" # exit-node-iowa-01
    """.trimIndent()

    private fun props(vararg kv: Pair<String, String>) = Properties().apply { kv.forEach { (k, v) -> setProperty(k, v) } }

    @Test fun readsTheBootstrapExits() {
        assertTrue(BootstrapMode.available(toml))
        assertEquals(listOf("0xc9a0ab0f96608b4da489321003070fda0d45f4ac", "0xd61cb773673dcfe622872f1c7d9965639d6f8f45"), BootstrapMode.exitAddresses(toml))
        assertFalse(BootstrapMode.available("version = 7\n[pix_strategy]\n"))
    }

    @Test fun eachModeKeepsItsOwnExit() {
        val p = props("destination" to "0xnormal", "network" to "n")
        assertEquals(BootstrapMode.NORMAL, BootstrapMode.of(p))
        BootstrapMode.switch(p, toml, on = true, defaultNormal = "0xdefault")!!
        assertEquals(BootstrapMode.BOOTSTRAP, BootstrapMode.of(p))
        assertEquals("0xc9a0ab0f96608b4da489321003070fda0d45f4ac", p.getProperty("destination"))
        p.setProperty("destination", "0xd61cb773673dcfe622872f1c7d9965639d6f8f45")
        BootstrapMode.switch(p, toml, on = false, defaultNormal = "0xdefault")!!
        assertEquals(BootstrapMode.NORMAL, BootstrapMode.of(p))
        assertEquals("0xnormal", p.getProperty("destination"))
        BootstrapMode.switch(p, toml, on = true, defaultNormal = "0xdefault")!!
        assertEquals("0xd61cb773673dcfe622872f1c7d9965639d6f8f45", p.getProperty("destination"))
        assertEquals("n", p.getProperty("network"))
    }

    @Test fun noBootstrapWithoutBootstrapExits() {
        val p = props("destination" to "0xnormal")
        assertNull(BootstrapMode.switch(p, "version = 7\n", on = true, defaultNormal = null))
        assertEquals(BootstrapMode.NORMAL, BootstrapMode.of(p))
        assertEquals(BootstrapMode.NORMAL, BootstrapMode.of(props(BootstrapMode.KEY to "weird")))
    }

    /** The bundled config, when present (scripts/gnosis-assets.sh; assets are gitignored). */
    @Test fun theBundledConfigHasBootstrapExitsWhenPresent() {
        val f = File("src/main/assets/gnosis/config.toml").takeIf { it.isFile } ?: return
        val text = f.readText()
        if (BootstrapMode.available(text)) assertTrue(BootstrapMode.exitAddresses(text).isNotEmpty())
    }
}
