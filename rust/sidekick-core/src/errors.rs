//! Mapping from low-level errors to the FFI error enum.
//!
//! User-facing Italian strings live on the Kotlin side (one place, shown as
//! `Result.failure` messages); Rust only classifies failures. Error payloads
//! must never contain secrets (keys, tokens, pairing material).

use idevice::IdeviceError;

/// Classification of every failure crossing the FFI boundary (flat enum: no
/// payload, so nothing sensitive can travel in an error). Kotlin maps each
/// variant to an Italian user-facing message; Rust logs the diagnostic detail
/// via `log::*` before returning. See `docs/PROGRESS.md`.
#[derive(Debug)]
pub enum SidekickError {
    /// USB transport failed (handshake, bulk ioctl, device went away).
    UsbError,
    /// Lockdown request failed or returned a malformed response.
    LockdownError,
    /// The operation needs a trusted (paired) session.
    NotPaired,
    /// Pairing timed out waiting for the user to tap "Trust" on the device.
    TrustPending,
    /// The user tapped "Don't Trust" on the device.
    TrustDenied,
    /// The device is password-protected and refused pairing.
    PasswordProtected,
    /// A device response did not arrive in time.
    Timeout,
    /// The operation is not supported by this device / iOS version.
    Unsupported,
    /// Apple authentication failed (credentials, 2FA or account lockout).
    AuthError,
    /// A network request to Apple or to the anisette service failed.
    NetworkError,
    /// The operation requires a signed-in Apple account.
    NotSignedIn,
    /// The anisette service failed or is unreachable.
    AnisetteError,
    /// The IPA is malformed or the requested edit cannot be applied.
    IpaError,
    /// The app's icons live in `Assets.car`, so an icon replacement cannot
    /// be applied without compiling an asset catalog.
    IpaIconUnsupported,
    /// A caller-supplied argument (e.g. a Wi-Fi IP address) is malformed.
    InvalidArgument,
    /// Anything else (serialization, filesystem, ...).
    Internal,
}

impl std::fmt::Display for SidekickError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let name = match self {
            SidekickError::UsbError => "UsbError",
            SidekickError::LockdownError => "LockdownError",
            SidekickError::NotPaired => "NotPaired",
            SidekickError::TrustPending => "TrustPending",
            SidekickError::TrustDenied => "TrustDenied",
            SidekickError::PasswordProtected => "PasswordProtected",
            SidekickError::Timeout => "Timeout",
            SidekickError::Unsupported => "Unsupported",
            SidekickError::AuthError => "AuthError",
            SidekickError::NetworkError => "NetworkError",
            SidekickError::NotSignedIn => "NotSignedIn",
            SidekickError::AnisetteError => "AnisetteError",
            SidekickError::IpaError => "IpaError",
            SidekickError::IpaIconUnsupported => "IpaIconUnsupported",
            SidekickError::InvalidArgument => "InvalidArgument",
            SidekickError::Internal => "Internal",
        };
        f.write_str(name)
    }
}

impl std::error::Error for SidekickError {}

/// Maps an isideload `rootcause` report (the error type of every Apple
/// auth/dev/anisette call) to its FFI classification.
///
/// Classification order (heuristic, documented in `docs/PROGRESS.md`):
/// 1. any `SideloadError::AuthWithMessage` context -> [`SidekickError::AuthError`];
/// 2. the formatted chain mentions "anisette" (case-insensitive) ->
///    [`SidekickError::AnisetteError`] (isideload wraps every anisette
///    step in a context containing the word, e.g. "Failed to get anisette
///    data for login");
/// 3. any `reqwest::Error` / `reqwest_middleware::Error` context ->
///    [`SidekickError::NetworkError`];
/// 4. anything else -> [`SidekickError::Internal`].
///
/// Logs the full chain before classifying. Never logs secrets: the chain
/// contains Apple status codes and transport diagnostics only.
pub fn map_isideload_report(report: &rootcause::Report) -> SidekickError {
    let chain = report.to_string();
    log::warn!("apple auth/dev failure: {chain}");

    let mut is_auth = false;
    let mut is_network = false;
    for r in report.iter_reports() {
        if matches!(
            r.downcast_current_context::<isideload::SideloadError>(),
            Some(isideload::SideloadError::AuthWithMessage(..))
        ) {
            is_auth = true;
        }
        if r.downcast_current_context::<reqwest::Error>().is_some()
            || r.downcast_current_context::<reqwest_middleware::Error>().is_some()
        {
            is_network = true;
        }
    }

    if is_auth {
        return SidekickError::AuthError;
    }
    if chain.to_lowercase().contains("anisette") {
        return SidekickError::AnisetteError;
    }
    if is_network {
        return SidekickError::NetworkError;
    }
    SidekickError::Internal
}

/// Logs an error and its full `source()` chain (the interesting payload of
/// wrapper errors like `IdeviceError::Socket` lives in the source, not in
/// `Display`). Never logs secrets: these are transport/lockdown errors only.
fn log_error_chain(prefix: &str, e: &dyn std::error::Error) {
    let mut msg = format!("{prefix}: {e}");
    let mut src = e.source();
    while let Some(s) = src {
        msg.push_str(&format!(" |caused by: {s}"));
        src = s.source();
    }
    log::warn!("{msg}");
}

/// Maps an `idevice` error to its FFI classification.
pub fn map_idevice_error(e: IdeviceError) -> SidekickError {
    match e {
        IdeviceError::UserDeniedPairing => SidekickError::TrustDenied,
        IdeviceError::PasswordProtected => SidekickError::PasswordProtected,
        IdeviceError::Timeout => SidekickError::Timeout,
        // PairingDialogResponsePending is driven by our own retry loop in
        // `DeviceHandle::pair`; if it ever leaks here, surface it as pending.
        IdeviceError::PairingDialogResponsePending => SidekickError::TrustPending,
        other => {
            log_error_chain("lockdown/idevice error", &other);
            SidekickError::LockdownError
        }
    }
}

/// Maps a transport-level `io::Error` (USB bulk ioctls, mux framing, ...).
pub fn map_io_error(e: std::io::Error) -> SidekickError {
    use std::io::ErrorKind;
    match e.kind() {
        ErrorKind::TimedOut => SidekickError::Timeout,
        ErrorKind::ConnectionRefused
        | ErrorKind::ConnectionReset
        | ErrorKind::NotConnected
        | ErrorKind::BrokenPipe => SidekickError::UsbError,
        other => {
            log_error_chain(&format!("USB/IO error (kind {other})"), &e);
            SidekickError::UsbError
        }
    }
}