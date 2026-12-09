//! SideKick core: real iOS device control (usbmux + lockdown) behind UniFFI.
//!
//! The Kotlin side (`UsbBridge`) owns the Android `UsbDeviceConnection` and
//! hands its raw file descriptor to [`open_device`]; everything above the USB
//! transport (mux framing, lockdown, pairing records) lives here.

uniffi::include_scaffolding!("sidekick");

mod apple_auth;
mod canonical_pair;
mod device;
mod errors;
// Sign + install pipeline (M4.4): `sign_only_app` + `DeviceHandle::install_app`.
mod install;
mod ipa;
mod model_names;
mod mux_provider;
mod pairing;
mod vault;

use sidekick_usbmux::UsbEndpoints;

// Re-export the FFI types at the crate root: the UniFFI scaffolding (included
// above) references `DeviceInfo`, `DeviceHandle` and `SidekickError` by name.
pub use crate::device::{DeviceInfo, DeviceHandle, InstalledApp};
pub use crate::errors::SidekickError;

// Apple auth surface (M2): the scaffolding references `AppleAccountInfo` and
// the `TwoFactorBridge` trait by name, and calls the auth functions by bare
// name — everything resolves at the crate root where `include_scaffolding!`
// expands. `TwoFactorBridge` is hand-written (uniffi 0.33 UDL mode generates
// only the vtable + the handler impl against the trait, never the trait
// itself — verified in uniffi_macros 0.33 `export_for_udl`, keep_input=false).
pub use crate::apple_auth::{
    AppleAccountInfo, TwoFactorBridge, apple_login, apple_logout, apple_restore_session,
    apple_test_anisette,
};
// The vault bridge trait (M4.3): the scaffolding references `VaultBridge` by
// name from the crate root, exactly like `TwoFactorBridge`.
pub use crate::vault::VaultBridge;

// M6.2: the pairing crypto bridge trait, same scaffolding resolution.
pub use crate::pairing::PairingCryptoBridge;

/// M6.2: registers the Keystore-backed crypto used to encrypt pairing
/// records at rest (UDL `set_pairing_crypto`; scaffolding entry point).
pub fn set_pairing_crypto(bridge: Box<dyn PairingCryptoBridge>) {
    crate::pairing::set_crypto_bridge(std::sync::Arc::from(bridge));
}

// Install surface (M4.4): the scaffolding calls `sign_only_app` and
// `DeviceHandle::install_app` by bare name and references the
// `InstallProgressBridge` trait and the `InstallStep` enum by name — all
// resolved at the crate root (the UDL enums are placeholders consumed by
// the derive, exactly like `SidekickError`).
pub use crate::install::{
    ExportedIdentity, InstallProgressBridge, InstallStep, SigningIdentity, export_signing_identity,
    sign_only_app,
};

// IPA library (M3): `IpaInfo`/`IpaEditSpec` and the two operations are
// referenced by the scaffolding from the crate root.
pub use crate::ipa::{IpaEditSpec, IpaInfo, ipa_edit, ipa_parse};

/// Smoke-test function: proves the Rust -> Kotlin FFI pipeline end to end.
pub fn core_version() -> String {
    // First FFI call of the app bootstrap: make sure the logcat logger is
    // up before any other Rust log line is emitted (idempotent).
    #[cfg(target_os = "android")]
    init_logging();
    env!("CARGO_PKG_VERSION").to_string()
}

/// Routes `log` records to logcat under the "SideKickCore" tag, once, with
/// a runtime-adjustable minimum level (M6.1: the contract's `setLogLevel`
/// drives [`set_log_level`]).
///
/// Never logs secrets: pairing records, key material and tokens must not be
/// passed to `log::*` anywhere in this crate (see `docs/PROGRESS.md`).
#[cfg(target_os = "android")]
mod logcat {
    use android_log_sys::__android_log_write;
    use std::sync::atomic::{AtomicU8, Ordering};

    // NDK log priorities (android/log.h): android_log-sys only binds the
    // write function, the constants live here.
    const ANDROID_LOG_VERBOSE: i32 = 2;
    const ANDROID_LOG_DEBUG: i32 = 3;
    const ANDROID_LOG_INFO: i32 = 4;
    const ANDROID_LOG_WARN: i32 = 5;
    const ANDROID_LOG_ERROR: i32 = 6;

    /// Minimum level actually emitted; stores `log::LevelFilter` values.
    static MIN_LEVEL: AtomicU8 = AtomicU8::new(log::LevelFilter::Info as u8);

    pub fn set_min_level(level: log::LevelFilter) {
        MIN_LEVEL.store(level as u8, Ordering::Relaxed);
    }

    struct Logger;

    impl log::Log for Logger {
        fn enabled(&self, metadata: &log::Metadata) -> bool {
            metadata.level() as u8 >= MIN_LEVEL.load(Ordering::Relaxed)
        }

        fn log(&self, record: &log::Record) {
            if !self.enabled(record.metadata()) {
                return;
            }
            let priority = match record.level() {
                log::Level::Error => ANDROID_LOG_ERROR,
                log::Level::Warn => ANDROID_LOG_WARN,
                log::Level::Info => ANDROID_LOG_INFO,
                log::Level::Debug => ANDROID_LOG_DEBUG,
                log::Level::Trace => ANDROID_LOG_VERBOSE,
            };
            let message = record.args().to_string();
            let c_tag = std::ffi::CString::new("SideKickCore");
            let c_msg = std::ffi::CString::new(message);
            if let (Ok(tag), Ok(msg)) = (c_tag, c_msg) {
                // SAFETY: both CStrings are NUL-terminated and outlive the call.
                let _ = unsafe { __android_log_write(priority, tag.as_ptr(), msg.as_ptr()) };
            }
        }

        fn flush(&self) {}
    }

    static LOGGER: Logger = Logger;

    pub fn init() {
        // Idempotent: the second set_logger call fails and is ignored. The
        // facade max level stays Trace; the atomic filter above is what
        // `set_log_level` adjusts at runtime.
        let _ = log::set_logger(&LOGGER);
        log::set_max_level(log::LevelFilter::Trace);
    }
}

#[cfg(target_os = "android")]
fn init_logging() {
    logcat::init();
}

/// M6.1: sets the minimum level emitted by the "SideKickCore" logcat tag.
/// Values mirror `log::LevelFilter`: 3 = Info, 4 = Debug, 5 = Trace (the
/// contract's VERBOSE). Any other value falls back to Info. No-op on host.
pub fn set_log_level(level: u8) {
    #[cfg(target_os = "android")]
    logcat::set_min_level(match level {
        5 => log::LevelFilter::Trace,
        4 => log::LevelFilter::Debug,
        _ => log::LevelFilter::Info,
    });
    #[cfg(not(target_os = "android"))]
    let _ = level;
}

/// Opens an iOS device over a raw USB connection (see the UDL docs).
///
/// Returns a [`DeviceHandle`] whose methods block the calling thread: Kotlin
/// must call it from `Dispatchers.IO`, never the main thread.
pub fn open_device(
    fd: i32,
    ep_in: u32,
    ep_out: u32,
    max_packet_size: u32,
    pairing_dir: String,
    serial_number: String,
) -> Result<std::sync::Arc<DeviceHandle>, SidekickError> {
    #[cfg(target_os = "android")]
    init_logging();

    let endpoints = UsbEndpoints {
        ep_in,
        ep_out,
        max_packet_size,
    };
    let handle = DeviceHandle::new(fd, endpoints, pairing_dir, serial_number)?;
    Ok(std::sync::Arc::new(handle))
}

/// M5: opens a device over TCP (Wi-Fi syncing, lockdown port 62078; see the
/// UDL docs). Same blocking/threading contract as [`open_device`].
pub fn open_device_tcp(
    ip_address: String,
    pairing_dir: String,
) -> Result<std::sync::Arc<DeviceHandle>, SidekickError> {
    #[cfg(target_os = "android")]
    init_logging();

    let addr: std::net::IpAddr = ip_address.parse().map_err(|_| {
        log::error!("indirizzo IP non valido: {ip_address}");
        SidekickError::InvalidArgument
    })?;
    let handle = DeviceHandle::new_tcp(addr, pairing_dir)?;
    Ok(std::sync::Arc::new(handle))
}
