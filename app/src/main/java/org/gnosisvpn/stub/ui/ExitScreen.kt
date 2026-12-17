package org.gnosisvpn.stub.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.gnosisvpn.stub.ExitMode

/** The switch in Settings, with what it means before it is on. */
@Composable
fun ExitModeSetting(ui: UiState) {
    val p = LocalPal.current
    val app = LocalContext.current.applicationContext as org.gnosisvpn.stub.App
    var ask by remember { mutableStateOf(false) }
    Text("Experimental", style = T.sh, color = p.primaryT, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
    ListGroup {
        PrivateExitRow(ui)
        Li("Exit mode", "Let others use this phone as their VPN exit. The VPN is off meanwhile. Off by default.", "public", { ask = true }, divider = true) { Sw(false, { ask = true }) }
    }
    if (ask) androidx.compose.material3.AlertDialog(
        onDismissRequest = { ask = false }, containerColor = p.surf,
        title = { Text("Turn on exit mode?", style = T.hs, color = p.on) },
        text = {
            Text(
                "• Other people’s traffic leaves through your internet connection and shows your IP address.\n\n" +
                    "• Your own traffic is not protected while this is on.\n\n" +
                    "• It moves about 30 wxHOPR of your VPN balance into payment channels, uses it to send traffic back to clients, and earns wxHOPR when clients pay.\n\n" +
                    "• It uses your data plan and your battery.\n\n" +
                    "• The exit is not announced: only people you give its address can use it.",
                style = T.bm, color = p.onV,
            )
        },
        confirmButton = { Btn(BK.FILLED, "Turn on", { ask = false; ui.showSnack(app.setExitMode(true) ?: "Preparing exit mode…") }) },
        dismissButton = { Btn(BK.TEXT, "Cancel", { ask = false }) },
    )
}

/** An unannounced exit, added by its address: typed, pasted or scanned from the other phone's exit screen. */
@Composable
private fun PrivateExitRow(ui: UiState) {
    val p = LocalPal.current
    val app = LocalContext.current.applicationContext as org.gnosisvpn.stub.App
    var edit by remember { mutableStateOf(false) }
    val now = ui.privateExit
    val set = { text: String? ->
        edit = false
        ui.showSnack(app.setPrivateExit(text) ?: if (text == null) "Private exit removed. Restarting…" else "Added as “Private exit” under Locations. Restarting…")
    }
    Li("Use a private exit", now?.let { "${it.take(8)}…${it.takeLast(6)}" } ?: "Add a phone in exit mode by its address.", "qr_code_2", { edit = true }) {
        if (now != null) Btn(BK.TEXT, "Remove", { set(null) }, size = BS.SM) else Ms("chevron_right", tint = p.onV)
    }
    if (edit) {
        var text by remember { mutableStateOf(now ?: "") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { edit = false }, containerColor = p.surf,
            title = { Text("Use a private exit", style = T.hs, color = p.on) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("The exit’s address, from the other phone’s exit mode screen. Whoever runs that exit carries your traffic: only use one of someone you trust.", style = T.bm, color = p.onV)
                    androidx.compose.material3.OutlinedTextField(text, { text = it }, textStyle = T.mono, placeholder = { Text("0x…", style = T.mono) }, modifier = Modifier.testTag("private-exit"))
                    Btn(BK.TONAL, "Scan QR code", { app.activity?.scanQr("The QR code on the other phone’s exit mode screen") { set(it) } }, icon = "qr_code_2")
                }
            },
            confirmButton = { Btn(BK.FILLED, "Add", { set(text) }, enabled = org.gnosisvpn.stub.PrivateExit.parse(text) != null) },
            dismissButton = { Btn(BK.TEXT, "Cancel", { edit = false }) },
        )
    }
}

/** The whole app while exit mode is on: how the exit does, what it earns and spends, and the way back to the VPN. */
@Composable
fun ExitScreen(onOff: () -> Unit) {
    val p = LocalPal.current
    val dir = LocalContext.current.noBackupFilesDir
    var s by remember { mutableStateOf(ExitMode.status(dir)) }
    var used by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            s = ExitMode.status(dir)
            val uid = android.os.Process.myUid()
            used = ExitMode.networkUse(dir, android.net.TrafficStats.getUidRxBytes(uid).let { rx -> if (rx < 0) -1 else rx + android.net.TrafficStats.getUidTxBytes(uid) })
            delay(2_000)
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 20.dp).testTag("exit-mode"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Logo()
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Exit mode", style = T.hl, color = p.on, modifier = Modifier.padding(top = 8.dp))
            Text("Other people’s VPN traffic leaves through this phone’s internet connection. Your own traffic is not protected while this is on.", style = T.bm, color = p.onV)
            s.error?.let { Text(it, style = T.bm, color = p.err) }
            Rows {
                Dl("Status", when { s.state == "failed" -> "Not running"; s.state != "running" -> "Starting…"; !s.open -> "Checking its address…"; else -> "Running" },
                    vColor = when { s.state == "failed" -> p.err; s.state != "running" || !s.open -> p.warn; else -> p.okT })
                if (s.state == "running") {
                    Dl("Clients connected", "${s.connected} of ${s.slots}", mono = true)
                    Dl("Running for", dur((s.uptimeS / 60).toInt()), mono = true)
                    s.peers?.let { Dl("Relays and nodes in reach", "$it", mono = true, divider = false) }
                }
            }
            s.money?.let { m -> Revenue(m); if (m.read) Balance(m, s.gas); Activity(m); if (m.read) Channels(m) }
            if (s.state == "running") {
                SectionHead("Traffic")
                Rows {
                    Dl("Clients now", "↓ ${mbit(s.downBps)} · ↑ ${mbit(s.upBps)} Mbit/s", mono = true)
                    Dl("Carried for clients", "%.1f MB".format(s.bytes / 1e6), mono = true)
                    used?.let { Dl("Used on your connection", if (it < 1e9) "%.0f MB".format(it / 1e6) else "%.2f GB".format(it / 1e9), mono = true, divider = false) }
                }
                Text("The VPN network adds a lot of its own traffic, also while no client is connected. Mind your data plan.", style = T.note, color = p.onV, modifier = Modifier.padding(horizontal = 4.dp))
            }
            s.address?.let { Address(it) }
        }
        Btn(BK.FILLED, "Turn off exit mode", onOff, size = BS.LG)
    }
}

@Composable
private fun Rows(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    ListGroup { Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), content = content) }

@Composable
private fun Revenue(m: ExitMode.Money) {
    val p = LocalPal.current
    SectionHead("Revenue")
    Rows {
        Text("${signed(m.earned)} wxHOPR", style = T.big.copy(fontSize = 28.sp, lineHeight = 36.sp), color = p.okT)
        Text("from clients since ${day(m.since)}", style = T.bs, color = p.onV, modifier = Modifier.padding(bottom = 6.dp))
        Dl("Last 24 hours", signed(m.earnedDay), mono = true)
        Dl("Paid, not collected yet", wx(m.waiting), mono = true)
        Dl("Paid to relays", signed(-m.relayPaid), mono = true)
        Dl("Result", signed(m.earned - m.relayPaid), mono = true, divider = false, vColor = if (m.earned >= m.relayPaid) p.okT else p.err)
    }
    Text("A client pays for 660 MB at a time. The exit collects the money once that data is used up.", style = T.note, color = p.onV, modifier = Modifier.padding(horizontal = 4.dp))
}

@Composable
private fun Balance(m: ExitMode.Money, gas: Double?) {
    val p = LocalPal.current
    SectionHead("Balance")
    Rows {
        Dl("Available", "${wx(m.safe)} wxHOPR", mono = true)
        Dl("In ${m.channels.count { !it.closing }} payment channels", "${wx(m.inChannels)} wxHOPR", mono = true)
        if (m.closing > 0) Dl("In closing channels, coming back", "${wx(m.closing)} wxHOPR", mono = true)
        Dl("Total", "${wx(m.total)} wxHOPR", mono = true)
        gas?.let { Dl("For network fees", "%.4f xDAI".format(it), mono = true, divider = false, vColor = if (it < 0.002) p.err else androidx.compose.ui.graphics.Color.Unspecified) }
    }
}

/** An entry of the books for people: title, icon, sign. Money that only moves between the exit's own pockets has no sign. */
internal fun describe(e: ExitMode.Entry): Triple<String, String, String> = when (e.kind) {
    "earned" -> Triple("Revenue collected", "savings", "+")
    "deposit" -> Triple("A client paid for data", "hourglass_top", "")
    "relay_paid" -> Triple("A relay cashed in", "upload", "−")
    "opened" -> Triple("Channel opened", "add", "")
    "funded" -> Triple("Channel topped up", "add", "")
    "closing" -> Triple("Channel closing", "hourglass_top", "")
    "closed" -> Triple("Channel closed, money back", "check_circle", "")
    "received" -> Triple("Received from outside", "download", "+")
    "sent" -> Triple("Sent away", "upload", "−")
    else -> Triple(e.kind, "info", "")
}

@Composable
private fun Activity(m: ExitMode.Money) {
    val p = LocalPal.current
    var all by remember { mutableStateOf(false) }
    SectionHead("Activity")
    Text("Only on this phone: none of this is in a log or sent to anyone.", style = T.note, color = p.onV, modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp))
    if (m.entries.isEmpty()) { Text("Payments and channel changes show here.", style = T.note, color = p.onV, modifier = Modifier.padding(horizontal = 4.dp)); return }
    ListGroup {
        val shown = if (all) m.entries else m.entries.take(8)
        shown.forEachIndexed { i, e ->
            val (title, icon, sign) = describe(e)
            Li(title, whenText(e.t) + (e.peer?.let { " · relay ${short(it)}" } ?: ""), icon, divider = i > 0) {
                Text(sign + wx(e.amount), style = T.mono.copy(fontSize = 14.sp), fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = when (e.kind) { "earned", "received" -> p.okT; "relay_paid", "sent" -> p.err; else -> p.onV })
            }
        }
    }
    if (m.entries.size > 8) Btn(BK.TEXT, if (all) "Show less" else "Show all ${m.entries.size}", { all = !all }, size = BS.SM)
}

@Composable
private fun Channels(m: ExitMode.Money) {
    if (m.channels.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    SectionHead("Payment channels")
    ListGroup {
        Li("${m.channels.size} channels", "What the exit has set aside to pay relays", "hub", { open = !open }) { Ms(if (open) "expand_less" else "expand_more", tint = LocalPal.current.onV) }
        if (open) Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            m.channels.sortedByDescending { it.balance }.forEachIndexed { i, c -> Dl(short(c.peer) + if (c.closing) " · closing" else "", wx(c.balance), mono = true, divider = i < m.channels.size - 1) }
        }
    }
}

@Composable
private fun Address(address: String) {
    val p = LocalPal.current
    val ctx = LocalContext.current
    SectionHead("Share this exit")
    Rows {
        SelectionContainer { Text(address, style = T.mono.copy(fontSize = 13.sp), color = p.on, modifier = Modifier.padding(vertical = 6.dp)) }
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(BK.TONAL, "Copy", { ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Exit address", address)) }, size = BS.SM, icon = "content_copy")
            Btn(BK.TONAL, "Share", { org.gnosisvpn.stub.App.instance.activity?.share(shareText(address), "Share your exit's address") }, size = BS.SM, icon = "upload")
        }
        androidx.compose.foundation.Image(remember(address) { qrBitmap(address) }, "QR code of the exit address", Modifier.padding(vertical = 10.dp).size(180.dp))
        Text("This exit is not announced. Only a client set up with this address can use it.", style = T.note, color = p.onV, modifier = Modifier.padding(bottom = 6.dp))
    }
}

/** wxHOPR for people: two decimals, more for small amounts, so that a small payment is not 0.00. */
internal fun wx(v: Double): String = (if (v != 0.0 && kotlin.math.abs(v) < 0.1) "%.4f" else "%,.2f").format(java.util.Locale.US, v)
/** With its sign; nothing has none. */
internal fun signed(v: Double) = (if (v < 0) "−" else if (v > 0) "+" else "") + wx(kotlin.math.abs(v))
private fun mbit(bps: Long) = "%.1f".format(java.util.Locale.US, bps / 1e6)
private fun short(address: String) = if (address.length > 12) "${address.take(6)}…${address.takeLast(4)}" else address

/** "Today 23:52", "Yesterday 08:10" or "12 Dec 14:05". */
internal fun whenText(t: Long, now: java.time.ZonedDateTime = java.time.ZonedDateTime.now()): String {
    val at = java.time.Instant.ofEpochSecond(t).atZone(now.zone)
    val time = at.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
    return when (java.time.temporal.ChronoUnit.DAYS.between(at.toLocalDate(), now.toLocalDate())) {
        0L -> "Today $time"
        1L -> "Yesterday $time"
        else -> at.format(java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm", java.util.Locale.US))
    }
}
private fun day(t: Long) = whenText(t).replaceFirstChar { it.lowercase() }

/** What "Share" sends; PrivateExit.parse finds the address in it. */
internal fun shareText(address: String) =
    "My private Gnosis VPN exit: $address\nIn the gvpndroid -dgen app: Settings → Experimental → Use a private exit. Please don’t pass it on."
