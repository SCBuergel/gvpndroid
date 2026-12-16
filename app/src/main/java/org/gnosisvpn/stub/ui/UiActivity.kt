package org.gnosisvpn.stub.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import org.gnosisvpn.stub.App
import org.gnosisvpn.stub.LogBuffer
import org.gnosisvpn.stub.MainActivity
import org.gnosisvpn.stub.R
import org.gnosisvpn.stub.TunnelService

/** What the engine's hooks need from the app's screen. */
interface UiFront {
    /** At least started: only then may it start activities (settings, browser, share sheet). */
    val started: Boolean
    fun openVpnSettings(): Boolean
    fun openUrl(url: String)
    fun share(text: String)
    fun copy(label: String, text: String)
    fun startLogExport()
    fun requestTile()
    fun connectVpn()
}

/** The app's screen: the Compose UI over the engine (App.engine). */
class UiActivity : ComponentActivity(), UiFront {
    override val started get() = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    /** A notification action that opened this screen, run once the screen is in front. */
    private var tap: Pair<String, String>? = null

    /** Takes the notification action [intent] carries, once (NoteTaps), and the note is done. */
    private fun takeTap(intent: Intent?) {
        val t = NoteTaps.take(intent) ?: return
        setIntent(Intent(this, UiActivity::class.java))
        tap = t
    }
    private val exportLogs = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> uri?.let { writeLogs(it) } }
    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) TunnelService.start(this, TunnelService.ACTION_CONNECT)
        else { App.instance.engine.disconnect(); App.instance.ui.showSnack("Gnosis VPN needs permission to set up a VPN connection.") }
    }

    /** Asks for Android's VPN consent the first time, then starts the tunnel. */
    override fun connectVpn() {
        val consent = android.net.VpnService.prepare(this)
        if (consent == null) TunnelService.start(this, TunnelService.ACTION_CONNECT) else vpnConsent.launch(consent)
    }

    private var onScanned: ((String) -> Unit)? = null
    private val scanner = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { r -> r.contents?.let { onScanned?.invoke(it) }; onScanned = null }

    /** Scans one QR code; [found] gets its text, nothing when cancelled. */
    fun scanQr(prompt: String, found: (String) -> Unit) {
        onScanned = found
        scanner.launch(com.journeyapps.barcodescanner.ScanOptions().setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
            .setPrompt(prompt).setBeepEnabled(false).setOrientationLocked(false))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = App.instance
        app.activity = this
        // Not on a recreation or a launch from recents: the action already ran, or its process is gone.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) takeTap(intent)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val debug = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val version = packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        val extra = SettingsExtra(
            rows = listOf(Triple("dev", "Developer screen", "Backends, node identity, raw logs")),
            version = "Gnosis VPN $version",
            onRow = { k -> if (k == "dev") startActivity(Intent(this, MainActivity::class.java)) },
        )
        setContent { GnosisApp(app.engine, app.ui, debug, extra) { openVpnSettings() } }   // app.engine is observable state
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (pendingConnect.take()) connectVpn()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeTap(intent)
        if (pendingConnect.take()) connectVpn()
    }

    companion object {
        /** A connect from the tile or a notification waiting for this screen to ask for VPN consent. */
        val pendingConnect = OneShot(30_000) { SystemClock.elapsedRealtime() }
    }

    override fun onResume() {
        super.onResume()
        App.instance.activity = this
        // Back from Android's VPN settings: read what the user changed there.
        val eng = App.instance.engine
        if (eng.takeSysReturn()) App.instance.readLockdown()?.let { eng.sysVpnReturned(it); eng.emit() }
        tap?.let { (note, act) -> tap = null; NotificationActionReceiver.tapped(this, note, act) }
    }

    override fun onDestroy() {
        if (App.instance.activity === this) App.instance.activity = null
        super.onDestroy()
    }

    /** Opens Android's VPN settings; false (with a toast) if there are none. */
    override fun openVpnSettings() =
        runCatching { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }.onFailure { toast("VPN settings are not available on this device.") }.isSuccess

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun openUrl(url: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.onFailure { toast("No browser to open $url") } }

    fun share(text: String, title: String) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), title))

    override fun share(text: String) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share your VPN address"))

    override fun copy(label: String, text: String) = getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))

    override fun startLogExport() { runCatching { exportLogs.launch("gnosis-vpn-logs.txt") }.onFailure { toast("No file picker on this device.") } }

    private fun writeLogs(uri: Uri) {
        runCatching {
            contentResolver.openOutputStream(uri)!!.bufferedWriter().use { w ->
                w.write("Gnosis VPN logs\n\n"); LogBuffer.snapshot().forEach { w.write(it); w.write("\n") }
            }
        }.onSuccess { App.instance.ui.showSnack("Logs saved.") }.onFailure { App.instance.ui.showSnack("Couldn’t save the logs: ${it.message}") }
    }

    override fun requestTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            getSystemService(StatusBarManager::class.java).requestAddTileService(
                GnosisTileService.component(this), "Gnosis VPN", Icon.createWithResource(this, R.drawable.ic_owl), mainExecutor,
            ) { result ->
                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) App.instance.engine.act("qsAdd")
                else if (result < 0) App.instance.ui.showSnack("Couldn’t add the tile here. Edit Quick Settings to add it.")
            }
        } else App.instance.ui.showSnack("Edit Quick Settings (pencil icon) and drag the Gnosis VPN tile in.")
    }
}

/**
 * The engine's hooks into Android: snackbars, notifications, links, clipboard, share, files.
 * Activities start only from a screen that is at least started: a stopped one's starts are
 * blocked without an error, so e.g. the VPN settings would count as opened when nothing opened.
 */
class AppHooks(private val ctx: Context, private val screen: () -> UiFront? = { App.instance.activity }) : EngineHooks {
    private val app get() = App.instance
    private fun front() = screen()?.takeIf { it.started }
    override fun snack(msg: String) { if (app.activity != null) app.ui.showSnack(msg) else Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
    override fun notify(note: Note) = Notifier.post(ctx, note)
    override fun openUrl(url: String) { front()?.openUrl(url) }
    override fun share(text: String) { front()?.share(text) }
    override fun copy(label: String, text: String) { screen()?.copy(label, text) }
    override fun openSystemVpnSettings() = front()?.openVpnSettings() ?: false
    override fun exportLogs() { front()?.startLogExport() }
    override fun requestTile() { front()?.requestTile() }
    override fun connectVpn() {
        val a = front()
        when {
            a != null -> a.connectVpn()
            android.net.VpnService.prepare(ctx) == null -> TunnelService.start(ctx, TunnelService.ACTION_CONNECT)
            // from the tile or a notification without consent yet: the app asks
            else -> { UiActivity.pendingConnect.arm(); ctx.startActivity(Intent(ctx, UiActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
    override fun disconnectVpn() = TunnelService.start(ctx, TunnelService.ACTION_DISCONNECT)
    override fun restartBackend() = app.restartGnosis()
}

/**
 * A request taken at most once, within [ttlMs] of being armed. It lives in the process, not in an
 * intent extra, so a recreated activity, a restored task or another app cannot replay it.
 */
class OneShot(private val ttlMs: Long, private val now: () -> Long) {
    private var armedAt: Long? = null
    @Synchronized fun arm() { armedAt = now() }
    @Synchronized fun take(): Boolean {
        val at = armedAt ?: return false
        armedAt = null
        return now() - at <= ttlMs
    }
}
