package com.example.core.real

import android.content.Context
import android.util.Log

/**
 * One-time Android TLS bootstrap for the Rust core.
 *
 * reqwest (built with `rustls-no-provider`, exactly as the vendored
 * isideload does) verifies TLS chains against the Android system trust
 * store through `rustls-platform-verifier`, which must be initialized
 * from JNI before the first handshake (the JNI export lives in
 * sidekick-core `apple_auth/tls_bootstrap.rs`; without init the first
 * reqwest client build fails).
 *
 * COMPILES-ONLY: verified on-device only through the real login flow.
 */
object TlsBootstrap {

    private const val TAG = "SideKickCore"

    @Volatile
    private var initialized = false

    /**
     * JNI export (`Java_com_example_core_real_TlsBootstrap_nativeInit`):
     * idempotent on the Rust side, throws a RuntimeException on failure.
     */
    private external fun nativeInit(context: Context)

    /**
     * Initializes the platform certificate verifier. Safe to call from
     * any thread, repeatedly (only the first call does any work).
     *
     * The native library is loaded first so the JNI symbol is always
     * available: `System.loadLibrary` is idempotent per classloader and
     * JNA (used by the generated UniFFI bindings) reuses the same loaded
     * library.
     */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        System.loadLibrary("sidekick_core")
        nativeInit(context.applicationContext)
        initialized = true
        Log.i(TAG, "verificatore TLS di piattaforma inizializzato")
    }
}