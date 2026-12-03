package org.gnosisvpn.stub

import java.util.Properties

/**
 * Bootstrap mode (client IPC `Mode`): the core uses only the config's `[bootstrap]` exits and keeps
 * channels only to its bootstrap relays, for when the usual exits can't be reached. The app keeps
 * the choice as `mode` in gnosis.properties and passes it to `startCore`; switching restarts the
 * core, as the desktop root restarts its worker. Pure code, unit tested.
 */
object BootstrapMode {
    const val KEY = "mode"
    const val NORMAL = "normal"
    const val BOOTSTRAP = "bootstrap"

    /** The mode the core starts in; anything unknown counts as normal. */
    fun of(props: Properties): String = if (props.getProperty(KEY) == BOOTSTRAP) BOOTSTRAP else NORMAL

    /** Whether [toml] has a bootstrap node set; without one the core refuses the mode. */
    fun available(toml: String) = toml.lineSequence().any { it.trim() == "[bootstrap]" }

    /** The bootstrap exits' addresses, in config order. */
    fun exitAddresses(toml: String): List<String> {
        val out = mutableListOf<String>()
        var inExit = false
        for (raw in toml.lineSequence()) {
            val line = raw.substringBefore('#').trim()
            if (line.startsWith("[")) { inExit = line.startsWith("[bootstrap.exits."); continue }
            if (inExit && line.startsWith("address")) {
                line.substringAfter('=').trim().trim('"').takeIf { it.isNotEmpty() }?.let(out::add)
            }
        }
        return out
    }

    /**
     * [props] switched to [on]. Each mode keeps its own preferred exit (`destination_normal`,
     * `destination_bootstrap`), because the exits of one mode are unknown to the core in the other;
     * a mode used for the first time starts at the first bootstrap exit, or at [defaultNormal].
     * Returns null if [on] asks for bootstrap mode while [toml] has none.
     */
    fun switch(props: Properties, toml: String, on: Boolean, defaultNormal: String?): Properties? {
        val from = of(props)
        val to = if (on) BOOTSTRAP else NORMAL
        if (from == to) return props
        val fallback = if (on) exitAddresses(toml).firstOrNull() ?: return null else defaultNormal
        props.getProperty("destination")?.let { props.setProperty("destination_$from", it) }
        val dest = props.getProperty("destination_$to") ?: fallback
        if (dest != null) props.setProperty("destination", dest)
        props.setProperty(KEY, to)
        return props
    }
}
