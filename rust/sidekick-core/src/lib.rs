//! SideKick core: real iOS device control (usbmux + lockdown) behind UniFFI.
//!
//! The Kotlin side (`UsbBridge`) owns the Android `UsbDeviceConnection` and
//! hands its raw file descriptor to [`open_device`]; everything above the USB
//! transport (mux framing, lockdown, pairing records) lives here.

uniffi::include_scaffolding!("sidekick");

mod canonical_pair;
mod device;
mod errors;
mod model_names;
mod pairing;

use sidekick_usbmux::UsbEndpoints;

// Re-export the FFI types at the crate root: the UniFFI scaffolding (included
// above) references `DeviceInfo`, `DeviceHandle` and `SidekickError` by name.
pub use crate::device::{DeviceInfo, DeviceHandle};
pub use crate::errors::SidekickError;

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
