package com.example.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs the automatic refresh as a foreground service (Android 14+ type
 * `dataSync`) so a long re-sign/install session survives even when the UI
 * goes away. Started by [RefreshWorker]; posts the outcome notification
 * when done and stops itself. Not sticky: WorkManager re-triggers the next
 * cycle instead of resuming a dead run.
 */
class RefreshForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startOngoingNotification()
        scope.launch {
            try {
                RefreshRunner.run(applicationContext)
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startOngoingNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Rinnovo automatico",
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("SideKick")
            .setContentText("Rinnovo delle app in corso...")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                ONGOING_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(ONGOING_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "SideKickRefresh"
        private const val CHANNEL_ID = "refresh_ongoing"
        private const val ONGOING_NOTIFICATION_ID = 1000

        /** Starts the service; false when the system refuses (12+ limits). */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RefreshForegroundService::class.java),
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "avvio del foreground service rifiutato", t)
            false
        }
    }
}
