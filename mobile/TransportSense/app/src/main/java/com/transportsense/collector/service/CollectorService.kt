package com.transportsense.collector.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.transportsense.collector.MainActivity
import com.transportsense.collector.R
import com.transportsense.collector.core.Collector
import com.transportsense.collector.core.CollectorState
import com.transportsense.collector.core.Permissions
import com.transportsense.collector.model.Position
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the process alive (Bluetooth links + sensor recording) while the screen is off.
 * All logic lives in [Collector]; this service only owns the foreground notification.
 */
class CollectorService : Service() {

    companion object {
        @Volatile
        var running = false
            private set
        private const val CHANNEL_ID = "collector"
        private const val NOTIFICATION_ID = 42
    }

    private data class Content(val title: String, val text: String, val chronoBase: Long?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        running = true
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Data collection", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows the recording and connection state"
                setShowBadge(false)
            }
        )
        scope.launch {
            Collector.state
                .map { content(it) }
                .distinctUntilChanged()
                .collect { runCatching { nm.notify(NOTIFICATION_ID, build(it)) } }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        var types = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (Permissions.hasLocation(this)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (Permissions.hasBluetooth(this)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build(content(Collector.state.value)), types)
        } catch (e: Exception) {
            Log.e("CollectorService", "startForeground failed", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun content(s: CollectorState): Content {
        val pos = s.position?.displayName ?: "No position"
        val session = s.session
        val title = if (session != null) {
            "Recording ${session.label.displayName} · ${session.rateHz} Hz · $pos"
        } else {
            "TransportSense · $pos"
        }
        val text = if (s.position == Position.HAND) {
            val connected = s.peers.values.count { it.connected }
            "Connected phones: $connected/${Position.REMOTE.size}"
        } else {
            when {
                s.handLink?.connected == true -> "Connected to hand phone"
                session != null -> "Hand phone not connected – recording continues"
                else -> "Waiting for hand phone"
            }
        }
        return Content(title, text, session?.localStartWallMs)
    }

    private fun build(c: Content): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sensor)
            .setContentTitle(c.title)
            .setContentText(c.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                if (c.chronoBase != null) {
                    setUsesChronometer(true)
                    setWhen(c.chronoBase)
                    setShowWhen(true)
                }
            }
            .build()
    }
}
