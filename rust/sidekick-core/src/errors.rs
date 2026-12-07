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
            SidekickError::Internal => "Internal",
        };
        f.write_str(name)
    }
}

impl std::error::Error for SidekickError {}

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