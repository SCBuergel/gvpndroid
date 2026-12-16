package org.gnosisvpn.stub

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Properties

/**
 * Exit mode (experimental, only in -dgen builds): this phone serves other Gnosis VPN clients instead of being one. On only
 * with `enabled=true` in `no_backup/gnosis-exit/exit.properties` (rust/gnosis_vpn-exit-node reads the rest of that file),
 * which the switch in Settings writes. While it is on, the VPN client's core never runs: the exit uses the same node. The
 * exit is never announced.
 *
 * The exit runs in its own process ([ExitService]) and reports through `status.json`.
 */
object ExitMode {
    fun home(noBackup: File) = File(noBackup, "gnosis-exit")
    private fun config(noBackup: File) = File(home(noBackup), "exit.properties")

    fun configured(noBackup: File) = config(noBackup).isFile

    private const val PROVING = "gnosis-exit/proving"

    /** Whether this build has exit mode (a -dgen build). */
    fun available(context: Context) = runCatching { context.assets.list(PROVING)?.isNotEmpty() == true }.getOrDefault(false)

    /**
     * The first time: a configuration that makes the app's own node the exit, switched off, and the 100 MB of proving files
     * (read as files by the native code). Slow: not on the main thread.
     */
    fun prepare(context: Context) {
        val noBackup = context.noBackupFilesDir
        if (!configured(noBackup)) {
            val node = GnosisSetup.identityDir(context) ?: error("no node yet: open the app once with the VPN")
            val blokli = Properties().apply { File(noBackup, "gnosis.properties").inputStream().use { load(it) } }.getProperty("blokli_url")
            home(noBackup).mkdirs()
            config(noBackup).writeText("enabled=false\nnode_dir=${node.path}\nblokli_url=$blokli\nslots=5\n")
        }
        val dir = File(home(noBackup), "proving").apply { mkdirs() }
        for (name in context.assets.list(PROVING).orEmpty()) {
            val to = File(dir, name)
            if (to.isFile && to.length() == sizeOf(context, "$PROVING/$name")) continue
            val part = File(dir, "$name.part")
            context.assets.open("$PROVING/$name").use { i -> part.outputStream().use { i.copyTo(it) } }
            check(part.renameTo(to)) { "could not write $name" }
        }
    }

    private fun sizeOf(context: Context, asset: String): Long = context.assets.open(asset).use { i ->
        var n = 0L; val buf = ByteArray(1 shl 16)
        while (true) { val r = i.read(buf); if (r < 0) break; n += r }
        n
    }

    /**
     * What the app's log, and so the developer, may learn of a running exit: that it runs, not who uses it or how much. No
     * client, no amount of traffic, no destination (owner rule, 2026-12-16: the users of an exit are not tracked).
     */
    fun logLine(s: Status): String = "exit mode: " + when (s.state) {
        "running" -> listOfNotNull("running", s.peers?.let { "$it nodes in reach" }, s.balance?.let { "balance $it" }).joinToString(", ")
        "failed" -> "failed: ${s.error}"
        else -> "starting"
    }

    fun isOn(noBackup: File): Boolean = runCatching {
        Properties().apply { config(noBackup).inputStream().use { load(it) } }.getProperty("enabled")?.trim() == "true"
    }.getOrDefault(false)

    /** Writes `enabled`, keeping the rest of the file as it is. */
    fun set(noBackup: File, on: Boolean) {
        val f = config(noBackup)
        val rest = f.readLines().filterNot { it.substringBefore('=').trim() == "enabled" }
        val part = File(f.path + ".part")
        part.writeText((listOf("enabled=$on") + rest).joinToString("\n", postfix = "\n"))
        check(part.renameTo(f)) { "could not write ${f.name}" }
    }

    data class Status(
        val state: String, val error: String? = null, val uptimeS: Long = 0, val address: String? = null,
        val balance: String? = null, val peers: Int? = null, val connected: Int = 0, val slots: Int = 0, val bytes: Long = 0,
    )

    /** What the exit last wrote; "starting" when there is nothing, or nothing new for [STALE_MS] (its process is gone). */
    fun status(noBackup: File, now: Long = System.currentTimeMillis()): Status {
        val f = File(home(noBackup), "status.json")
        val s = runCatching { parse(f.readText()) }.getOrNull() ?: return Status("starting")
        return if (s.state == "running" && now - f.lastModified() > STALE_MS) Status("starting") else s
    }

    fun parse(json: String): Status {
        val o = JSONObject(json)
        val node = o.optJSONObject("node")
        return Status(
            state = o.optString("state", "starting"),
            error = o.optString("error").ifEmpty { null },
            uptimeS = o.optLong("uptime_s"),
            address = node?.optString("address")?.takeIf { it.startsWith("0x") },
            balance = node?.optJSONObject("balances")?.optString("safeHopr")?.let(::shortAmount),
            peers = node?.optInt("peers", -1)?.takeIf { it >= 0 },
            connected = o.optInt("connected"),
            slots = o.optInt("slots"),
            bytes = o.optLong("bytes_from_clients") + o.optLong("bytes_to_clients"),
        )
    }

    /** "59.412480246026304053 wxHOPR" as "59.41 wxHOPR"; null if it is no amount. */
    private fun shortAmount(text: String): String? {
        val (value, unit) = text.split(' ').takeIf { it.size == 2 } ?: return null
        return value.toBigDecimalOrNull()?.setScale(2, java.math.RoundingMode.DOWN)?.let { "$it $unit" }
    }

    private const val STALE_MS = 20_000L
}
