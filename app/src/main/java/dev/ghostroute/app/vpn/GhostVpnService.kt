package dev.ghostroute.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import dev.ghostroute.app.GhostApp
import dev.ghostroute.app.R
import dev.ghostroute.app.core.TunnelMode
import dev.ghostroute.app.data.ProfileStore
import dev.ghostroute.app.net.RotationController
import dev.ghostroute.app.net.VpnBridge
import dev.ghostroute.app.ui.MainActivity
import java.net.Socket

/**
 * VpnService hosting the userspace relay. Two modes:
 *  - CONTAINER_ONLY: only this app's own sockets enter the tun device (split tunnel). Nothing
 *    else on the phone changes behaviour.
 *  - FULL_DEVICE: everything on the device is routed through the exit.
 *
 * Every socket opened by the relay is protect()ed so the tunnel never feeds itself.
 */
class GhostVpnService : VpnService() {

    companion object {
        const val ACTION_START = "dev.ghostroute.app.action.START"
        const val ACTION_STOP = "dev.ghostroute.app.action.STOP"
        const val EXTRA_MODE = "mode"

        private const val CHANNEL_ID = "ghostroute_tunnel"
        private const val NOTIFICATION_ID = 1001

        @Volatile var running: Boolean = false
            private set

        fun start(context: Context, mode: TunnelMode) {
            val intent = Intent(context, GhostVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, GhostVpnService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }

    private lateinit var store: ProfileStore
    private var tun: ParcelFileDescriptor? = null
    private var engine: TunEngine? = null
    private var engineThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        store = ProfileStore(applicationContext)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val mode = runCatching {
                    TunnelMode.valueOf(intent?.getStringExtra(EXTRA_MODE) ?: store.tunnelMode.name)
                }.getOrDefault(store.tunnelMode)
                startForeground(NOTIFICATION_ID, buildNotification("Connecting tunnel..."))
                startTunnel(mode)
            }
        }
        return START_STICKY
    }

    private fun startTunnel(mode: TunnelMode) {
        stopTunnel()
        try {
            val builder = Builder()
                .setSession("GhostRoute")
                .setMtu(1500)
                .addAddress("10.66.0.2", 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("10.66.0.1")
                .allowFamily(OsConstants.AF_INET) // block IPv6 so it cannot leak around the tunnel
                .setBlocking(true)

            if (mode == TunnelMode.CONTAINER_ONLY) {
                builder.addAllowedApplication(packageName)
            }

            val configureIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setConfigureIntent(configureIntent)

            val fd = builder.establish() ?: throw IllegalStateException("establish() returned null")
            tun = fd
            VpnBridge.protect = { socket -> runCatching { protect(socket) } }
            VpnBridge.tunnelUp = true

            val eng = TunEngine(
                tunFd = fd.fileDescriptor,
                nodeProvider = { RotationController.currentNode() },
                protect = { socket: Socket -> runCatching { protect(socket) } },
                log = { msg -> store.log("WARN", "tunnel", msg) }
            )
            engine = eng
            engineThread = Thread({ eng.run() }, "ghost-tun").apply {
                isDaemon = true
                start()
            }
            running = true
            store.log("INFO", "tunnel", "Tunnel up (${mode.name.lowercase()})")
            updateNotification("Tunnel active - ${RotationController.currentNode()?.label ?: "no exit"}")
        } catch (e: Exception) {
            running = false
            VpnBridge.tunnelUp = false
            store.log("ERROR", "tunnel", "start failed: ${e.message}")
            updateNotification("Tunnel failed: ${e.message}")
            stopSelf()
        }
    }

    private fun stopTunnel() {
        runCatching { engine?.shutdown() }
        runCatching { tun?.close() }
        engine = null
        tun = null
        running = false
        VpnBridge.tunnelUp = false
        VpnBridge.protect = null
    }

    override fun onRevoke() {
        store.log("WARN", "tunnel", "VPN permission revoked by system")
        stopTunnel()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "GhostRoute tunnel",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Tunnel status" }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GhostRoute")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
