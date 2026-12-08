//! Android TLS bootstrap: initializes the platform certificate verifier.
//!
//! reqwest (built with `rustls-no-provider`, exactly as the vendored
//! isideload does) delegates chain verification to the Android system trust
//! store through `rustls-platform-verifier`. That verifier must be
//! initialized from JNI before the first TLS handshake: it caches the
//! JavaVM + application context and looks the (vendored) Kotlin class
//! `org.rustls.platformverifier.CertificateVerifier` up by name through the
//! context's ClassLoader. Without init, reqwest's first client build fails
//! with "rustls-platform-verifier could not load extra certs"-class errors
//! or the rpv panic "Expect rustls-platform-verifier to be initialized".
//!
//! Kotlin (`com.example.core.real.TlsBootstrap`) calls `nativeInit` exactly
//! once at startup, right after `System.loadLibrary("sidekick_core")`, and
//! before any code path that can reach the network.

use jni::objects::JObject;

/// JNI export for `com.example.core.real.TlsBootstrap.nativeInit(context)`.
///
/// Idempotent: `rustls_platform_verifier::android::init_with_env` stores the
/// JavaVM + context global refs in a `OnceCell` (via `get_or_try_init`) and
/// is a no-op on later calls; a failed first call leaves the cell unset, so
/// a retry after a transient error is possible.
///
/// On error (or panic inside the closure) a Java `RuntimeException` is
/// thrown on the calling thread — the JNI `ThrowRuntimeExAndDefault` policy
/// maps both outcomes to exceptions, and `with_env` wraps the closure in
/// `catch_unwind` so nothing unwinds across the FFI boundary.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_core_real_TlsBootstrap_nativeInit<'caller>(
    mut unowned_env: jni::EnvUnowned<'caller>,
    _this: JObject<'caller>,
    context: JObject<'caller>,
) {
    unowned_env
        .with_env(|env| -> jni::errors::Result<()> {
            rustls_platform_verifier::android::init_with_env(env, context)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}
