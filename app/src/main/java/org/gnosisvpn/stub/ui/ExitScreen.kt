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

/** The whole app while exit mode is on: what the exit reports, and the way back to the VPN. */
@Composable
fun ExitScreen(onOff: () -> Unit) {
    val p = LocalPal.current
    val dir = LocalContext.current.noBackupFilesDir
    var s by remember { mutableStateOf(ExitMode.status(dir)) }
    LaunchedEffect(Unit) { while (true) { delay(2_000); s = ExitMode.status(dir) } }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 20.dp).testTag("exit-mode"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Logo()
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Exit mode", style = T.hl, color = p.on, modifier = Modifier.padding(top = 12.dp))
            Text("Other people’s VPN traffic leaves through this phone’s internet connection. Your own traffic is not protected while this is on.", style = T.lead, color = p.onV)
            ListGroup {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Dl("Status", when (s.state) { "running" -> "Running"; "failed" -> "Not running"; else -> "Starting…" },
                        vColor = when (s.state) { "running" -> p.okT; "failed" -> p.err; else -> p.warn })
                    if (s.state == "running") {
                        Dl("Clients connected", "${s.connected} of ${s.slots}", mono = true)
                        Dl("Data carried", "%.1f MB".format(s.bytes / 1e6), mono = true)
                        Dl("Running for", dur((s.uptimeS / 60).toInt()), mono = true)
                        s.peers?.let { Dl("Relays and nodes in reach", "$it", mono = true) }
                        s.balance?.let { Dl("Balance", it, mono = true) }
                    }
                }
            }
            s.error?.let { Text(it, style = T.bm, color = p.err) }
            s.address?.let {
                Text("Exit address", style = T.sh, color = p.primaryT)
                SelectionContainer { Text(it, style = T.mono, color = p.on) }
                val ctx = LocalContext.current
                androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Btn(BK.TONAL, "Copy", {
                        ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Exit address", it))
                    }, size = BS.SM, icon = "content_copy")
                    Btn(BK.TONAL, "Share", { org.gnosisvpn.stub.App.instance.activity?.share(shareText(it), "Share your exit's address") }, size = BS.SM, icon = "upload")
                }
                androidx.compose.foundation.Image(remember(it) { qrBitmap(it) }, "QR code of the exit address", Modifier.size(200.dp))
                Text("This exit is not announced. Only a client set up with this address can use it.", style = T.note, color = p.onV)
            }
        }
        Btn(BK.FILLED, "Turn off exit mode", onOff, size = BS.LG)
    }
}

/** What "Share" sends; PrivateExit.parse finds the address in it. */
internal fun shareText(address: String) =
    "My private Gnosis VPN exit: $address\nIn the gvpndroid -dgen app: Settings → Experimental → Use a private exit. Please don’t pass it on."
