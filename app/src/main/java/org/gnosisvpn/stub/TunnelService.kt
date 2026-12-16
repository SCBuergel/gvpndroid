package org.gnosisvpn.stub

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.gnosisvpn.stub.ui.ongoingNote

/**
 * Foreground service that owns the tunnel's lifetime and shows the persistent notification.
 * The actual VpnService is the library's GoBackend.VpnService; this service keeps the
 * process prioritised and gives the user a visible Disconnect action.
 */
class TunnelService : Service() {
    private val tunnel get() = App.instance.tunnel

    // Decides on the tunnel's state now, not the posted one: a connect may have followed it.
    private val listener = Tunnel.Listener { posted, _ ->
        val now = stateNow(subscription?.tunnel, posted)
        if (serviceStops(now)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else notify(now)
    }

    /** On the tunnel of onCreate: App.tunnel may be another one by onDestroy. */
    private var subscription: Subscription? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        subscription = Subscription(tunnel, listener)
    }

    override fun onDestroy() {
        running = false
        subscription?.cancel(); subscription = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()   // first: startForegroundService requires it even when we stop at once
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val exitMode = ExitMode.isOn(noBackupFilesDir)   // no VPN then, whoever asks
        if (exitMode) LogBuffer.log("exit mode is on: no VPN")
        val owns = !exitMode && runTunnelCommand(intent?.action, tunnel, prefs.getBoolean(WANTED, false)) {
            prefs.edit().putBoolean(WANTED, it).commit()   // read back by a restart after a kill
        }
        if (!owns) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun goForeground() {
        val n = build(tunnel.state)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, n)
            }
        } catch (e: Exception) {
            // E.g. background start restrictions; the VpnService itself keeps running regardless.
            LogBuffer.log("could not start foreground service: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun notify(state: Tunnel.State) {
        getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION_ID, build(state))
    }

    private fun build(state: Tunnel.State): Notification = build(this, state)

    companion object {
        @Volatile private var running = false

        /** The ongoing notification: what the app shows about the connection, with its actions. */
        fun build(ctx: Context, state: Tunnel.State): Notification {
            val note = runCatching { App.instance.engine.ongoingNote() }.getOrNull()
            val open = PendingIntent.getActivity(ctx, 0,
                Intent(ctx, org.gnosisvpn.stub.ui.UiActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val b = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_owl).setColor(ctx.getColor(R.color.brand_pink))
                .setContentTitle(note?.title ?: if (state == Tunnel.State.CONNECTED) "Connected" else "Gnosis VPN")
                .setContentText(note?.body ?: "Connecting…")
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
            val acts = note?.acts ?: listOf("Disconnect" to "disconnect")
            acts.forEachIndexed { i, (label, a) ->
                val pi = org.gnosisvpn.stub.ui.Notifier.actionIntent(ctx, "ongoing", a, 50 + i)
                b.addAction(Notification.Action.Builder(null, label, pi).build())
            }
            return b.build()
        }

        /** Re-posts the ongoing notification after the app's view of the connection changed. */
        fun refresh(ctx: Context) {
            if (!running) return
            runCatching { ctx.getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION_ID, build(ctx, App.instance.tunnel.state)) }
        }

        const val CHANNEL = "vpn"
        const val NOTIFICATION_ID = 1
        const val ACTION_CONNECT = "org.gnosisvpn.stub.CONNECT"
        const val ACTION_DISCONNECT = "org.gnosisvpn.stub.DISCONNECT"
        private const val PREFS = "tunnel_service"
        private const val WANTED = "wanted"

        fun start(context: Context, action: String) {
            val i = Intent(context, TunnelService::class.java).setAction(action)
            try {
                context.startForegroundService(i)
            } catch (e: Exception) {
                LogBuffer.log("could not start tunnel service: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
}

/** [listener] added to [tunnel]; [cancel] removes it from that same tunnel. */
internal class Subscription(val tunnel: Tunnel, private val listener: Tunnel.Listener) {
    init { tunnel.addListener(listener) }
    fun cancel() = tunnel.removeListener(listener)
}

/** The state a posted change is judged by: the [tunnel]'s current one ([posted] once it is gone). */
internal fun stateNow(tunnel: Tunnel?, posted: Tunnel.State) = tunnel?.state ?: posted

/** Whether TunnelService stops on a state change, judged by the tunnel's [current] state. */
internal fun serviceStops(current: Tunnel.State) = current == Tunnel.State.DISCONNECTED || current == Tunnel.State.ERROR
