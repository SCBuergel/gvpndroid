package org.gnosisvpn.stub

import android.app.Application
import org.gnosisvpn.stub.ui.ongoingNote
import org.gnosisvpn.stub.ui.screenCode
import android.content.ComponentName
import android.content.pm.PackageManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

class App : Application() {
    lateinit var store: ConfigStore
        private set
    lateinit var tunnel: Tunnel
        private set
    /** Gnosis VPN backend (when gnosis.properties exists) instead of plain WireGuard. */
    var usesGnosis = false
        private set

    /**
     * The UI's state machine over the real Gnosis VPN core ([tunnel]). Created on first use; when
     * this install has no Gnosis backend yet, it is set up in the background (data files from the
     * APK), so a fresh install starts on Gnosis VPN without the developer screen.
     */
    val engine: org.gnosisvpn.stub.ui.Engine by lazy {
        org.gnosisvpn.stub.ui.GnosisEngine({ tunnel }, getSharedPreferences("ui", MODE_PRIVATE)).also { e ->
            e.hooks = org.gnosisvpn.stub.ui.AppHooks(this)
            var lastConn: org.gnosisvpn.stub.ui.Conn? = null
            var lastCode = ""
            var lastNote = ""
            e.onChange = {
                val n = e.ongoingNote()
                val key = n?.let { it.title + it.body + it.acts } ?: ""
                if (key != lastNote) { lastNote = key; TunnelService.refresh(this) }
                if (e.conn != lastConn) { lastConn = e.conn; org.gnosisvpn.stub.ui.GnosisTileService.update(this) }
                val code = e.screenCode().first
                if (code != lastCode) { lastCode = code; android.util.Log.i("GnosisUi", "screen $code ${e.screenCode().second}") }
            }
            e.start()
            ensureGnosis()
        }
    }

    /**
     * Sets up the Gnosis backend on a fresh install (off the main thread), not when the user chose
     * WireGuard on the developer screen. Swaps backends only while the tunnel is down; otherwise
     * the next process starts on Gnosis.
     */
    fun ensureGnosis() {
        if (!shouldSetUpGnosis(usesGnosis, canUseGnosis(), GnosisSetup.choseWireGuard(noBackupFilesDir))) return
        Thread {
            runCatching { switchBackend(true) }
                .onSuccess {
                    android.os.Handler(mainLooper).post {
                        if (swapWhenDown(tunnel.state, ::selectBackend)) LogBuffer.log("gnosis backend set up for the app")
                        else LogBuffer.log("gnosis backend set up; used from the next start (tunnel is ${tunnel.state})")
                    }
                }
                .onFailure { LogBuffer.log("gnosis setup failed: ${it.javaClass.simpleName}: ${it.message}") }
        }.start()
    }

    /** Restarts the Gnosis core (after a failure); a pending switch from WireGuard waits for the tunnel to be down. */
    fun restartGnosis() {
        if (usesGnosis) selectBackend()
        else if (!swapWhenDown(tunnel.state, ::selectBackend)) LogBuffer.log("restart: not while the WireGuard tunnel is ${tunnel.state}")
    }

    val ui: org.gnosisvpn.stub.ui.UiState by lazy {
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        org.gnosisvpn.stub.ui.UiState(prefs.getString("mode", "system") ?: "system") { prefs.edit().putString("mode", it).apply() }.also {
            // DEBUG ONLY. REMOVE BEFORE PRODUCTION (developer log relay).
            it.logRelayOn = DebugLogRelay.available && DebugLogRelay.isOn(this)
            it.exitMode = ExitMode.isOn(noBackupFilesDir)
            it.exitAvailable = ExitMode.available(this)
            it.privateExit = PrivateExit.get(noBackupFilesDir)
        }.also { readBootstrapMode(it) }
    }

    /** Re-reads bootstrap mode's availability and state (after the config was refreshed); any thread. */
    fun refreshBootstrapState() { android.os.Handler(mainLooper).post { readBootstrapMode(ui) } }

    private fun readBootstrapMode(ui: org.gnosisvpn.stub.ui.UiState) {
        val nb = noBackupFilesDir
        val props = java.io.File(nb, "gnosis.properties")
        val toml = java.io.File(nb, "gnosis.toml")
        ui.bootstrapAvailable = usesGnosis && runCatching { BootstrapMode.available(toml.readText()) }.getOrDefault(false)
        ui.bootstrapOn = runCatching { BootstrapMode.of(java.util.Properties().apply { props.inputStream().use { s -> load(s) } }) == BootstrapMode.BOOTSTRAP }.getOrDefault(false)
    }

    /**
     * Switches bootstrap mode (BootstrapMode) and restarts the core with it; only while
     * disconnected, so no traffic is cut. Null if switched, otherwise why not, for people.
     */
    fun setBootstrapMode(on: Boolean): String? {
        if (!usesGnosis) return "Bootstrap mode needs the Gnosis backend."
        if (tunnel.state != Tunnel.State.DISCONNECTED && tunnel.state != Tunnel.State.ERROR) return "Disconnect first, then switch."
        gnosisTunnel.setBootstrapMode(on)?.let { return it }
        ui.bootstrapOn = on
        LogBuffer.log("bootstrap mode ${if (on) "on" else "off"}; restarting the core")
        restartGnosis()
        return null
    }
    /** The visible UI activity, for hooks that need one (file picker, share sheet). */
    var activity: org.gnosisvpn.stub.ui.UiActivity? = null

    /** Lockdown (Always-on + Block connections without VPN) as Android reports it to the running VpnService; null if unknown. */
    fun readLockdown(): Boolean? = if (android.os.Build.VERSION.SDK_INT >= 29) GnosisVpnService.current()?.isLockdownEnabled else null

    override fun onCreate() {
        super.onCreate()
        instance = this
        if (inExitProcess()) {   // the exit (ExitService) and nothing else: no client core, no log relay
            statusChannel()
            return
        }
        org.gnosisvpn.stub.ui.Notifier.channels(this)
        installCrashRecorder()
        // DEBUG ONLY. REMOVE BEFORE PRODUCTION: encrypted log to the developer (every 30 s at first), on by
        // default and switchable. It is real only in debug builds; release builds get a no-op stub.
        DebugLogRelay.start(this)
        store = ConfigStore(this)
        selectBackend()

        statusChannel()

        LogBuffer.log("process started, backend: ${if (usesGnosis) "gnosis" else "wireguard"}")
        GnosisNative.loadError?.let { LogBuffer.log("gnosis core not available: $it") }
            ?: LogBuffer.log("gnosis core: ${GnosisNative.version()}, config check: " +
                (java.io.File(noBackupFilesDir, "gnosis.toml").takeIf { it.isFile }?.let { GnosisNative.checkConfig(it.readText()) ?: "ok" } ?: "no config yet"))
        reportPreviousCrash()
        runCatching { reportExitReasons() }.onFailure { LogBuffer.log("exit reasons unavailable: ${it.javaClass.simpleName}: ${it.message}") }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) = idleCore.activityStarted()
            override fun onActivityStopped(a: android.app.Activity) = idleCore.activityStopped()
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
        if (ExitMode.available(this)) watchExit()
        // From the background Android may refuse it; opening the app starts it then.
        runCatching { ExitService.start(this) }.onFailure { LogBuffer.log("exit mode: ${it.javaClass.simpleName}: ${it.message}") }
        idleCore.check()   // a process started in the background (tile, notification, restart)
        try {
            watchNetwork()
        } catch (e: Exception) {
            LogBuffer.log("network watcher unavailable: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun statusChannel() = getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(TunnelService.CHANNEL, "VPN status", NotificationManager.IMPORTANCE_LOW)
    )

    /**
     * Ends this process and comes back: the screen if it is open, and the VPN if it was wanted (TunnelService is START_STICKY
     * and keeps what was wanted, as after Android killed the process).
     */
    fun restartProcess() {
        // The tun goes with the process: without Lockdown, traffic leaves outside the VPN until it is connected again.
        if (!canSwapBackend(tunnel.state)) org.gnosisvpn.stub.ui.Notifier.post(this, org.gnosisvpn.stub.ui.Note("restart", "VPN interrupted",
            if (readLockdown() == true) "Gnosis VPN had to restart and connects again. Lockdown kept your traffic from going out meanwhile."
            else "Gnosis VPN had to restart and connects again. Until then your traffic is not protected.", listOf("Close" to "nclose"), code = "R1", id = "restart"))
        DebugLogRelay.sendNow {}
        Thread.sleep(3_000)   // the log's last lines
        activity?.let { a -> a.startActivity(android.content.Intent.makeRestartActivityTask(ComponentName(a, a.javaClass))) }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** Whether the exit's process is still there: it ends a few seconds after exit mode is turned off. */
    fun exitProcessRuns() = getSystemService(android.app.ActivityManager::class.java).runningAppProcesses.orEmpty().any { it.processName == "$packageName:exit" }

    /** Logs how the exit is doing when that changes, and otherwise every 10 minutes (ExitMode.logLine: nothing about its users). */
    private fun watchExit() {
        val handler = android.os.Handler(mainLooper)
        var last = ""; var at = 0L
        handler.post(object : Runnable {
            override fun run() {
                if (ExitMode.isOn(noBackupFilesDir)) {
                    val s = ExitMode.status(noBackupFilesDir)
                    val key = s.state + s.error
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (key != last || now - at > 600_000) { last = key; at = now; LogBuffer.log(ExitMode.logLine(s)) }
                } else last = ""
                handler.postDelayed(this, 15_000)
            }
        })
    }

    private fun inExitProcess() = runCatching { java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrNull() == "$packageName:exit"

    /**
     * Turns exit mode (ExitMode) on or off. The VPN client and the exit never run together: turning it on needs the VPN
     * down and stops the core, and turning it off starts the core again. Null if done, otherwise why not, for people.
     */
    fun setExitMode(on: Boolean): String? {
        if (on && !canSwapBackend(tunnel.state)) return "Disconnect first, then switch."
        if (on && !hasNodeIdentity() && !ExitMode.configured(noBackupFilesDir)) return "Fund your VPN first: the exit uses the same node."
        if (on && !exitPreparing.compareAndSet(false, true)) return "Already switching…"
        if (on) {
            val main = android.os.Handler(mainLooper)
            Thread {
                val failed = runCatching { ExitMode.prepare(this) }.exceptionOrNull()
                main.post {
                    exitPreparing.set(false)
                    (failed?.let { "Exit mode: ${it.message}" } ?: if (canSwapBackend(tunnel.state)) switchExitMode(true) else "Disconnect first, then switch.")
                        ?.let { LogBuffer.log(it); ui.showSnack(it) }
                }
            }.start()
            return null
        }
        return switchExitMode(false)
    }

    /** Adds an unannounced exit by its address, or removes it (null), and restarts the core with it. Null if done, else why not. */
    fun setPrivateExit(text: String?): String? {
        if (!canSwapBackend(tunnel.state)) return "Disconnect first."
        val address = text?.let { PrivateExit.parse(it) ?: return "That is not an exit address (0x and 40 characters)." }
        PrivateExit.set(noBackupFilesDir, address)
        LogBuffer.log("private exit ${if (address == null) "removed" else "added"}; restarting the core")
        ui.privateExit = address
        restartGnosis()
        return null
    }

    private val exitPreparing = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun switchExitMode(on: Boolean): String? {
        runCatching { ExitMode.set(noBackupFilesDir, on) }.onFailure { return "Could not save: ${it.message}" }
        LogBuffer.log("exit mode ${if (on) "on" else "off"}")
        selectBackend()
        ExitService.start(this)
        ui.exitMode = on
        return null
    }

    /** Without adb there is no logcat, so keep the last crash in a file and show it on the next start. */
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { crashFile().writeText("thread ${thread.name}\n${e.stackTraceToString()}") }
            previous?.uncaughtException(thread, e)
        }
    }

    private fun reportPreviousCrash() {
        val f = crashFile()
        if (!f.exists()) return
        val lines = f.readLines()
        LogBuffer.log("PREVIOUS CRASH (${java.util.Date(f.lastModified())}):")
        lines.filter { it.isNotBlank() }.take(25).forEach { LogBuffer.log("  $it") }
        f.delete()
    }

    private fun crashFile() = java.io.File(filesDir, "last-crash.txt")

    /**
     * Logs how the previous processes ended (ExitReasons), once each: a kill or a native crash
     * leaves no crash file and loses the log lines not sent yet.
     */
    private fun reportExitReasons() {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        val am = getSystemService(android.app.ActivityManager::class.java)
        val prefs = getSharedPreferences("exit_reasons", MODE_PRIVATE)
        val infos = am.getHistoricalProcessExitReasons(packageName, 0, 8)
        val exits = infos.map { ExitReasons.Exit(it.timestamp, it.reason, it.status, it.importance, it.description, it.pss, it.rss) }
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        val fresh = ExitReasons.unseen(exits, prefs.getLong("seen_until", 0))
        for (e in fresh) {
            LogBuffer.log(ExitReasons.describe(e) { fmt.format(java.util.Date(it)) })
            // Not for the exit: a crash's text could carry something of its users (ExitMode.logLine).
            if (e.reason == ExitReasons.CRASH_NATIVE && infos.first { it.timestamp == e.timestamp }.processName == packageName) {
                val info = infos.first { it.timestamp == e.timestamp }
                runCatching { info.traceInputStream?.use { s -> s.readNBytesCompat(512 * 1024) } }.getOrNull()
                    ?.let { ExitReasons.nativeHints(it) }?.forEach { LogBuffer.log("  $it") }
            }
        }
        exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("seen_until", it).apply() }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(16 * 1024)
        while (out.size() < max) { val n = read(buf, 0, minOf(buf.size, max - out.size())); if (n < 0) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    /** Logs underlying network changes (Wi-Fi <-> mobile), which is where roaming problems show up. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var last = ""
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val kind = buildList {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
                }.joinToString("+").ifEmpty { "other" }
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val desc = "$kind${if (validated) "" else " (not validated)"}"
                if (desc != last) { last = desc; LogBuffer.log("default network: $desc") }
            }
            override fun onLost(network: Network) { last = ""; LogBuffer.log("default network lost") }
        })
    }

    private val stateLogger = Tunnel.Listener { s, detail ->
        LogBuffer.log("state -> $s" + (detail?.let { " ($it)" } ?: ""))
        // tunnel.state, not s: the event is posted and the tunnel may have moved on.
        if (backendSwap.onState(tunnel.state)) LogBuffer.log("backend: ${if (usesGnosis) "gnosis" else "wireguard"} (switched once the tunnel was down)")
        idleCore.check()
    }

    /** Stops the Gnosis core while the app is in the background without a VPN (IdleCore, R10-1). */
    private val idleCore by lazy {
        val handler = android.os.Handler(mainLooper)
        val token = Any()
        IdleCore(
            IdleCore.GRACE_MS,
            schedule = { ms, block -> handler.postAtTime(block, token, android.os.SystemClock.uptimeMillis() + ms) },
            cancel = { handler.removeCallbacksAndMessages(token) },
            idle = { usesGnosis && canSwapBackend(tunnel.state) },
            stop = { if (usesGnosis) gnosisTunnel.stopIdle() },
            start = { if (usesGnosis) gnosisTunnel.prestart() },
        )
    }

    private val backendSwap = DeferredSwap { selectBackend() }

    /**
     * [selectBackend] after the developer screen switched the backend's files: now if the tunnel is
     * down (returns true), otherwise as soon as it is, never under a connected tunnel.
     */
    fun selectBackendWhenDown(): Boolean = backendSwap.request(tunnel.state)

    /** Whether this APK can run the Gnosis backend: bundled data files and the Rust core library. */
    fun canUseGnosis() = GnosisSetup.bundled(this) && GnosisNative.loadError == null

    /**
     * Switches between the WireGuard and Gnosis backends. Copies 46 MB of data files when turning
     * Gnosis on: call off the main thread. Throws if the switch cannot be done; the caller then
     * still has the old backend. Turning Gnosis off keeps its node identity.
     */
    fun switchBackend(toGnosis: Boolean) {
        if (toGnosis) GnosisSetup.enable(this) else GnosisSetup.disable(noBackupFilesDir)
    }

    /** Whether the Gnosis core has created a node identity (which then controls the node's funds). */
    fun hasNodeIdentity() = GnosisSetup.hasIdentity(this)

    /** Writes the node identity (key file + password) to a document the user picked. */
    fun exportNodeIdentity(target: android.net.Uri) = GnosisSetup.exportIdentity(this, target)

    /** One per process: the Rust core and its event queue exist once. */
    private val gnosisTunnel by lazy { GnosisTunnel(this) }

    /** Picks the backend from the device settings; called at start and after switching. */
    fun selectBackend() {
        if (this::tunnel.isInitialized) {
            tunnel.removeListener(stateLogger)
            tunnel.shutdown()
        }
        usesGnosis = GnosisTunnel.isConfigured(this)
        enableVpnService(usesGnosis)
        tunnel = if (usesGnosis) gnosisTunnel else WireGuardTunnel(this, store, onSystemStart = {
            // Android started the VPN by itself: "Always-on VPN" is enabled for this app.
            LogBuffer.log("always-on VPN triggered by the system")
            TunnelService.start(this, TunnelService.ACTION_CONNECT)
        })
        tunnel.addListener(stateLogger)
        tunnel.setLogLevel(LogLevel.get(this))
        // Start the Gnosis core right away: syncing, peering and route probing take a while.
        if (usesGnosis) gnosisTunnel.prestart()
    }

    /**
     * Enables exactly one of the app's two VpnServices (the WireGuard library's and the Gnosis
     * one), so "Always-on VPN" starts the backend in use rather than an undefined one.
     */
    private fun enableVpnService(gnosis: Boolean) {
        fun set(component: ComponentName, enabled: Boolean) = packageManager.setComponentEnabledSetting(
            component,
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
        set(ComponentName(this, GnosisVpnService::class.java), gnosis)
        set(ComponentName(this, "com.wireguard.android.backend.GoBackend\$VpnService"), !gnosis)
    }

    companion object {
        lateinit var instance: App
            private set

        /** Backends are swapped only while the tunnel is down: the old one's VpnService is disabled. */
        fun canSwapBackend(state: Tunnel.State) = state == Tunnel.State.DISCONNECTED || state == Tunnel.State.ERROR

        /** Runs [swap] (a backend change) only if [canSwapBackend]; returns whether it ran. */
        fun swapWhenDown(state: Tunnel.State, swap: () -> Unit) = canSwapBackend(state).also { if (it) swap() }

        /** Whether to set Gnosis up by itself: on an install that can run it and never chose WireGuard. */
        fun shouldSetUpGnosis(usesGnosis: Boolean, canUseGnosis: Boolean, choseWireGuard: Boolean) =
            !usesGnosis && canUseGnosis && !choseWireGuard
    }
}
