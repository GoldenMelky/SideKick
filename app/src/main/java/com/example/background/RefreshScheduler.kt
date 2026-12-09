package com.example.background

import android.content.Context
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Schedules the periodic refresh job to match the current
 * [RefreshSettings]. Idempotent: called at startup and after every
 * settings change (the period can only change by rescheduling).
 */
object RefreshScheduler {
    private const val TAG = "SideKickRefresh"
    const val UNIQUE_WORK_NAME = "sidekick-automatic-refresh"

    fun sync(context: Context, settings: RefreshSettings) {
        try {
            val workManager = WorkManager.getInstance(context.applicationContext)
            workManager.cancelUniqueWork(UNIQUE_WORK_NAME)
            if (!settings.autoRenewalEnabled) {
                Log.i(TAG, "rinnovo automatico disattivato: job annullato")
                return
            }
            val hours = settings.frequencyHours.coerceAtLeast(1)
            val request = PeriodicWorkRequestBuilder<RefreshWorker>(hours, TimeUnit.HOURS)
                .build()
            workManager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.REPLACE,
                request,
            )
            Log.i(TAG, "rinnovo automatico pianificato ogni ${hours}h")
        } catch (t: Throwable) {
            // Never crash the app over scheduling: the manual "Rinnova ora"
            // keeps working even when WorkManager is unhappy.
            Log.e(TAG, "pianamento del job fallito", t)
        }
    }
}
