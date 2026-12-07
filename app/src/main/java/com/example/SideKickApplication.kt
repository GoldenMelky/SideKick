package com.example

import android.app.Application
import com.example.core.FakeSideloadCore
import com.example.core.SideloadCore
import com.example.core.real.RealSideloadCore

/**
 * Unico punto in cui si sceglie l'implementazione del core.
 * Default: core reale (Rust su USB). Con `-PuseFake=true` si usa il Fake.
 */
class SideKickApplication : Application() {
    val core: SideloadCore by lazy {
        if (BuildConfig.USE_FAKE_CORE) FakeSideloadCore() else RealSideloadCore(this)
    }
}