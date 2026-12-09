package com.example.background

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Background refresh settings (M5.5). Kept outside the SideloadCore
 * contract on purpose: injected from the Application and shared by the
 * Wireless screen (UI) and the refresh worker/service.
 */
data class RefreshSettings(
    /** Master switch: when false no periodic job is scheduled at all. */
    val autoRenewalEnabled: Boolean = true,
    /** Period of the periodic WorkManager job, in hours. */
    val frequencyHours: Long = 12,
    /** "Renew before N days": persisted for the UI. The core has no live
     *  countdown today, so refreshAll renews every active app. */
    val renewBeforeDays: Int = 2,
    /** When true the core refreshes only Wi-Fi devices (USB skipped). */
    val wifiOnly: Boolean = true,
    /** Post a notification with the outcome of a background refresh. */
    val notifyOnResult: Boolean = true,
)

interface RefreshSettingsStore {
    val settings: StateFlow<RefreshSettings>

    /** Applies [transform], persists, and reschedules the periodic job. */
    suspend fun update(transform: (RefreshSettings) -> RefreshSettings)
}

/**
 * SharedPreferences-backed store. One instance per process, created by
 * [com.example.SideKickApplication]; constructing a second instance would
 * fork the in-memory StateFlow.
 */
class PrefsRefreshSettingsStore(context: Context) : RefreshSettingsStore {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FILENAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(
        RefreshSettings(
            autoRenewalEnabled = prefs.getBoolean(KEY_ENABLED, true),
            frequencyHours = prefs.getLong(KEY_FREQUENCY_HOURS, 12),
            renewBeforeDays = prefs.getInt(KEY_RENEW_BEFORE_DAYS, 2),
            wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true),
            notifyOnResult = prefs.getBoolean(KEY_NOTIFY_ON_RESULT, true),
        )
    )
    override val settings: StateFlow<RefreshSettings> = _settings.asStateFlow()

    override suspend fun update(transform: (RefreshSettings) -> RefreshSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.autoRenewalEnabled)
            .putLong(KEY_FREQUENCY_HOURS, next.frequencyHours)
            .putInt(KEY_RENEW_BEFORE_DAYS, next.renewBeforeDays)
            .putBoolean(KEY_WIFI_ONLY, next.wifiOnly)
            .putBoolean(KEY_NOTIFY_ON_RESULT, next.notifyOnResult)
            .apply()
        // Period or master switch may have changed: resync the schedule.
        RefreshScheduler.sync(appContext, next)
    }

    private companion object {
        const val FILENAME = "refresh_settings"
        const val KEY_ENABLED = "auto_renewal_enabled"
        const val KEY_FREQUENCY_HOURS = "frequency_hours"
        const val KEY_RENEW_BEFORE_DAYS = "renew_before_days"
        const val KEY_WIFI_ONLY = "wifi_only"
        const val KEY_NOTIFY_ON_RESULT = "notify_on_result"
    }
}
