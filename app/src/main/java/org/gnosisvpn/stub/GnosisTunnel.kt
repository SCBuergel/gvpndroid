package org.gnosisvpn.stub

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Gnosis VPN backend: the Rust client core (HOPR session to an exit, WireGuard inside it).
 * One instance per process (see App), because the core and its event queue exist once.
 *
 * Settings live in app-private storage (noBackupFilesDir), never in the APK or the repo:
 * - gnosis.properties: blokli_url, network, destination (an exit address or destination id)
 * - gnosis.toml: the client config (v7), with geoip_db and curvy_zk_dir pointing at files
 *   under noBackupFilesDir/gnosis-share (GnosisSetup)
 * The node identity and its state are kept in noBackupFilesDir/gnosis.
 *
 * Lifecycle: [prestart] starts the core at app start (syncing, peering and route probing take a
 * while); [connect]/[disconnect] open and close the tunnel; [stopIdle] stops the core while the app
 * is in the background without a VPN (IdleCore); [shutdown] stops the core when the app
 * switches to another backend. Once a tun exists it is kept until the user disconnects: the
 * core's reconnects and location switches reuse or replace it, so traffic never leaves outside
 * the VPN in between (it is dropped instead).
 */
class GnosisTunnel(private val context: Context) : Tunnel {
    private val dir = context.noBackupFilesDir
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Tunnel.Listener>()
    private val loopsStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var coreRunning = false
    /** Generation of the core this instance started; older cores' lifecycle events are ignored. */
    @Volatile private var coreGeneration = -1L
    private val intent = ConnectIntent()
    private var wantConnected: Boolean
        get() = intent.wanted
        set(v) { intent.wanted = v }
    // A tun fd handed to the core that it never took would keep the VPN up after the close.
    private val tuns = TunSlot<ParcelFileDescriptor>(released = {
        if (GnosisNative.loadError == null) GnosisNative.dropQueuedTuns().let { if (it > 0) LogBuffer.log("gnosis: closed $it tun fd(s) the core never took") }
    }) { wantConnected }
    /** Retries a core start without network while a connect is under way; disconnect and shutdown wake it. */
    private val startRetry = StartRetry({ wantConnected && state == Tunnel.State.CONNECTING })
    @Volatile private var status: org.json.JSONObject? = null
    /** Where to connect (exit address or destination id); read by the connect loop on every pass. */
    @Volatile private var target: String? = null
    @Volatile private var destinations: List<GnosisProtocol.Destination> = emptyList()

    @Volatile
    override var state: Tunnel.State = Tunnel.State.DISCONNECTED
        private set

    @Volatile
    override var fundingRequest: Tunnel.FundingRequest? = null
        private set

    override val locations: List<Tunnel.Location> get() = destinations.map { it.toLocation() }

    override val phase: String? get() = status?.let { GnosisProtocol.runMode(it) }

    @Volatile override var startup: Tunnel.Startup? = null; private set
    @Volatile override var failure: String? = null; private set
    /** Why the last connect failed (the core refused it or gave up), in words; cleared on connect. */
    @Volatile override var lastError: String? = null; private set
    /** True while connectWhenReady is issuing Connect: a "disconnected" then is not the core giving up. */
    @Volatile private var connectLoop = false
    /** Cores restarted after exiting by themselves since the last connection (or user connect). */
    @Volatile private var coreRestarts = 0
    /** The last generation whose exit onCoreExit handled. */
    @Volatile private var exitedGeneration = -1L
    @Volatile override var session: Tunnel.Session? = null; private set
    @Volatile override var chunkBytes: Long? = null; private set
    @Volatile override var wallet: Tunnel.Wallet? = null; private set
    @Volatile private var counters: Tunnel.Stats? = null
    @Volatile private var balanceDue = 0L
    /** The configured data price (pix_strategy.price_per_byte), in whole wxHOPR per byte. */
    private val pricePerByte: java.math.BigDecimal? by lazy {
        runCatching { GnosisProtocol.pricePerByte(File(dir, "gnosis.toml").readText()) }.getOrNull()
    }

    override fun refreshExits() {
        if (coreRunning && phase == "running") Thread { GnosisNative.command(GnosisProtocol.PROBING_BOOST) }.start()
    }

    override val selectedLocation: Tunnel.Location?
        get() {
            val wanted = runCatching { loadProps().getProperty("destination") }.getOrNull() ?: return null
            return find(wanted)?.toLocation()
        }

    /** Starts the core without connecting (at app start), so connecting later is quicker. */
    fun prestart() {
        worker.execute {
            try {
                startCoreOnce(loadProps())
            } catch (e: Exception) {
                LogBuffer.log("gnosis: core start failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    override fun connect() {
        // Under the intent's lock, like the end of a disconnect task: its DISCONNECTED must not
        // overwrite this CONNECTING.
        synchronized(intent) {
            if (state == Tunnel.State.CONNECTING || state == Tunnel.State.CONNECTED) return
            intent.connect()   // wanted now, or once a pending disconnect has finished
            lastError = null
            coreRestarts = 0
            set(Tunnel.State.CONNECTING, null)
        }
        // Queued behind a pending disconnect, which leaves CONNECTING and makes it wanted.
        worker.execute {
            if (!wantConnected) return@execute   // a later disconnect won
            try {
                val props = loadProps()
                if (!startRetry.run(::waitForNetwork) { startCoreOnce(props) }) return@execute   // disconnected meanwhile
                target = props.getProperty("destination") ?: error("gnosis.properties has no destination")
                connectWhenReady()
            } catch (e: Exception) {
                set(Tunnel.State.ERROR, "${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    override fun disconnect() {
        synchronized(intent) {
            if (state == Tunnel.State.DISCONNECTED) { wantConnected = false; return }
            intent.disconnect()
            set(Tunnel.State.DISCONNECTING, null)
        }
        startRetry.wake()
        worker.execute {
            disconnectCore()
            closeTun(stopService = true)
            // A connect() since then keeps its CONNECTING; its task, queued behind this one, connects.
            synchronized(intent) { if (intent.disconnectDone()) set(Tunnel.State.DISCONNECTED, null) }
        }
    }

    /**
     * Saves the bootstrap-mode choice (BootstrapMode.switch) for the next core start; the caller
     * restarts the core. Null if saved, otherwise why not.
     */
    fun setBootstrapMode(on: Boolean): String? {
        val toml = File(dir, "gnosis.toml").readText()
        if (on && !BootstrapMode.available(toml)) return "This configuration has no bootstrap nodes."
        val default = runCatching {
            context.assets.open("gnosis/gnosis.properties").use { Properties().apply { load(it) } }.getProperty("destination")
        }.getOrNull()
        val props = BootstrapMode.switch(loadProps(), toml, on, default) ?: return "This configuration has no bootstrap exits."
        propsFile().outputStream().use { props.store(it, "Gnosis VPN device settings") }
        props.getProperty("destination")?.let { target = it }
        return null
    }

    override fun selectLocation(location: Tunnel.Location) {
        saveProp("destination", location.id)
        target = location.id
        LogBuffer.log("gnosis: location set to ${location.label}")
        if (state == Tunnel.State.CONNECTED || state == Tunnel.State.CONNECTING) {
            // The tun stays up while the core moves: traffic is dropped, not sent around the VPN.
            // Off the worker, which may be inside the connect loop (it picks up the new target).
            // Marked as a connect in progress first, so the core's "disconnected" while it switches
            // is not taken for the core giving up.
            connectLoop = true
            val since = intent.epoch
            Thread {
                disconnectCore()
                synchronized(intent) {
                    // A disconnect while the core switched wins: no reconnect after it.
                    if (!intent.reconnect(since)) { connectLoop = false; return@Thread }
                    set(Tunnel.State.CONNECTING, "switching to ${location.name}")
                }
                worker.execute { connectWhenReady() }
            }.start()
        }
    }

    override fun setLogLevel(level: LogLevel) {
        if (coreRunning) GnosisNative.setLogFilter(level.coreFilter)?.let { LogBuffer.log("log filter rejected: $it") }
    }

    /**
     * Stops the core while no VPN is wanted (IdleCore: the app is in the background, where Android
     * blocks its network). Unlike [shutdown] it keeps the tunnel's state and what the UI shows; the
     * next [prestart] or [connect] starts a new core. A connect since the caller's check waits
     * behind this on the worker and starts the core again.
     */
    fun stopIdle() {
        worker.execute {
            synchronized(intent) { if (wantConnected || !App.canSwapBackend(state)) return@execute }
            if (!coreRunning) return@execute
            stoppedGeneration = coreGeneration   // its core_stopped is ours, not the core quitting
            GnosisNative.stopCore()
            coreRunning = false
            status = null; session = null; counters = null
            LogBuffer.log("gnosis: core stopped: the app is in the background without a VPN")
        }
    }

    /** The generation [stopIdle] stopped, whose exit event onCoreExit must not handle. */
    @Volatile private var stoppedGeneration = -1L

    /** The generation [DeadCore] had replaced. */
    @Volatile private var replacedGeneration = -1L

    /** Whether a network other than our VPN has working internet, as Android last checked it. */
    private fun hasInternet(): Boolean {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION") return cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } == true
        }
    }

    override fun shutdown() {
        wantConnected = false
        startRetry.wake()
        val wasConnected = state != Tunnel.State.DISCONNECTED
        worker.execute {
            // Only when connected: a core still starting answers commands slowly (up to 60 s).
            if (wasConnected) disconnectCore()
            closeTun(stopService = true)
            if (coreRunning) {
                GnosisNative.stopCore()
                coreRunning = false
                LogBuffer.log("gnosis: core stopped")
            }
            fundingRequest = null
            destinations = emptyList(); session = null; wallet = null; startup = null; failure = null; counters = null
            set(Tunnel.State.DISCONNECTED, null)
        }
    }

    override fun stats(): Tunnel.Stats? = counters

    override fun addListener(listener: Tunnel.Listener) { listeners += listener }
    override fun removeListener(listener: Tunnel.Listener) { listeners -= listener }

    private fun find(wanted: String) = destinations.firstOrNull { it.address.equals(wanted, ignoreCase = true) || it.id == wanted }

    private fun disconnectCore() {
        if (coreRunning) LogBuffer.log("gnosis: disconnect -> ${short(GnosisNative.command(GnosisProtocol.DISCONNECT))}")
    }

    private fun propsFile() = File(dir, "gnosis.properties")

    private fun loadProps() = Properties().apply {
        val f = propsFile()
        require(f.exists()) { "missing ${f.path}" }
        f.inputStream().use { load(it) }
    }

    private fun saveProp(key: String, value: String) {
        val props = loadProps().apply { setProperty(key, value) }
        propsFile().outputStream().use { props.store(it, "Gnosis VPN device settings") }
    }

    @Synchronized
    private fun startCoreOnce(props: Properties) {
        if (coreRunning) return
        // The one gate for every start: prestart, connect, Always-on VPN, the tile.
        if (ExitMode.isOn(dir)) error("exit mode is on, the VPN is off")
        // The exit that was just turned off used the same node: never both at once.
        val app = context.applicationContext as? App
        val until = System.currentTimeMillis() + 60_000
        while (app?.exitProcessRuns() == true) {
            check(System.currentTimeMillis() < until) { "the exit is still stopping" }
            Thread.sleep(500)
            if (ExitMode.isOn(dir)) error("exit mode is on, the VPN is off")   // turned on again meanwhile
        }
        GnosisNative.loadError?.let { error("native core not available: $it") }
        // After an app update: the new APK's config and data files, before the core reads them.
        if (GnosisSetup.refreshIfUpdated(context)) (context.applicationContext as? App)?.refreshBootstrapState()
        // The lab block as the toggle wants it (LabExits.apply is idempotent): brought up to date when on,
        // and dropped when off or when no lab exits exist any more (LabExits.EXITS), also in a config
        // an older version wrote. Written back, so the developer screen's config matches the core's.
        val toml = File(dir, "gnosis.toml")
        val config = PrivateExit.apply(LabExits.apply(toml.readText(), LabExits.isOn(dir)), dir).also { if (it != toml.readText()) toml.writeText(it) }
        val data = File(dir, "gnosis").apply { mkdirs() }
        val cache = File(context.cacheDir, "gnosis").apply { mkdirs() }
        val level = LogLevel.get(context)
        LogBuffer.log("gnosis: starting core (${GnosisNative.version()}), log level ${level.name.lowercase()}")
        GnosisNative.initAndroid(context.applicationContext)
        GnosisNative.setLogFilter(level.coreFilter)
        val blokli = props.getProperty("blokli_url") ?: error("gnosis.properties has no blokli_url")
        val network = props.getProperty("network") ?: error("gnosis.properties has no network")
        // Read now, not from [props]: a mode switch saved the file after the caller loaded it.
        val mode = BootstrapMode.of(loadProps())
        if (mode != BootstrapMode.NORMAL) LogBuffer.log("gnosis: $mode mode")
        // A core stopped moments ago may still be shutting down: retry for a while.
        // The last status is the stopped core's: forget it, so Connect waits for the new
        // core's own "running".
        status = null
        var waited = 0
        while (true) {
            // Set before starting, so even an immediate core_error of the new core is matched.
            // Only this (synchronized) method starts cores, and a refused start uses no number.
            coreGeneration = GnosisNative.coreGeneration() + 1
            val err = GnosisNative.startCore(data.path, cache.path, config, blokli, network, mode) ?: break
            when (CoreStart.next(err, waited)) {
                CoreStart.Next.RETRY -> {}
                CoreStart.Next.FAIL -> throw startCoreError(err)
                CoreStart.Next.NEW_PROCESS -> {
                    LogBuffer.log("gnosis: the last node never stopped; restarting the app's process")
                    app?.restartProcess()
                    throw startCoreError(err)
                }
            }
            Thread.sleep(1_000)
            waited += 1_000
        }
        // Not if the new core already exited (an immediate core_error handled meanwhile).
        coreRunning = exitedGeneration != coreGeneration
        // The loops live as long as the process (the instance is a per-process singleton) and
        // idle while the core is stopped, so restarts never duplicate them.
        if (loopsStarted.compareAndSet(false, true)) {
            Thread(::eventLoop, "gnosis-events").apply { isDaemon = true }.start()
            Thread(::statusLoop, "gnosis-status").apply { isDaemon = true }.start()
        }
    }

    /** Polls the core's status: locations, funding needs, run-mode and connection changes. */
    private fun statusLoop() {
        val stuckConnect = StuckConnect()
        val deadCore = DeadCore()
        var lastRun = ""
        var lastConn = ""
        var lastConnType = ""
        var lastTrouble = false
        var lastDests = ""
        while (true) {
            if (!coreRunning) { Thread.sleep(2_000); continue }
            val raw = GnosisNative.command(GnosisProtocol.STATUS)
            val level = LogLevel.get(context)
            if (level != LogLevel.NORMAL) runCatching { File(context.cacheDir, "gnosis-status.json").writeText(raw) }
            val data = GnosisProtocol.statusData(raw)
            if (data != null) {
                status = data
                val runMode = GnosisProtocol.runMode(data) ?: "?"
                if (runMode != lastRun) { LogBuffer.log("gnosis: run mode $runMode"); lastRun = runMode }
                val funding = GnosisProtocol.fundingRequest(data)
                if (funding != null && funding != fundingRequest) {
                    LogBuffer.log("gnosis: FUNDING NEEDED for node ${funding.address}: ${funding.need}")
                }
                fundingRequest = funding
                val connObj = data.optJSONObject("connection")
                val conn = if (level != LogLevel.NORMAL) short(connObj?.toString() ?: "?", 400) else connObj?.optString("type") ?: "?"
                if (conn != lastConn) { LogBuffer.log("gnosis: connection $conn"); lastConn = conn }
                // The core gave up on an attempt (back to disconnected while the user still wants
                // the VPN and no Connect is being sent): say why instead of waiting forever.
                val connType = connObj?.optString("type") ?: ""
                // Only when the core also dropped its target: while it switches exits, opens a probe or
                // waits for a route it reports "disconnected" but keeps the target.
                val coreTarget = data.takeIf { it.has("target") && !it.isNull("target") }?.optString("target")
                if (GnosisProtocol.coreGaveUp(wantConnected, connectLoop, lastConnType, connType, coreTarget))
                    worker.execute { giveUp(target?.let { find(it) }?.health?.why ?: "The exit did not answer the connection attempt.") }
                lastConnType = connType
                if (stuckConnect.check(wantConnected && !connectLoop && GnosisProtocol.waitsOnReadyExit(data), android.os.SystemClock.elapsedRealtime())) {
                    val id = connObj!!.optString("destination")
                    worker.execute {
                        if (!wantConnected) return@execute   // disconnected meanwhile
                        val reply = GnosisProtocol.statusData(GnosisNative.command(GnosisProtocol.connect(id)))?.optString("type")
                        LogBuffer.log("gnosis: $id is ready but the core still waits: connect sent again -> $reply")
                    }
                }
                when (deadCore.check(wantConnected, connType == "connected", GnosisProtocol.exitUnreachable(data), ::hasInternet,
                    { asked -> GnosisProtocol.otherExitAnswered(data, asked) }, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis())) {
                    DeadCore.Action.NONE -> {}
                    DeadCore.Action.ASK -> {
                        val ids = GnosisProtocol.otherExits(data, 2)
                        LogBuffer.log("gnosis: the exit is unreachable although the phone has internet: checking other exits $ids")
                        // Off this thread: a core in trouble may answer commands slowly. The results come with the status.
                        ids.forEach { id -> Thread { GnosisNative.command(GnosisProtocol.quickProbe(id)) }.start() }
                    }
                    DeadCore.Action.RESTART -> {
                        LogBuffer.log("gnosis: no other exit answers either: restarting the core")
                        // Its core_stopped runs onCoreExit, which starts a new core and connects it again.
                        replacedGeneration = coreGeneration
                        GnosisNative.stopCore()
                    }
                }
                destinations = GnosisProtocol.destinations(data)
                startup = GnosisProtocol.startup(data)
                failure = GnosisProtocol.failure(data)
                chunkBytes = GnosisProtocol.chunkBytes(data)
                // the session names the exit by the core's id; the UI keys exits by address
                // Its counters (PIX, WireGuard) come from nerd_stats, asked only while there is a session.
                val current = GnosisProtocol.session(data)?.let { s -> s.copy(exitId = find(s.exitId)?.address ?: s.exitId) }
                val nerdStats = if (current != null && runMode == "running") GnosisNative.command(GnosisProtocol.NERD_STATS) else null
                session = if (current != null && nerdStats != null) GnosisProtocol.withCounters(current, nerdStats) else current
                // Diagnostics: when a stall or a reconnect starts, record what the core saw (the
                // connection with its stall and PIX state, and nerd_stats: WireGuard counters
                // history, SURBs). It goes to the log (and, in debug builds, the log relay).
                val trouble = connObj?.let { it.has("stall") && !it.isNull("stall") } == true || connType == "reconnecting"
                if (trouble && !lastTrouble) {
                    LogBuffer.log("gnosis: diagnostics connection=${short(connObj?.toString() ?: "?", 1500)}")
                    LogBuffer.log("gnosis: diagnostics nerd_stats=${short(GnosisNative.command(GnosisProtocol.NERD_STATS), 3000)}")
                }
                lastTrouble = trouble
                val now = System.currentTimeMillis()
                if (runMode == "running" && now >= balanceDue) {
                    GnosisProtocol.wallet(GnosisNative.command(GnosisProtocol.BALANCE))?.let { w ->
                        wallet = w.copy(
                            dataBytes = w.dataBytes ?: pricePerByte?.let { p -> w.traffic.divide(p, java.math.MathContext.DECIMAL64).toLong() },
                            bytesPerToken = pricePerByte?.let { p -> 1 / p.toDouble() },
                        )
                    }
                    balanceDue = now + 20_000
                }
                counters = nerdStats?.let { GnosisProtocol.rxTx(it) }?.let { (rx, tx) -> Tunnel.Stats(rx, tx, null) }
                val names = destinations.joinToString(", ") { it.toLocation().label }
                if (names != lastDests && names.isNotEmpty()) { LogBuffer.log("gnosis: ${destinations.size} locations: $names"); lastDests = names }
            }
            Thread.sleep(if (session != null || state != Tunnel.State.DISCONNECTED) 2_000 else 4_000)
        }
    }

    /** Retries Connect until the core accepts it, for the current [target]. */
    private fun connectWhenReady() {
        connectLoop = true
        try { connectLoopBody() } finally { connectLoop = false }
    }

    private fun connectLoopBody() {
        var waitedFor = ""
        // A core that exited ends the loop: onCoreExit queues its restart behind it on the worker.
        while (wantConnected && state == Tunnel.State.CONNECTING && coreRunning) {
            val wanted = target ?: return
            val runMode = status?.let { GnosisProtocol.runMode(it) }
            val id = find(wanted)?.id
            if (runMode == "running" && id != null) {
                val reply = GnosisNative.command(GnosisProtocol.connect(id))
                val type = GnosisProtocol.statusData(reply)?.optString("type") ?: "?"
                LogBuffer.log("gnosis: connect $id -> $type")
                if (type in GnosisProtocol.CONNECT_ACCEPTED) return
                LogBuffer.log("gnosis: connect reply ${short(reply, 600)}")
                // A refusal (unable to connect, or an error) is said at once instead of retried
                // forever; the user picks another exit or tries again (as gvpndows does).
                val why = GnosisProtocol.connectRefusal(reply)
                if (why != null) {
                    giveUp(find(wanted)?.health?.why?.takeIf { type == "unable_to_connect" } ?: why)
                    return
                }
            } else {
                val why = if (runMode != "running") "core is ${runMode ?: "starting"}" else "location $wanted not discovered yet"
                if (why != waitedFor) { LogBuffer.log("gnosis: waiting to connect: $why"); waitedFor = why }
            }
            Thread.sleep(3_000)
        }
    }

    /** A core start found no network: stay CONNECTING and say so while StartRetry waits. */
    private fun waitForNetwork(e: NoNetwork) {
        LogBuffer.log("gnosis: no network yet, retrying the core start (${e.message})")
        synchronized(intent) { if (wantConnected && state == Tunnel.State.CONNECTING) set(Tunnel.State.CONNECTING, "waiting for network") }
    }

    /** Ends a connect attempt the core refused or gave up on: idle, with [why] for the UI. */
    private fun giveUp(why: String) {
        LogBuffer.log("gnosis: connect ended without a connection: $why")
        lastError = why
        wantConnected = false
        closeTun(stopService = true)
        set(Tunnel.State.ERROR, why)
    }

    /** Core events (tun requests, start/stop) and the core's log lines for the screen. */
    private fun eventLoop() {
        while (true) {
            GnosisNative.pollLogs()?.lineSequence()?.forEach { LogBuffer.logCore(short(it, 400)) }
            val raw = GnosisNative.pollEvent()
            if (raw == null) { Thread.sleep(200); continue }
            val event = org.json.JSONObject(raw)
            if (LogLevel.get(context) != LogLevel.NORMAL) LogBuffer.log("gnosis event: ${short(raw, 300)}")
            when (event.optString("type")) {
                "setup_tunnel" -> setupTunnel(event)
                "teardown" -> {
                    // The tun is kept across the core's reconnects; it is closed on disconnect.
                    if (state == Tunnel.State.CONNECTED) set(Tunnel.State.CONNECTING, "core is reconnecting")
                }
                // A late event of an earlier core (after a quick stop and restart) must not
                // mark the current one as stopped.
                "core_error", "core_stopped" -> if (GnosisProtocol.ofCore(event, coreGeneration) && event.optLong("generation") != stoppedGeneration) {
                    onCoreExit(event.optLong("generation"), event.optString("error").takeIf { event.optString("type") == "core_error" })
                }
            }
        }
    }

    /**
     * The current core, [generation], exited ([error] from core_error, null for core_stopped).
     * Our own stopCore and disconnect clear [wantConnected] first, so that exit only goes idle; the
     * watchdog's ([DeadCore]) keeps it, so a new core follows.
     * Otherwise the core quit by itself, e.g. after its final connection error or a Blokli move:
     * like gvpndows' root, start a new one and connect it to the same target, keeping the tun
     * (traffic stays blocked), a bounded number of times.
     */
    private fun onCoreExit(generation: Long, error: String?) {
        exitedGeneration = generation   // first: startCoreOnce reads it before setting coreRunning
        coreRunning = false
        status = null; session = null; counters = null
        val connecting = wantConnected && (state == Tunnel.State.CONNECTING || state == Tunnel.State.CONNECTED)
        val replaced = generation == replacedGeneration
        val decision = CoreExit.decide(connecting, coreRestarts, replaced)
        LogBuffer.log("gnosis: core exited${error?.let { " with error: $it" } ?: ""} -> ${decision.name.lowercase()}")
        when (decision) {
            CoreExit.IDLE -> if (error != null) set(Tunnel.State.ERROR, error)
            CoreExit.GIVE_UP -> worker.execute {
                if (wantConnected) giveUp(error ?: "The Gnosis VPN core stopped ${CoreExit.MAX_RESTARTS} times without a connection.")
            }
            CoreExit.RESTART -> {
                coreRestarts = CoreExit.countAfter(coreRestarts, replaced)
                if (state == Tunnel.State.CONNECTED) set(Tunnel.State.CONNECTING, "core stopped, restarting it")
                // Behind a running connect loop, which ends now that coreRunning is false.
                worker.execute {
                    if (!wantConnected) return@execute   // the user disconnected meanwhile
                    try {
                        // Waits out "core already running"; retries without network (one restart).
                        if (!startRetry.run(::waitForNetwork) { startCoreOnce(loadProps()) }) return@execute
                        connectWhenReady()
                    } catch (e: Exception) {
                        giveUp("The Gnosis VPN core could not be restarted: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Answers the core's tun request. Same parameters as the current tun (an in-place reconnect):
     * hand over the same tun so open connections survive. Otherwise build the new tun first and
     * only then close the old one, so there is no moment without a VPN.
     */
    private fun setupTunnel(event: org.json.JSONObject) {
        val generation = event.optLong("generation", -2)
        if (!GnosisProtocol.ofCore(event, coreGeneration)) {
            LogBuffer.log("gnosis: ignoring a tun request of an earlier core ($generation)")
            return
        }
        val id = event.getLong("request_id")
        val address = event.getString("address")
        val mtu = event.getInt("mtu")
        val dns = GnosisProtocol.setupDns(event)
        val params = "$address|$mtu|${dns.orEmpty()}"
        // After a disconnect, give-up or shutdown began, the request is refused (tuns checks
        // wantConnected under the lock closeTun takes), so it cannot reopen the VPN.
        val refuse = {
            LogBuffer.log("gnosis: refusing a tun request: the VPN is no longer wanted")
            GnosisNative.tunReadyFor(generation, id, -1)
        }
        // Under the lock closeTun takes: the fd stays open while tunReadyFor borrows it (lib.rs),
        // and a later close's DISCONNECTED comes after this CONNECTED.
        val hand = { pfd: ParcelFileDescriptor, detail: String ->
            GnosisNative.tunReadyFor(generation, id, pfd.fd)?.let { error(it) }
            coreRestarts = 0
            set(Tunnel.State.CONNECTED, detail)
        }
        try {
            when (tuns.handSame(params) { hand(it, "reconnected in place, tun kept") }) {
                TunSlot.Answer.HANDED -> return
                TunSlot.Answer.REFUSED -> { refuse(); return }
                TunSlot.Answer.BUILD_NEW -> {}
            }
            val service = GnosisVpnService.obtain(context)
            val pfd = service.establish(address, mtu, dns) ?: throw NoVpnPermission()
            if (!tuns.install(pfd, params) { hand(it, "tun $address mtu $mtu") }) refuse()
        } catch (e: Exception) {
            LogBuffer.log("gnosis: tun setup failed: ${e.javaClass.simpleName}: ${e.message}")
            GnosisNative.tunReadyFor(generation, id, -1)
            if (!wantConnected) return
            if (TunFailure.of(e).keepsConnecting) {
                // Not ERROR: the core retries in place, and its final exit goes through onCoreExit.
                // Under the intent lock, so a disconnect since then keeps its DISCONNECTING.
                synchronized(intent) { if (wantConnected) set(Tunnel.State.CONNECTING, "tun setup failed, the core retries") }
            } else {
                giveUp("Android did not allow the VPN. Open the app and allow the VPN connection.")
                worker.execute { disconnectCore() }   // end the core's attempt too (off this event thread)
            }
        }
    }

    private fun closeTun(stopService: Boolean) {
        tuns.close()
        if (stopService) GnosisVpnService.stop(context)
    }

    private fun set(s: Tunnel.State, detail: String?) {
        state = s
        main.post { listeners.forEach { it.onStateChanged(s, detail) } }
    }

    private fun short(s: String, max: Int = 200) = if (s.length <= max) s else s.take(max) + "…(${s.length})"

    companion object {
        /** The Gnosis backend is used when its settings file exists. */
        fun isConfigured(context: Context) = File(context.noBackupFilesDir, "gnosis.properties").exists()
    }
}
