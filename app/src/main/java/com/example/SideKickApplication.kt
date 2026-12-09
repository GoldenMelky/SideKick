package com.example

import android.app.Application
import com.example.background.PrefsRefreshSettingsStore
import com.example.background.RefreshScheduler
import com.example.background.RefreshSettingsStore
import com.example.core.SideloadCore
import com.example.core.real.RealSideloadCore

/**
 * Unico punto in cui si istanzia il core (Rust su USB).
 */
class SideKickApplication : Application() {

    /** Background refresh settings (M5.5), one instance per process. */
    val refreshSettingsStore: RefreshSettingsStore by lazy {
        PrefsRefreshSettingsStore(this)
    }

    val core: SideloadCore by lazy {
        RealSideloadCore(this, refreshSettingsStore)
    }

    override fun onCreate() {
        super.onCreate()
        // Keep the periodic WorkManager job in sync with the persisted
        // settings; WorkManager itself survives reboots and process death.
        RefreshScheduler.sync(this, refreshSettingsStore.settings.value)
    }
}
