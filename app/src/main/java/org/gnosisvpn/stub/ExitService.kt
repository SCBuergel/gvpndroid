package org.gnosisvpn.stub

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.gnosisvpn.stub.ui.wx

/**
 * Runs the exit (exit mode, [ExitMode]) in the `:exit` process, as a foreground service: Android blocks the network of a
 * background app without one. The process is the exit's lifetime: hoprd saves its state on SIGTERM and dies of it, so a stop
 * ends the process, and a failed exit is started again in a new one.
 */
class ExitService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var locks: () -> Unit = {}
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()   // first: startForegroundService requires it even when we stop at once
        if (!ExitMode.isOn(noBackupFilesDir)) { end(); return START_NOT_STICKY }
        // Turned on again while this process still ends: the node starts once per process. Android starts the service anew
        // in the next one (START_STICKY).
        if (!started && !ending) { started = true; holdAwake(); Thread(::serve, "exit").start(); handler.post(refresh) }
        return START_STICKY
    }

    private fun serve() {
        val home = ExitMode.home(noBackupFilesDir)
        val why = ExitNative.loadError
        if (why != null) Log.e(TAG, "exit not available: $why")
        else {
            ExitNative.init(applicationContext)
            ExitNative.run(home.path, java.io.File(home, "proving").path)
        }
        // The node starts once per process. A new process tries again: the cause may be a missing network.
        handler.postDelayed({ if (ExitMode.isOn(noBackupFilesDir)) android.os.Process.killProcess(android.os.Process.myPid()) else end() }, RETRY_MS)
    }

    /** Turned off: the notification goes first, then the process, through the node's own shutdown. */
    private fun end() {
        ending = true
        handler.removeCallbacks(refresh)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        locks(); locks = {}
        // The process always ends: the VPN client waits for that (GnosisTunnel.startCoreOnce). Also one that never served
        // (Android restarts a crashed service later, maybe after exit mode was turned off), and one whose shutdown hangs.
        if (started && ExitNative.loadError == null) ExitNative.stop()
        Thread { Thread.sleep(if (started) STOP_MS else 500); android.os.Process.killProcess(android.os.Process.myPid()) }.start()
    }

    /** An exit must answer while the screen is off. */
    private fun holdAwake() {
        val cpu = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gnosisvpn:exit")
        @Suppress("DEPRECATION")
        val wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "gnosisvpn:exit")
        cpu.acquire(); wifi.acquire()
        locks = { cpu.release(); wifi.release() }
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!ExitMode.isOn(noBackupFilesDir)) return end()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    private fun goForeground() {
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, notification())
    }

    private fun notification(): Notification {
        val s = ExitMode.status(noBackupFilesDir)
        val open = PendingIntent.getActivity(this, 0, Intent(this, org.gnosisvpn.stub.ui.UiActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, TunnelService.CHANNEL)
            .setSmallIcon(R.drawable.ic_owl).setColor(getColor(R.color.brand_pink))
            .setContentTitle("Exit mode is on")
            .setContentText(when (s.state) {
                "running" -> "${s.connected} of ${s.slots} clients connected" + (s.money?.let { " · ${wx(it.earned)} earned" } ?: "")
                "failed" -> "Not running: ${s.error}"
                else -> "Starting…"
            })
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE).build()
    }

    companion object {
        private const val TAG = "gvpnexit"
        /** This process is on its way out; a new instance of the service in it must not start the node again. */
        @Volatile private var ending = false
        private const val NOTIFICATION_ID = 2
        private const val REFRESH_MS = 5_000L
        private const val RETRY_MS = 30_000L
        private const val STOP_MS = 20_000L

        /** Starts the exit if exit mode is on; a running one that was turned off ends itself within [REFRESH_MS]. */
        fun start(ctx: Context) {
            if (ExitMode.isOn(ctx.noBackupFilesDir)) ctx.startForegroundService(Intent(ctx, ExitService::class.java))
        }
    }
}
