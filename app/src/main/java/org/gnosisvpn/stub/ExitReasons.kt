package org.gnosisvpn.stub

/**
 * Why the app's previous processes ended, as Android recorded it (ActivityManager
 * getHistoricalProcessExitReasons, Android 11+), for the log on the next start. A phone has no
 * logcat to read, and a process that is killed (low memory, the user swiping the app away, a
 * native crash in the Rust core) neither runs the crash recorder nor sends its last log lines.
 * The phone on 2026-12-03 lost its last 5 minutes of log that way. Pure code, unit tested.
 */
object ExitReasons {
    /** One recorded exit, with the fields of android.app.ApplicationExitInfo the log uses. */
    data class Exit(
        val timestamp: Long, val reason: Int, val status: Int, val importance: Int,
        val description: String?, val pssKb: Long, val rssKb: Long,
    )

    /** ApplicationExitInfo.REASON_* (values fixed by the platform). */
    private val REASONS = mapOf(
        0 to "unknown", 1 to "exited by itself", 2 to "killed by a signal", 3 to "low memory",
        4 to "crash (Java)", 5 to "crash (native)", 6 to "not responding (ANR)", 7 to "start-up failed",
        8 to "permission changed", 9 to "excessive resource use", 10 to "stopped by the user (swiped away or force-stopped)",
        11 to "stopped by the user (app info / battery)", 12 to "a process it depends on died", 13 to "other",
        14 to "frozen and killed", 15 to "package state changed", 16 to "app updated",
    )

    /** ActivityManager.RunningAppProcessInfo.IMPORTANCE_*: how visible the process was. */
    private fun importance(i: Int) = when {
        i <= 100 -> "foreground"
        i <= 125 -> "foreground service"
        i <= 230 -> "visible"
        i <= 300 -> "service"
        i <= 350 -> "background"
        i < 1000 -> "cached"
        else -> "gone"
    }

    const val CRASH_NATIVE = 5
    const val SIGNALED = 2

    fun describe(e: Exit, fmt: (Long) -> String): String = buildString {
        append("previous process ended ${fmt(e.timestamp)}: ").append(REASONS[e.reason] ?: "reason ${e.reason}")
        if (e.reason == SIGNALED || e.reason == CRASH_NATIVE) append(" (signal ${e.status})")
        else if (e.reason == 1) append(" (status ${e.status})")
        append(", while ").append(importance(e.importance))
        if (e.pssKb > 0 || e.rssKb > 0) append(", memory ${e.pssKb / 1024} MB pss / ${e.rssKb / 1024} MB rss")
        e.description?.takeIf { it.isNotBlank() }?.let { append(", \"").append(it.take(200)).append('"') }
    }

    /**
     * The exits not reported yet: newer than [seenUntil] (the newest reported before), oldest first.
     * Android lists them newest first.
     */
    fun unseen(exits: List<Exit>, seenUntil: Long): List<Exit> = exits.filter { it.timestamp > seenUntil }.sortedBy { it.timestamp }

    /**
     * Readable hints from a native crash's tombstone (protobuf): the abort message, where a Rust
     * panic says what panicked, and the signal line. Printable runs only, at most [max].
     */
    fun nativeHints(tombstone: ByteArray, max: Int = 6): List<String> {
        val runs = mutableListOf<String>()
        val cur = StringBuilder()
        fun end() { if (cur.length >= 12) runs += cur.toString(); cur.setLength(0) }
        for (b in tombstone) { val c = b.toInt() and 0xff; if (c in 0x20..0x7e) cur.append(c.toChar()) else end() }
        end()
        val want = Regex("(?i)panick|abort|SIG[A-Z]{2,}|fault addr|gnosis|hopr")
        return runs.filter { want.containsMatchIn(it) }.map { it.take(300) }.distinct().take(max)
    }
}
