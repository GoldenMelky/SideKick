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
pub use crate::device::{DeviceInfo, DeviceHandle};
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

// Install surface (M4.4): the scaffolding calls `sign_only_app` and
// `DeviceHandle::install_app` by bare name and references the
// `InstallProgressBridge` trait and the `InstallStep` enum by name — all
// resolved at the crate root (the UDL enums are placeholders consumed by
// the derive, exactly like `SidekickError`).
pub use crate::install::{InstallProgressBridge, InstallStep, sign_only_app};

// IPA library (M3): `IpaInfo`/`IpaEditSpec` and the two operations are
// referenced by the scaffolding from the crate root.
pub use crate::ipa::{IpaEditSpec, IpaInfo, ipa_edit, ipa_parse};

/// Smoke-test function: proves the Rust -> Kotlin FFI pipeline end to end.
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

/// Routes `log` to Android logcat under the "SideKickCore" tag, once.
///
/// Never logs secrets: pairing records, key material and tokens must not be
/// passed to `log::*` anywhere in this crate (see `docs/PROGRESS.md`).
#[cfg(target_os = "android")]
fn init_logging() {
    use android_logger::Config;
    android_logger::init_once(
        Config::default()
            .with_tag("SideKickCore")
            .with_max_level(log::LevelFilter::Debug),
    );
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
