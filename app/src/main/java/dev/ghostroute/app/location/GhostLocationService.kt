package dev.ghostroute.app.location

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import dev.ghostroute.app.R
import dev.ghostroute.app.data.ProfileStore
import dev.ghostroute.app.ui.MainActivity

/**
 * Feeds the platform mock-location providers with the identity's coordinates.
 * Without root this is the only supported way for another app to see a fake position; it
 * requires the user to pick GhostRoute as the "mock location app" in Developer options.
 */
class GhostLocationService : Service() {

    companion object {
        private const val CHANNEL_ID = "ghostroute_location"
        private const val NOTIFICATION_ID = 2002
        const val ACTION_START = "dev.ghostroute.app.location.START"
        const val ACTION_STOP = "dev.ghostroute.app.location.STOP"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"
        const val EXTRA_ACC = "acc"

        @Volatile var running = false
            private set

        fun start(context: Context, lat: Double, lon: Double, accuracy: Float) {
            val intent = Intent(context, GhostLocationService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LAT, lat)
                putExtra(EXTRA_LON, lon)
                putExtra(EXTRA_ACC, accuracy)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, GhostLocationService::class.java).apply {
                action = ACTION_STOP
            })
        }
    }

    private lateinit var store: ProfileStore
    private val handler = Handler(Looper.getMainLooper())
    private var task: Runnable? = null
    private var lat = 0.0
    private var lon = 0.0
    private var acc = 10f

    override fun onCreate() {
        super.onCreate()
        store = ProfileStore(applicationContext)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        lat = intent?.getDoubleExtra(EXTRA_LAT, 0.0) ?: 0.0
        lon = intent?.getDoubleExtra(EXTRA_LON, 0.0) ?: 0.0
        acc = intent?.getFloatExtra(EXTRA_ACC, 10f) ?: 10f

        startForeground(NOTIFICATION_ID, buildNotification("Spoofing GPS to %.5f, %.5f".format(lat, lon)))

        val lm = getSystemService(LocationManager::class.java)
        try {
            registerProvider(lm, LocationManager.GPS_PROVIDER)
            registerProvider(lm, LocationManager.NETWORK_PROVIDER)
        } catch (e: SecurityException) {
            store.log(
                "ERROR", "location",
                "Mock location not allowed - pick GhostRoute as the mock location app in Developer options"
            )
            shutdown()
            return START_NOT_STICKY
        } catch (e: Exception) {
            store.log("ERROR", "location", "Mock location failed: ${e.message}")
            shutdown()
            return START_NOT_STICKY
        }

        running = true
        task?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (!running) return
                push()
                handler.postDelayed(this, 1500)
            }
        }
        task = r
        handler.post(r)
        store.log("INFO", "location", "Mock GPS active at %.5f, %.5f".format(lat, lon))
        return START_STICKY
    }

    private fun registerProvider(lm: LocationManager, name: String) {
        try {
            lm.addTestProvider(
                name, false, false, false, false, true, true, true,
                android.location.Criteria.POWER_LOW, android.location.Criteria.ACCURACY_FINE
            )
        } catch (e: IllegalArgumentException) {
            // already registered
        }
        lm.setTestProviderEnabled(name, true)
    }

    private fun push() {
        val lm = getSystemService(LocationManager::class.java)
        val now = System.currentTimeMillis()
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            val loc = Location(provider).apply {
                latitude = this@GhostLocationService.lat
                longitude = this@GhostLocationService.lon
                accuracy = this@GhostLocationService.acc
                time = now
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                altitude = 32.0
                speed = 0f
                bearing = 0f
            }
            try {
                lm.setTestProviderLocation(provider, loc)
            } catch (e: Exception) {
                // Provider may be unavailable on this device; ignore individual failures.
            }
        }
    }

    private fun shutdown() {
        running = false
        task?.let { handler.removeCallbacks(it) }
        task = null
        runCatching {
            val lm = getSystemService(LocationManager::class.java)
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                runCatching { lm.setTestProviderEnabled(provider, false) }
                runCatching { lm.removeTestProvider(provider) }
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        task?.let { handler.removeCallbacks(it) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "GhostRoute location", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GhostRoute location")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }
}
