package com.example.background

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.SideKickApplication

/**
 * Periodic trigger (WorkManager). The actual refresh runs in
 * [RefreshForegroundService] so a long re-sign/install session survives
 * process truncation; when the system refuses the foreground-service
 * launch (Android 12+ background limits) the worker falls back to running
 * the refresh inline, which is safe because the process stays alive for
 * the whole doWork call.
 */
class RefreshWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val app = context as? SideKickApplication ?: return Result.success()
        if (!app.refreshSettingsStore.settings.value.autoRenewalEnabled) {
            return Result.success() // master switch flipped after scheduling
        }
        if (RefreshForegroundService.start(context)) return Result.success()
        Log.i(TAG, "foreground service non disponibile: rinnovo inline")
        RefreshRunner.run(context)
        return Result.success()
    }

    private companion object {
        const val TAG = "SideKickRefresh"
    }
}
