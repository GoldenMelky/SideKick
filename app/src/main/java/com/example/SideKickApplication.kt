package com.example

import android.app.Application
import com.example.core.FakeSideloadCore
import com.example.core.SideloadCore

/**
 * Unico punto in cui si sceglie l'implementazione del core.
 * Oggi: Fake. Quando il core reale esiste, si sostituisce solo questa riga.
 */
class SideKickApplication : Application() {
    val core: SideloadCore by lazy { FakeSideloadCore() }
}
