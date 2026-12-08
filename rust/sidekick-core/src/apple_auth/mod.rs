//! Apple authentication: SRP/GrandSlam login, session restore, anisette.
//!
//! Threading model (same as the device side): ONE global current-thread
//! tokio runtime, and a global mutex serializing every auth FFI call. Each
//! entry point locks the mutex, then `block_on`s the flow on the calling
//! (FFI) thread. The vendored isideload never spawns tasks or leaks
//! `JoinHandle`s (verified), so a single serialized driver is safe.
//!
//! Two-factor authentication crosses the FFI boundary through the
//! [`TwoFactorBridge`] callback interface: the bridge is installed into a
//! thread-local slot for the duration of the login (the callback runs
//! synchronously on the same FFI thread, because the current-thread runtime
//! is driven by `block_on` on that thread) and removed on exit.
//!
//! Android TLS: every rustls entry point needs a process-wide crypto
//! provider before the first `ClientConfig::builder()` call (isideload's
//! reqwest is built with `rustls-no-provider`, and idevice's lockdown
//! sessions use the default provider too), so [`init_tls`] installs ring
//! once. isideload's own HTTP clients do NOT use the platform verifier: the
//! vendored `isideload::http` module builds their rustls config itself
//! (webpki-roots + bundled Apple Root CA) and installs it with
//! `tls_backend_preconfigured` — see that module for the on-device findings
//! that ruled out `rustls-platform-verifier` (2026-12-08).

use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use isideload::anisette::remote_v3::RemoteV3AnisetteProvider;
use isideload::anisette::{AnisetteClientInfo, AnisetteDataGenerator, AnisetteProvider};
use isideload::auth::apple_account::{
    AppleAccount, TwoFactorCallbackParams, TwoFactorCallbackResponse,
};
use isideload::util::storage::InMemoryStorage;
use rootcause::prelude::*;

pub use account_info::AppleAccountInfo;

use crate::apple_auth::storage::{clear_state_dir, FileStorage};
use crate::errors::{map_isideload_report, SidekickError};

mod account_info;
pub(crate) mod session_blob;
mod storage;
#[cfg(test)]
mod tls_roots;

/// The two-factor bridge, hand-written because uniffi 0.33 UDL mode does NOT
/// generate the trait definition for a `callback interface` (the scaffolding
/// only generates the vtable + `UniFFICallbackHandlerTwoFactorBridge` impl
/// against this trait, by name). Keep the method signature in sync with
/// `sidekick.udl`; the scaffolding's generated impl must match it exactly.
///
/// Implementations are called synchronously on the FFI thread that invoked
/// `apple_login`. The Kotlin implementation MUST NEVER throw (JNA callback
/// exceptions do not propagate cleanly): catch everything and return an
/// empty string, which SideKick reads as "cancel" ([`TwoFactorCallbackResponse::Abort`]).
pub trait TwoFactorBridge {
    /// Returns the code the user typed; empty string = cancel the login.
    fn on_two_factor(&self) -> String;
}

/// Serializes every Apple auth FFI call (login, restore, test, logout):
/// the global runtime has a single driver, and concurrent Apple traffic
/// from SideKick itself would only complicate rate-limit handling.
static AUTH_LOCK: Mutex<()> = Mutex::new(());

/// The one global runtime driving every isideload future. Current-thread:
/// `block_on` on the calling thread drives it (tokio's current-thread
/// scheduler explicitly supports driver-stealing across sequential
/// `block_on` calls from different threads; the mutex guarantees
/// exclusivity).
static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();

pub(crate) fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("failed to create the SideKick tokio runtime")
    })
}

/// Locks [`AUTH_LOCK`], recovering from a poisoned lock (a panic inside
/// isideload must not wedge every later call: the runtime and the TLS setup
/// remain valid after the unwound call).
pub(crate) fn lock_auth() -> MutexGuard<'static, ()> {
    AUTH_LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// One-time process-wide TLS bootstrap for the isideload clients:
///
/// 1. installs the ring crypto provider as the rustls global default —
///    isideload builds reqwest with `rustls-no-provider`, and without a
///    default provider every `Client::builder().build()` panics inside
///    reqwest ("No rustls crypto provider is configured");
/// 2. installs isideload's rootcause error hooks (`isideload::init`).
///
/// `install_default` is idempotent (Err = already installed); the whole
/// result is cached in the OnceLock (a failed bootstrap stays failed: hook
/// installation failures are not retryable in practice). The platform
/// certificate verifier is NOT used: isideload's HTTP clients install their
/// own rustls config (see the vendored `isideload::http`).
static TLS_INIT: OnceLock<Result<(), Report>> = OnceLock::new();

pub(crate) fn init_tls() -> Result<(), SidekickError> {
    let result = TLS_INIT.get_or_init(|| -> Result<(), Report> {
        // The deprecation is informational: ring has no post-quantum KEX,
        // Apple's endpoints do not require it, and switching to aws-lc-rs
        // would add a heavy native dependency for no functional gain here.
        #[allow(deprecated)]
        match rustls::crypto::ring::default_provider().install_default() {
            Ok(()) => log::debug!("rustls ring crypto provider installed"),
            Err(already) => {
                log::debug!("rustls crypto provider already installed: {already:?}")
            }
        }
        isideload::init()?;
        Ok(())
    });
    result.as_ref().map(|_| ()).map_err(map_isideload_report)
}

// Thread-local slot holding the 2FA bridge for the duration of one login.
// Set by [`apple_login`] on the FFI thread, taken (and dropped) on exit.
thread_local! {
    static BRIDGE: std::cell::RefCell<Option<Box<dyn TwoFactorBridge>>> =
        const { std::cell::RefCell::new(None) };
}

/// The isideload 2FA callback: invoked synchronously on the FFI thread
/// (inside `block_on`) whenever Apple asks for a code. Captures nothing
/// (trivially `Send + Sync`), reads the thread-local bridge, and maps:
/// code -> [`TwoFactorCallbackResponse::SubmitCode`], empty/missing bridge
/// -> [`TwoFactorCallbackResponse::Abort`].
///
/// The SMS/device-number selection variants (`SendSms`, `SendToDevices`) are
/// unreachable here: the SideKick contract is binary (code or cancel), so
/// every non-code path cancels. Documented limitation in `docs/PROGRESS.md`.
fn two_factor_bridge_callback(
    params: TwoFactorCallbackParams,
) -> std::future::Ready<Result<TwoFactorCallbackResponse, Report>> {
    // Log the request shape only — never Apple's error text or any code.
    log::info!(
        "apple 2FA requested (unknown={}, sms={}, {} trusted number(s))",
        params.unknown,
        params.sms,
        params.numbers.len(),
    );
    let response = BRIDGE.with(|slot| {
        let guard = slot.borrow();
        match guard.as_ref() {
            Some(bridge) => {
                let code = bridge.on_two_factor();
                let code = code.trim();
                if code.is_empty() {
                    TwoFactorCallbackResponse::Abort
                } else {
                    TwoFactorCallbackResponse::SubmitCode(code.to_string())
                }
            }
            None => {
                log::warn!("2FA prompt requested but no bridge installed; aborting");
                TwoFactorCallbackResponse::Abort
            }
        }
    });
    std::future::ready(Ok(response))
}

/// Normalizes a user-entered anisette base URL. The provider appends
/// `/v3/...` to the base, so a trailing slash becomes a double slash and the
/// server answers 404 / refuses the route (reported on device, 2026-12-08:
/// `https://ani.sidestore.io//v3/client_info`). Trim surrounding whitespace
/// and every trailing slash.
fn normalize_anisette_url(raw: &str) -> String {
    raw.trim().trim_end_matches('/').to_string()
}

/// Client identity sent to GrandSlam (`X-Mme-Client-Info` + `User-Agent`).
/// Upstream isideload hardcodes it since 2026-12-03 (commit `a0742ec`) because
/// the public anisette servers still advertise outdated identities and
/// GrandSlam rejects those. SideKick applies it to the login/restore provider
/// only: `apple_test_anisette` must keep asking the server (that is the test).
const ANISETTE_CLIENT_INFO: &str =
    "<MacBookPro17,1> <Mac OS X;27.2.1;26B131> <com.apple.AuthKit/1 (com.apple.akd/1.0)>";
const ANISETTE_USER_AGENT: &str = "akd/1.0 CFNetwork/3896.200.61 Darwin/27.2.0";

/// Builds the anisette provider + storage for one flow. The provider keeps
/// its state in `storage_dir` (files 0600; encrypted at rest in M6).
pub(crate) fn anisette_provider(
    anisette_url: &str,
    storage_dir: &str,
) -> Result<RemoteV3AnisetteProvider, Report> {
    let storage = FileStorage::new(storage_dir)?;
    // The serial number is inert in RemoteV3AnisetteProvider (stored, but no
    // request path reads it — verified in the vendored source); SideKick has
    // no device serial at login time, so an empty string is honest.
    let provider = RemoteV3AnisetteProvider::new(
        &normalize_anisette_url(anisette_url),
        Box::new(storage),
        String::new(),
    )?;
    Ok(provider.set_client_info_override(Some(AnisetteClientInfo {
        client_info: ANISETTE_CLIENT_INFO.to_string(),
        user_agent: ANISETTE_USER_AGENT.to_string(),
    })))
}

/// Login + enrichment as one async flow (single `block_on`, single lock
/// hold). `err_429_retries(None)`: NEVER retry against Apple automatically
/// (lockout risk) — this overrides isideload's default of 10 retries.
async fn login_flow(
    email: &str,
    password: &str,
    anisette_url: &str,
    storage_dir: &str,
) -> Result<AppleAccountInfo, Report> {
    let provider = anisette_provider(anisette_url, storage_dir)?;
    let mut account = AppleAccount::builder(email)
        .anisette_provider(provider)
        .err_429_retries(None)
        .login(password, two_factor_bridge_callback)
        .await?;
    account_info::enrich(&mut account).await
}

/// Session restore + enrichment: parse the blob, rebuild the account from
/// the session record and re-enrich. `AppleAccount::new` performs network
/// I/O (client info + GrandSlam URL bag), so restore requires connectivity;
/// any failure propagates (the Kotlin side keeps the blob and stays signed
/// out — no silent defaults, no automatic retries).
async fn restore_flow(
    blob: &[u8],
    anisette_url: &str,
    storage_dir: &str,
) -> Result<AppleAccountInfo, Report> {
    let (email, spd) = session_blob::parse_blob(blob)?;
    let provider = anisette_provider(anisette_url, storage_dir)?;
    let generator = AnisetteDataGenerator::new(Arc::new(tokio::sync::RwLock::new(provider)));
    // `None` for `err_429_retries`: no automatic retries against Apple.
    let mut account = AppleAccount::new(&email, generator, false, None, None).await?;
    // The session record is a public field (the struct has private fields,
    // so a literal is impossible); everything else is rebuilt by `new`.
    account.spd = Some(spd);
    account_info::enrich(&mut account).await
}

/// Signs in to Apple with an Apple ID and password (see the UDL docs).
///
/// Blocking: Kotlin must call it from `Dispatchers.IO`, never the main
/// thread. The `bridge` is invoked on this thread for every 2FA prompt.
pub fn apple_login(
    email: String,
    password: String,
    anisette_url: String,
    storage_dir: String,
    bridge: Box<dyn TwoFactorBridge>,
) -> Result<AppleAccountInfo, SidekickError> {
    #[cfg(target_os = "android")]
    crate::init_logging();

    init_tls()?;
    let _guard = lock_auth();

    // Install the bridge for the duration of the login; the callback runs
    // on THIS thread (current-thread runtime driven by block_on).
    BRIDGE.with(|slot| {
        *slot.borrow_mut() = Some(bridge);
    });
    let result = runtime().block_on(login_flow(
        &email,
        &password,
        &anisette_url,
        &storage_dir,
    ));
    // Always remove the bridge again (success or failure), same thread.
    BRIDGE.with(|slot| {
        *slot.borrow_mut() = None;
    });

    result.map_err(|e| map_isideload_report(&e))
}

/// Restores a previously saved session (see the UDL docs). Blocking.
pub fn apple_restore_session(
    blob: Vec<u8>,
    anisette_url: String,
    storage_dir: String,
) -> Result<AppleAccountInfo, SidekickError> {
    #[cfg(target_os = "android")]
    crate::init_logging();

    init_tls()?;
    let _guard = lock_auth();

    runtime()
        .block_on(restore_flow(&blob, &anisette_url, &storage_dir))
        .map_err(|e| map_isideload_report(&e))
}

/// Verifies that the anisette service at `url` answers with valid client
/// info (see the UDL docs). Blocking. Provisions nothing and touches no
/// state: the client-info request is a pure HTTP GET (verified in the
/// vendored isideload source), hence isideload's in-memory storage.
pub fn apple_test_anisette(url: String) -> Result<(), SidekickError> {
    #[cfg(target_os = "android")]
    crate::init_logging();

    init_tls()?;
    let _guard = lock_auth();
    let url = normalize_anisette_url(&url);

    runtime()
        .block_on(async {
            let provider =
                RemoteV3AnisetteProvider::new(&url, Box::new(InMemoryStorage::new()), String::new())?;
            provider.get_client_info().await?;
            Ok(())
        })
        .map_err(|e| map_isideload_report(&e))
}

/// Best-effort removal of the local anisette state files (see the UDL
/// docs). Never touches the network; clearing the session blob and the UI
/// state is the Kotlin side's job.
pub fn apple_logout(storage_dir: String) -> Result<(), SidekickError> {
    #[cfg(target_os = "android")]
    crate::init_logging();

    // Serialize with any concurrent auth flow (the runtime itself is not
    // used, but the state dir must not vanish mid-login).
    let _guard = lock_auth();
    clear_state_dir(&storage_dir);
    Ok(())
}

#[cfg(test)]
mod real_credentials_tests {
    use super::*;

    /// Real-credential smoke test — NEVER run automatically: it talks to
    /// Apple's live endpoints with real credentials (repeated failures
    /// carry a lockout risk). Run manually with:
    ///
    /// ```text
    /// SIDEKICK_TEST_APPLE_ID=... SIDEKICK_TEST_APPLE_PASSWORD=... \
    /// [SIDEKICK_TEST_2FA_CODE=...] \
    /// cargo test -p sidekick-core -- --ignored --nocapture
    /// ```
    ///
    /// Credentials come from the environment and are never logged. If the
    /// account requires 2FA, set `SIDEKICK_TEST_2FA_CODE` (an empty code
    /// cancels the login). The anisette service must be reachable.
    ///
    /// Mocked-HTTP tests of the SRP/2FA state machine are NOT possible
    /// against isideload's API surface (`AppleAccount::new` performs the
    /// client-info request and the GrandSlam exchange internally, with no
    /// injectable HTTP client): documented in `docs/PROGRESS.md`.
    #[ignore]
    #[test]
    fn apple_login_and_restore_with_real_credentials() {
        let email = std::env::var("SIDEKICK_TEST_APPLE_ID")
            .expect("SIDEKICK_TEST_APPLE_ID must be set (value never logged)");
        let password = std::env::var("SIDEKICK_TEST_APPLE_PASSWORD")
            .expect("SIDEKICK_TEST_APPLE_PASSWORD must be set (value never logged)");
        let code = std::env::var("SIDEKICK_TEST_2FA_CODE").unwrap_or_default();

        let dir = std::env::temp_dir().join("sidekick-real-test");
        std::fs::create_dir_all(&dir).unwrap();
        let dir_str = dir.to_str().expect("temp dir path is not valid UTF-8");

        struct FixedBridge(String);
        impl TwoFactorBridge for FixedBridge {
            fn on_two_factor(&self) -> String {
                self.0.clone()
            }
        }

        let info = apple_login(
            email.clone(),
            password,
            "https://ani.sidestore.io".to_string(),
            dir_str.to_string(),
            Box::new(FixedBridge(code)),
        )
        .expect("real login failed (check the log line above; 2FA? set SIDEKICK_TEST_2FA_CODE)");

        // Real data, never defaults: enrichment reads Apple's servers.
        assert!(!info.team_id.is_empty(), "team id must come from Apple");
        assert!(!info.session_blob.is_empty(), "session blob must not be empty");

        // Restore from the blob: no password, same account.
        let restored = apple_restore_session(
            info.session_blob.clone(),
            "https://ani.sidestore.io".to_string(),
            dir_str.to_string(),
        )
        .expect("session restore failed");
        assert_eq!(restored.email, email);
        assert_eq!(restored.team_id, info.team_id);

        // Cleanup: never leave credential-derived state on disk.
        let _ = apple_logout(dir_str.to_string());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
