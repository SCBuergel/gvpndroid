package org.gnosisvpn.stub

import java.io.File

/**
 * An exit the network does not announce (another phone in exit mode, [ExitMode]), added by its address: pinned into
 * gnosis.toml as `[destinations.private]`, 1 hop, next to the discovered exits. The address is kept in its own file, so it
 * survives app updates; every core start writes the block anew.
 */
object PrivateExit {
    private const val FILE = "private-exit"
    private const val BEGIN = "# --- private exit (Settings) ---"
    private const val END = "# --- end private exit ---"
    private val ADDRESS = Regex("(?<![0-9a-zA-Z])0x[0-9a-fA-F]{40}(?![0-9a-zA-Z])")

    /** The address in [text]: the bare address, or a message that contains exactly one. */
    fun parse(text: String): String? = ADDRESS.findAll(text).map { it.value.lowercase() }.distinct().singleOrNull()

    fun get(noBackup: File): String? = runCatching { File(noBackup, FILE).readText() }.getOrNull()?.let(::parse)

    /** Sets or, with null, removes it. */
    fun set(noBackup: File, address: String?) {
        val f = File(noBackup, FILE)
        if (address == null) f.delete() else f.writeText(requireNotNull(parse(address)) { "not an exit address" })
    }

    fun apply(config: String, noBackup: File): String = LabExits.block(
        config,
        listOfNotNull(get(noBackup)).map { LabExits.Exit("private", it, "Private exit", "by address") },
        BEGIN, END,
    )
}
