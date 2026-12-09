package com.example.background

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.SideKickApplication
import com.example.core.RefreshStatus

/**
 * Shared refresh execution and outcome notification, used by both the
 * WorkManager worker (fallback path) and the foreground service.
 */
object RefreshRunner {
    private const val TAG = "SideKickRefresh"
    private const val CHANNEL_ID = "refresh_results"
    private const val RESULT_NOTIFICATION_ID = 1001

    data class Outcome(val succeeded: Int, val failed: Int)

    /** Runs core.refreshAll() to completion, then notifies per settings. */
    suspend fun run(context: Context): Outcome {
        val app = context.applicationContext as? SideKickApplication
            ?: return Outcome(0, 0)
        val outcome = try {
            var ok = 0
            var failed = 0
            app.core.refreshAll().collect { event ->
                when (event.status) {
                    RefreshStatus.SUCCESS -> ok++
                    RefreshStatus.FAILED -> failed++
                    else -> Unit
                }
            }
            Outcome(ok, failed)
        } catch (t: Throwable) {
            Log.e(TAG, "refreshAll fallito", t)
            Outcome(0, 1)
        }
        val settings = app.refreshSettingsStore.settings.value
        if (settings.notifyOnResult) notifyResult(context, outcome)
        Log.i(TAG, "rinnovo completato: ${outcome.succeeded} successi, ${outcome.failed} falliti")
        return outcome
    }

    /** Outcome notification; silently skipped without POST_NOTIFICATIONS. */
    private fun notifyResult(context: Context, outcome: Outcome) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "POST_NOTIFICATIONS non concessa: notifica risultato saltata")
            return
        }
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Risultati rinnovo",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        )
        val text = when {
            outcome.failed > 0 && outcome.succeeded > 0 ->
                "${outcome.succeeded} app rinnovate, ${outcome.failed} fallite."
            outcome.failed > 0 -> "Rinnovo automatico: ${outcome.failed} operazioni fallite."
            outcome.succeeded > 0 -> "Rinnovo automatico: ${outcome.succeeded} app rinnovate."
            else -> "Rinnovo automatico: nulla da rinnovare."
        }
        val tapIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("SideKick")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(tapIntent)
            .build()
        manager.notify(RESULT_NOTIFICATION_ID, notification)
    }
}
