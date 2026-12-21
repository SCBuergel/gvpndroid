package org.gnosisvpn.stub

import org.json.JSONObject

/**
 * The JSON contract with the Rust core (rust/gnosis_vpn-android): commands are the client's
 * `WorkerCommand` (serde tag "type", snake_case), replies its `Response`. Pure functions, so the
 * unit tests can check them against rust/gnosis_vpn-android/tests/protocol.json, which the Rust
 * tests check against the real client types.
 */
object GnosisProtocol {
    const val STATUS = """{"type":"status"}"""
    const val DISCONNECT = """{"type":"disconnect"}"""
    const val BALANCE = """{"type":"balance"}"""
    const val NERD_STATS = """{"type":"nerd_stats"}"""
    const val PROBING_BOOST = """{"type":"probing_boost"}"""

    /** One short check of an exit, whose result is in its route_health.quick_probe; opens no paid session. */
    fun quickProbe(destinationId: String): String = JSONObject().put("type", "quick_probe").put("destination", destinationId).toString()

    fun connect(destinationId: String): String = JSONObject().put("type", "connect").put("destination", destinationId).toString()

    /**
     * Whether a core event (setup_tunnel, core_stopped, core_error) comes from the core of
     * [generation]: a late event of an earlier core must not steer the current one.
     */
    fun ofCore(event: JSONObject, generation: Long): Boolean = event.optLong("generation", -2) == generation

    /** Connect reply types meaning "accepted, the tunnel will follow". */
    val CONNECT_ACCEPTED = setOf("connecting", "already_connected", "waiting_to_connect")

    /** An exit as the core reports it; [id] is the core's per-run destination id. */
    data class Destination(val id: String, val address: String, val name: String, val place: String, val health: Tunnel.ExitHealth? = null) {
        /** For the UI: keyed by the exit address, which stays the same across app starts. */
        fun toLocation() = Tunnel.Location(address, name, place, health)
    }

    /** The `data` object of a status reply, or null if [reply] is an error. */
    fun statusData(reply: String): JSONObject? = runCatching { JSONObject(reply).getJSONObject("data") }.getOrNull()

    fun runMode(data: JSONObject): String? = data.optJSONObject("run_mode")?.optString("type")

    /** Exits from a status `data` object, sorted by name. */
    fun destinations(data: JSONObject): List<Destination> {
        val arr = data.optJSONArray("destinations") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val d = arr.getJSONObject(i).let { it.optJSONObject("destination") ?: it }
            val meta = d.optJSONObject("meta")
            val other = meta?.optJSONObject("other")
            val geo = d.optJSONObject("geo")
            // optString reads a JSON null as the text "null" (a config-pinned exit has meta.name null).
            val place = listOfNotNull(
                other?.let { str(it, "location") },
                other?.let { str(it, "flag") } ?: geo?.let { str(it, "country") },
            ).joinToString(", ")
            val name = meta?.let { str(it, "name") } ?: d.optString("id")
            val cc = geo?.optString("country")?.takeIf { it.length == 2 }
            Destination(d.optString("id"), d.optString("address"), name, place, health(arr.getJSONObject(i).optJSONObject("route_health"), cc))
        }.sortedBy { it.name }
    }

    /** An exit's route health and last quick check (DestinationStatus.route_health). */
    fun health(rh: JSONObject?, countryCode: String?): Tunnel.ExitHealth {
        if (rh == null) return Tunnel.ExitHealth(countryCode)
        val state = rh.optJSONObject("state")?.optString("type")
        val qp = rh.optJSONObject("quick_probe")
        // IPC v11: a running quick check keeps its last result in quick_probe and is told by quick_probing_since.
        val check = qp?.takeIf { it.optString("type") == "checked" }
        val load = check?.optJSONObject("load")
        val slots = load?.optJSONObject("slots")
        val avg = load?.optJSONObject("load_avg")
        val nproc = avg?.optInt("nproc", 0) ?: 0
        return Tunnel.ExitHealth(
            countryCode = countryCode,
            reachable = state != null && state !in NO_ROUTE,
            unrecoverable = state in UNUSABLE,
            pingMs = check?.takeIf { it.has("status_rtt") }?.optLong("status_rtt")?.toInt(),
            checkedAtMs = check?.optLong("checked_at")?.takeIf { it > 0 },
            slotsTotal = slots?.optInt("total"),
            slotsFree = slots?.optInt("available"),
            load = if (avg != null && nproc > 0) avg.optDouble("one") / nproc else null,
            quality = score(rh)?.let { it / 100.0 },
            checking = rh.has("quick_probing_since") && !rh.isNull("quick_probing_since"),
            problem = rh.optString("last_error").takeIf { it.isNotEmpty() && it != "null" }
                ?: qp?.takeIf { it.optString("type") == "failed" }?.optString("error"),
            why = if (state in BLOCKED || state == null) whyNot(rh) else null,
        )
    }

    /** The core's quality score of an exit, 0-100 on an absolute scale (IPC v11); null in a phase that can't lead to a connect. */
    private fun score(rh: JSONObject): Int? =
        rh.optJSONObject("quality")?.takeIf { it.has("score") && !it.isNull("score") }?.optInt("score")

    /**
     * RouteHealthState (IPC v11): one phase per exit, on the way to a connect: not_allowed, no_route,
     * routable (a path, no probe session), probing, check_failed, incompatible, full, ready. The core
     * takes a connect in every phase but [UNUSABLE] and opens the probe it needs by itself.
     */
    private val UNUSABLE = setOf("not_allowed", "incompatible")
    private val NO_ROUTE = UNUSABLE + "no_route"
    private val BLOCKED = NO_ROUTE + "full"

    /**
     * Why an exit can't be reached, in words, from its route health: the full DestinationStatus
     * route_health (state, walked_at, quality, last_error, quick_probe) or just a RouteHealthState (a connect
     * reply). The same wording as gvpndows.
     */
    fun whyNot(rh: JSONObject?): String {
        val st = rh?.optJSONObject("state") ?: rh?.takeIf { it.has("type") }
        fun str(o: JSONObject?, k: String) = o?.optString(k)?.takeIf { it.isNotEmpty() && it != "null" }
        val qp = rh?.optJSONObject("quick_probe")
        val text = when (st?.optString("type")) {
            "not_allowed" -> "This exit needs a route type the app does not allow."
            "incompatible" -> "This exit runs a version this app cannot talk to."
            "full" -> "This exit has no free slot right now."
            "check_failed" -> return "The exit did not answer its check: ${str(st, "error") ?: "no reason given"}."
            // IPC v5 no longer says why there is no path; walked_at null means no route search ran yet.
            "no_route" -> if (rh?.has("walked_at") == true && rh.isNull("walked_at")) "The app is still looking for a route to this exit."
                else "There is no route to this exit right now."
            else -> "The exit did not answer the connection attempt."
        }
        val last = str(rh, "last_error") ?: str(qp, "error")
        return if (last != null) "$text Last error: $last" else text
    }

    /**
     * The core gave up on a connect attempt: the user still wants the VPN, no Connect is being
     * sent, the connection fell from connecting/reconnecting to disconnected, and the core has no
     * target any more. While it switches exits, probes or waits for a route it keeps the target.
     */
    fun coreGaveUp(wantConnected: Boolean, connectLoop: Boolean, before: String, now: String, coreTarget: String?): Boolean =
        wantConnected && !connectLoop && now == "disconnected" && before in setOf("connecting", "reconnecting") && coreTarget.isNullOrEmpty()

    /**
     * Why the core refused a connect, in words, or null when it took it (connecting, waiting,
     * already connected) or never got it: the bridge marks those errors "transient" (a core not
     * up yet, exiting, or too slow; tests/protocol.json bridge_errors), and the connect loop
     * tries again or ends when the core exits, so its restart decides.
     */
    fun connectRefusal(reply: String?): String? {
        if (reply.isNullOrEmpty()) return "The Gnosis VPN core did not answer."
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return null
        str(o, "error")?.let { return it.takeUnless { o.optBoolean("transient") } }
        val d = statusData(reply) ?: o
        return if (d.optString("type") == "unable_to_connect") whyNot(d.optJSONObject("route_health")) else null
    }

    /**
     * The DNS servers a setup_tunnel event asks for (comma-separated), or null when the core sets
     * none: its dns is an Option, sent as JSON null, which Android's optString reads as "null".
     */
    fun setupDns(event: JSONObject): String? = str(event, "dns")

    /** The servers for the tun: the core's list, or [DEFAULT_DNS] when it gave none. */
    fun dnsServers(dns: String?): List<String> =
        dns?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty().ifEmpty { listOf(DEFAULT_DNS) }

    const val DEFAULT_DNS = "9.9.9.9"

    private fun str(o: JSONObject, k: String) = o.takeIf { it.has(k) && !it.isNull(k) }?.optString(k)?.takeIf { it.isNotEmpty() }

    /**
     * The connect steps as people see them (IPC v6 ConnectStep), in order, ending with connected.
     * The core holds user traffic from "opening_tunnel" until the exit has seen the payment
     * (paying, then verifying): the tun exists then, but only the core's pings to the gateway pass.
     */
    val CONNECT_STEPS = listOf(
        "checking_exit" to "Checking the exit", "securing" to "Securing the connection", "opening_tunnel" to "Opening the tunnel",
        "paying" to "Paying the exit", "verifying" to "Checking the tunnel", "connected" to "Connected",
    )

    /** ConnectPhase to step, for a reconnect the core reports without a step. */
    private val PHASE_STEP = mapOf(
        "init" to "checking_exit", "killswitch_lockdown" to "securing",
        "generating_wg" to "securing", "register_wg" to "securing", "opening_ping" to "opening_tunnel",
        "establish_wg_tunnel" to "opening_tunnel", "awaiting_payment" to "paying", "verify_ping" to "verifying",
    )

    /** Phases in which the tunnel already carries user traffic: the core only tunes the session. */
    private val CARRYING = setOf("adjust_to_main", "connection_established")

    /**
     * What holds a connect up (IPC v9 ConnectIssue: kind with its reason, and attempts in a row),
     * said for people; null while it progresses. The core keeps retrying by itself. The issue's
     * `message` is the raw error, which the core already writes to its log, so it is not shown here.
     *
     * A gateway ping without a reply (`tunnel_unverified`) is expected while paying: under strict
     * prepay the exit answers only once it has seen the deposit, which took up to a minute on the
     * phone (2026-12-04, "The tunnel doesn't answer yet" 17 s into a connect). It is not shown in
     * the paying step, and in the checking step only after [UNVERIFIED_SHOWN_AT] pings in a row.
     */
    fun connectIssue(o: JSONObject?, step: String? = null): String? {
        o ?: return null
        val kind = o.optJSONObject("kind")
        if (kind?.optString("type") == "tunnel_unverified" && (step == "paying" || o.optInt("attempts", 0) < UNVERIFIED_SHOWN_AT)) return null
        val reason = kind?.optJSONObject("reason")?.optString("type")
        val text = when (kind?.optString("type")) {
            "peers_unavailable" -> "Can’t get the list of nodes right now."
            "exit_unreachable" -> "Can’t reach the exit right now."
            "payment_route_unavailable" -> "The exit doesn’t open the route to the payment service."
            "registration_failed" -> when (reason) {
                "timeout", "connection_reset" -> "The exit didn’t answer the registration."
                "not_found" -> "The exit doesn’t know this connection."
                "local_listener_unreachable" -> "The registration couldn’t leave this phone."
                else -> "The exit didn’t accept the registration."
            }
            "internal" -> "Something on this phone went wrong setting up the tunnel."
            "payment_failed" -> "The payment didn’t go through."
            "insufficient_funds" -> return "Not enough funds to pay this exit. Top up your wallet, or pick another exit."
            "tunnel_unverified" -> "The tunnel doesn’t answer yet."
            else -> "This is taking longer than usual."
        }
        val attempts = o.optInt("attempts", 0)
        return if (attempts > 1) "$text Retrying (attempt $attempts)." else "$text Retrying."
    }

    const val UNVERIFIED_SHOWN_AT = 3
    const val PAYMENT_SENT = "Payment sent, waiting for the exit to see it"

    /** The session from a status `data` object (connection), or null while disconnected. */
    fun session(data: JSONObject): Tunnel.Session? {
        val c = data.optJSONObject("connection") ?: return null
        val type = c.optString("type")
        if (type == "disconnected" || type.isEmpty()) return null
        val phase = c.optJSONObject("phase")?.optString("type")
        val carrying = type == "connected" || (type == "connecting" && phase in CARRYING)
        val stepObj = c.optJSONObject("step")
        val stepType = if (carrying) "connected" else stepObj?.optString("type") ?: PHASE_STEP[phase]
        val idx = CONNECT_STEPS.indexOfFirst { it.first == stepType }.takeIf { it >= 0 }
        val name = when {
            stepType == "paying" && stepObj?.optJSONObject("payment")?.optString("type") == "sent" -> PAYMENT_SENT
            else -> idx?.let { CONNECT_STEPS[it].second }
        }
        val pix = c.optJSONObject("pix")
        val stall = c.optJSONObject("stall")
        return Tunnel.Session(
            exitId = c.optString("destination"), sinceMs = c.optLong("since"),
            step = idx, steps = CONNECT_STEPS.size, stepName = name,
            issue = if (carrying) null else connectIssue(c.optJSONObject("issue"), stepType) ?: fullExit(data, c.optString("destination"), stepType),
            pingMs = long(c, "tunnel_ping_rtt")?.toInt(),
            chunkBytes = long(pix, "chunk_bytes"), bytesLeft = long(pix, "bytes_left"),
            bytesBought = long(pix, "bytes_bought"),
            payment = when (pix?.optJSONObject("phase")?.optString("type")) {
                "free" -> Tunnel.Payment.FREE; "payment_pending" -> Tunnel.Payment.PENDING
                "payment_failed" -> Tunnel.Payment.FAILED; "funded" -> Tunnel.Payment.FUNDED; else -> null
            },
            stalled = stall != null, awaitingPayment = stall != null && !stall.isNull("awaiting_payment_since") && stall.has("awaiting_payment_since"),
            reconnecting = type == "reconnecting",
        )
    }

    /** The core waits in "checking the exit", without an issue, while the exit has no free slot (IPC v10, v11). */
    private fun fullExit(data: JSONObject, id: String, step: String?): String? {
        if (step != "checking_exit") return null
        return if (healthPhase(data, id) == "full") "This exit is full. Waiting for a free slot; you can also pick another exit." else null
    }

    /** The route-health phase of destination [id] in a status `data` object. */
    private fun healthPhase(data: JSONObject, id: String): String? {
        val arr = data.optJSONArray("destinations") ?: return null
        val d = (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { it.optJSONObject("destination")?.optString("id") == id }
        return d?.optJSONObject("route_health")?.optJSONObject("state")?.optString("type")
    }

    /**
     * The core still checks the exit of a connect although that exit is ready, and reports no issue
     * ([StuckConnect]). Not while reconnecting: a connect sent then drops the paid session the core resumes,
     * and a resuming core goes on over a full exit, so it is not stuck this way.
     */
    fun waitsOnReadyExit(data: JSONObject): Boolean {
        val c = data.optJSONObject("connection") ?: return false
        return c.optString("type") == "connecting" && c.optJSONObject("step")?.optString("type") == "checking_exit" && c.optJSONObject("issue") == null &&
            healthPhase(data, c.optString("destination")) == "ready"
    }

    /** The core can't reach the exit at all and keeps retrying, as opposed to a full exit or a payment ([DeadCore]). */
    fun exitUnreachable(data: JSONObject): Boolean {
        val c = data.optJSONObject("connection") ?: return false
        return c.optString("type") in setOf("connecting", "reconnecting") &&
            c.optJSONObject("issue")?.optJSONObject("kind")?.optString("type") in setOf("exit_unreachable", "registration_failed", "peers_unavailable")
    }

    /** Every destination but the connection's, with its route_health. */
    private fun others(data: JSONObject): List<Pair<String, JSONObject>> {
        val current = data.optJSONObject("connection")?.optString("destination")
        val arr = data.optJSONArray("destinations") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.mapNotNull { d ->
            val id = d.optJSONObject("destination")?.optString("id")
            val rh = d.optJSONObject("route_health")
            if (id.isNullOrEmpty() || id == current || rh == null) null else id to rh
        }
    }

    /** Up to [max] other exits with a route, the best first, to ask whether the node still works ([DeadCore]). */
    fun otherExits(data: JSONObject, max: Int): List<String> = others(data)
        .filter { (_, rh) -> rh.optJSONObject("state")?.optString("type") !in NO_ROUTE }
        .sortedByDescending { (_, rh) -> score(rh) ?: 0 }.take(max).map { it.first }

    /** Whether another exit answered a quick check since [sinceMs] (wall clock). */
    fun otherExitAnswered(data: JSONObject, sinceMs: Long): Boolean = others(data).any { (_, rh) ->
        rh.optJSONObject("quick_probe")?.let { it.optString("type") == "checked" && it.optLong("checked_at") >= sinceMs } == true
    }

    private fun long(o: JSONObject?, k: String) = o?.takeIf { it.has(k) && !it.isNull(k) }?.optLong(k)

    /** [s] with the session's PIX counters, which the core reports in nerd_stats since IPC v8. */
    fun withCounters(s: Tunnel.Session, nerdStats: String): Tunnel.Session {
        val pix = statusData(nerdStats)?.optJSONObject("conn")?.optJSONObject("pix") ?: return s
        return s.copy(bytesSpent = long(pix, "bytes_spent"), cost = str(pix, "cost")?.let { token(it) }, emptyInSec = long(pix, "empty_in")?.let { it / 1000 })
    }

    /** The start-up steps (run mode and warmup stage), for the progress bar. */
    private val STARTUP = listOf(
        "init" to "Starting", "deploying_safe" to "Setting up your node’s Safe", "initializing" to "Starting",
        "validating_config" to "Checking the configuration", "identifying_node" to "Identifying your node",
        "connecting_blockchain" to "Connecting to Gnosis Chain", "creating_node" to "Creating your node", "starting_node" to "Starting your node",
        "uninitialized" to "Starting your node", "waiting_for_funds" to "Waiting for funds", "checking_balance" to "Checking your balance",
        "validating_network_config" to "Checking the network", "checking_onchain_address" to "Checking your node on-chain",
        "registering_safe" to "Registering your Safe", "announcing_node" to "Announcing your node", "awaiting_key_binding" to "Binding your keys",
        "initializing_services" to "Looking for other node runners", "ready" to "Determining available routes", "running" to "Determining available routes",
    )

    /** Start-up progress from a status `data` object, or null once running (or while waiting for funds). */
    fun startup(data: JSONObject): Tunnel.Startup? {
        val mode = data.optJSONObject("run_mode") ?: return null
        val key = when (val t = mode.optString("type")) {
            "warmup" -> mode.optJSONObject("stage")?.optString("type") ?: "initializing"
            "running", "preparing_safe" -> return null
            "not_running", "shutdown", "restarting" -> "init"
            else -> t
        }
        val i = STARTUP.indexOfFirst { it.first == key }.coerceAtLeast(0)
        return Tunnel.Startup(i, STARTUP.size, STARTUP[i].second, issue(mode.optJSONObject("issue")))
    }

    /**
     * A start-up step that keeps failing (IPC v2 StartupIssue: kind, message, since), said for
     * people; null when there is none. The core keeps retrying by itself.
     */
    fun issue(o: JSONObject?): String? {
        o ?: return null
        return when (o.optJSONObject("kind")?.optString("type")) {
            "unreachable" -> "Can’t reach Gnosis Chain. Check your internet connection; retrying."
            "service_unavailable" -> "The Gnosis Chain service is busy. Retrying."
            "incompatible" -> "This version of Gnosis VPN needs an update."
            else -> o.optString("message").takeIf { it.isNotEmpty() }?.let { "Start-up problem: $it. Retrying." } ?: "Start-up problem. Retrying."
        }
    }

    /** A failure the core reports while running (the node failed), or null. */
    fun failure(data: JSONObject): String? {
        val mode = data.optJSONObject("run_mode") ?: return null
        val hs = mode.optJSONObject("hopr_status")?.optString("type")
        if (mode.optString("type") == "running" && hs == "failed") return "Your node stopped"
        if (mode.optString("type") == "warmup" && mode.optJSONObject("stage")?.optString("type") == "failed") return "Your node could not start"
        return null
    }

    /** Wallet from a balance reply (BalanceResponse::Available), or null. */
    fun wallet(reply: String): Tunnel.Wallet? {
        val d = statusData(reply)?.takeIf { it.optString("type") == "available" } ?: return null
        val fs = d.optJSONObject("funding_status")
        fun level(k: String) = when (fs?.optJSONObject(k)?.optString("type")) { "low" -> Tunnel.Level.LOW; "empty" -> Tunnel.Level.EMPTY; else -> Tunnel.Level.GOOD }
        fun opt(o: JSONObject?, k: String) = o?.takeIf { it.has(k) && !it.isNull(k) }?.optString(k)?.let { token(it) }
        return Tunnel.Wallet(
            address = d.optJSONObject("info")?.optString("node_address") ?: "",
            traffic = token(d.optString("safe")), gas = token(d.optString("node")),
            trafficLevel = level("traffic"), gasLevel = level("gas"),
            trafficDeficit = opt(fs, "wxhopr_deficit"), gasDeficit = opt(fs, "xdai_deficit"),
            // The core's data figure: all wxHOPR beyond the Activation Fee (kept_from_data) at the PIX price (IPC v11);
            // without a price (zero) the core reports 0, which is no figure.
            dataBytes = d.optJSONObject("capacity_allocations")?.optJSONObject("exit_traffic")
                ?.takeIf { token(it.optString("price_per_byte")).signum() > 0 }?.let { long(it, "total_bytes_at_pix_price") },
            inChannels = d.optJSONObject("capacity_allocations")?.optJSONObject("peer_allocations")?.let { p ->
                p.keys().asSequence().map { token(p.getJSONObject(it).optString("stake")) }.fold(java.math.BigDecimal.ZERO, java.math.BigDecimal::add)
            },
        )
    }

    /** WireGuard counters from a nerd_stats reply: rx, tx bytes. */
    fun rxTx(reply: String): Pair<Long, Long>? {
        val cur = statusData(reply)?.optJSONObject("conn")?.optJSONObject("wg_stats")?.optJSONObject("current") ?: return null
        return cur.optLong("rx_bytes") to cur.optLong("tx_bytes")
    }

    fun chunkBytes(data: JSONObject): Long? = data.takeIf { it.has("pix_chunk_bytes") && !it.isNull("pix_chunk_bytes") }?.optLong("pix_chunk_bytes")

    /** Recently used exits (destination ids), newest first. */
    fun recent(data: JSONObject): List<String> = data.optJSONArray("recent")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()

    /** pix_strategy.price_per_byte from the client config ("9 000 000 000 wei wxHOPR"), in whole wxHOPR. */
    fun pricePerByte(config: String): java.math.BigDecimal? {
        val m = Regex("""price_per_byte\s*=\s*"([0-9 _]+)\s*wei""").find(config) ?: return null
        return m.groupValues[1].replace(" ", "").replace("_", "").toBigDecimalOrNull()?.movePointLeft(18)?.takeIf { it.signum() > 0 }
    }

    fun token(wei: String?): java.math.BigDecimal = wei?.toBigDecimalOrNull()?.movePointLeft(18) ?: java.math.BigDecimal.ZERO

    /** What a node in run mode preparing_safe waits for, or null in any other run mode. */
    fun fundingRequest(data: JSONObject): Tunnel.FundingRequest? {
        val mode = data.optJSONObject("run_mode") ?: return null
        if (mode.optString("type") != "preparing_safe") return null
        val rec = mode.optJSONObject("balance_recommendation")
        val need = "${tokens(rec?.optString("wxhopr"))} wxHOPR + ${tokens(rec?.optString("xdai"))} xDAI"
        return Tunnel.FundingRequest(mode.optString("node_address"), need)
    }

    /** Wei (18 decimals) as a plain decimal string. */
    fun tokens(wei: String?): String =
        wei?.toBigDecimalOrNull()?.movePointLeft(18)?.stripTrailingZeros()?.toPlainString() ?: "?"
}
