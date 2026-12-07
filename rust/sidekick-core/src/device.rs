//! The connected-device handle: mux + lockdown + pairing lifecycle behind FFI.
//!
//! Threading model: every FFI method locks `State`, then runs one blocking
//! `Runtime::block_on`. The mutex guarantees a single driver of the
//! current-thread runtime at any time. To keep the borrow checker happy
//! across the guard's `Deref`, each method destructures `&mut *guard` into
//! per-field references before entering `block_on`.

use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Duration;

use idevice::pairing_file::PairingFile;
use idevice::services::amfi::AmfiClient;
use idevice::services::lockdown::LockdownClient;
use idevice::Idevice;
use sidekick_usbmux::{MuxDevice, UsbEndpoints};

use crate::errors::{map_idevice_error, map_io_error, SidekickError};
use crate::model_names::friendly_name;

/// How long `pair()` waits for the user to tap "Trust" before giving up.
const PAIR_TIMEOUT: Duration = Duration::from_secs(60);

/// Lockdown service port (verified in usbmuxd / lockdown headers).
const LOCKDOWN_PORT: u16 = 62078;
/// AMFI service for the Developer Mode option (iOS 16+).
const AMFI_SERVICE: &str = "com.apple.amfi.lockdown";

/// Internal state guarded by a mutex; every FFI method locks it first.
struct State {
    mux: MuxDevice,
    /// Lockdown connection (untrusted at open; replaced by a trusted one
    /// after a successful pairing).
    lockdown: Option<LockdownClient>,
    /// UDID read at open time (served pre-trust by lockdown).
    udid: String,
    /// USB descriptor serial passed from Kotlin at open time.
    usb_serial: String,
    pairing_dir: PathBuf,
    paired: bool,
    closed: bool,
    rt: tokio::runtime::Runtime,
}

/// Real device properties read from lockdown (never fabricated). Fields that
/// are not available on a given device/iOS version carry documented
/// sentinels: empty string or 0 (see `sidekick.udl`).
pub struct DeviceInfo {
    /// UniqueDeviceID from lockdown.
    pub udid: String,
    /// DeviceName from lockdown.
    pub name: String,
    /// Raw ProductType identifier, e.g. "iPad14,8".
    pub product_type: String,
    /// Friendly marketing name derived from ProductType; falls back to the
    /// raw ProductType when unknown.
    pub friendly_name: String,
    /// ProductVersion from lockdown, e.g. "18.2".
    pub os_version: String,
    /// SerialNumber: lockdown value when available, else the USB descriptor
    /// serial passed at open time; "N/D" when neither.
    pub serial_number: String,
    /// UniqueChipID formatted as 0x..., or "N/D" when the device does not
    /// expose it (common on modern hardware over raw USB).
    pub ecid: String,
    /// TotalDiskCapacity in bytes (com.apple.disk_usage); 0 when unknown.
    pub total_bytes: u64,
    /// TotalDataAvailable in bytes (com.apple.disk_usage); 0 when unknown.
    pub available_bytes: u64,
    /// AMFI developer-mode status (iOS 16+); false when unavailable.
    pub developer_mode: bool,
    /// Whether a trusted lockdown session is established.
    pub paired: bool,
}

/// FFI handle for a connected iOS device (declared in `sidekick.udl`).
/// All methods block the calling thread: Kotlin calls them from
/// `Dispatchers.IO`, never the main thread.
pub struct DeviceHandle {
    inner: Mutex<State>,
}

impl DeviceHandle {
    /// Performs the mux handshake, connects lockdown and restores a stored
    /// pairing session when one exists for this device.
    pub fn new(
        fd: i32,
        endpoints: UsbEndpoints,
        pairing_dir: String,
        serial_number: String,
    ) -> Result<Self, SidekickError> {
        let mux = MuxDevice::open(fd, endpoints).map_err(map_io_error)?;

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|e| {
                log::error!("impossibile avviare il runtime: {e}");
                SidekickError::Internal
            })?;

        let (lockdown, udid) = rt.block_on(connect_lockdown(&mux))?;

        let mut state = State {
            mux,
            lockdown: Some(lockdown),
            udid,
            usb_serial: serial_number,
            pairing_dir: PathBuf::from(pairing_dir),
            paired: false,
            closed: false,
            rt,
        };

        // Best effort: if a stored pairing record exists, restore the session.
        let restored = {
            let State {
                mux,
                lockdown,
                udid,
                paired,
                rt,
                pairing_dir,
                ..
            } = &mut state;
            if let Some(pf) = crate::pairing::load(pairing_dir, udid) {
                log::info!("restoring stored pairing for {udid}");
                match rt.block_on(restore_session(mux, lockdown, paired, &pf)) {
                    Ok(()) => true,
                    Err(e) => {
                        // Stale record: drop it so the next run re-pairs cleanly.
                        log::warn!("stored pairing invalid for {udid}: {e}; removing record");
                        let _ = std::fs::remove_file(crate::pairing::record_path(pairing_dir, udid));
                        false
                    }
                }
            } else {
                false
            }
        };

        log::info!(
            "device opened: udid={} paired={restored} serial={}",
            state.udid,
            if state.usb_serial.is_empty() {
                "N/D"
            } else {
                &state.usb_serial
            }
        );

        Ok(Self {
            inner: Mutex::new(state),
        })
    }
}

/// Connects a fresh lockdown client over the mux and reads the UDID
/// (one of the few values lockdown serves before trust).
async fn connect_lockdown(mux: &MuxDevice) -> Result<(LockdownClient, String), SidekickError> {
    log::debug!("lockdown: connect mux -> porta {LOCKDOWN_PORT}");
    let conn = mux.connect(LOCKDOWN_PORT).map_err(map_io_error)?;
    log::debug!("lockdown: connesso, prima GetValue(UniqueDeviceID)");
    let idevice = Idevice::new(Box::new(conn), "lockdown");
    let mut lockdown = LockdownClient::new(idevice);

    let udid = lockdown
        .get_value(Some("UniqueDeviceID"), None)
        .await
        .map_err(map_idevice_error)?
        .as_string()
        .unwrap_or_default()
        .to_string();
    if udid.is_empty() {
        log::error!("dispositivo senza UniqueDeviceID");
        return Err(SidekickError::LockdownError);
    }
    log::debug!("lockdown: UDID letto ({} caratteri)", udid.len());
    Ok((lockdown, udid))
}

/// Establishes a trusted session from a pairing record (session restore).
async fn restore_session(
    mux: &MuxDevice,
    lockdown: &mut Option<LockdownClient>,
    paired: &mut bool,
    pf: &PairingFile,
) -> Result<(), SidekickError> {
    // Drop the previous (untrusted) client before reconnecting.
    *lockdown = None;
    let mut client = connect_lockdown(mux).await?.0;

    // `start_session` returns `Ok(legacy)` where legacy = ProductVersion
    // major < 5: on modern iOS it returns `Ok(false)` on SUCCESS (the TLS
    // session is up either way). Any `Ok` means success; `Err` means the
    // record is no longer valid and the caller drops it.
    let _legacy = client.start_session(pf).await.map_err(map_idevice_error)?;
    *paired = true;
    *lockdown = Some(client);
    Ok(())
}

/// Reads one lockdown value as a string, or `None` when missing.
async fn get_string(lockdown: &mut LockdownClient, key: &str) -> Option<String> {
    match lockdown.get_value(Some(key), None).await {
        Ok(v) => v.as_string().map(|s| s.to_string()),
        Err(e) => {
            log::debug!("lockdown GetValue({key}) failed: {e}");
            None
        }
    }
}

/// Reads TotalDiskCapacity / TotalDataAvailable (bytes) from lockdown.
/// `None` when the domain is unavailable or reports nothing.
async fn read_disk_usage(lockdown: &mut LockdownClient) -> Option<(u64, u64)> {
    let domain = Some("com.apple.disk_usage");
    let total = lockdown
        .get_value(Some("TotalDiskCapacity"), domain)
        .await
        .ok()
        .and_then(|v| {
            v.as_unsigned_integer()
                .or_else(|| v.as_signed_integer().map(|n| n as u64))
        })
        .unwrap_or(0);
    let avail = lockdown
        .get_value(Some("TotalDataAvailable"), domain)
        .await
        .ok()
        .and_then(|v| {
            v.as_unsigned_integer()
                .or_else(|| v.as_signed_integer().map(|n| n as u64))
        })
        .unwrap_or(0);
    if total == 0 && avail == 0 {
        return None;
    }
    Some((total, avail))
}

/// Opens a fresh AMFI client: asks lockdown for the service port, then
/// connects to it over the mux. Returns `None` when the service does not
/// exist (iOS < 16); fails with `Unsupported` when it demands TLS, which we
/// do not serve over USB.
async fn open_amfi(mux: &MuxDevice) -> Result<Option<AmfiClient>, SidekickError> {
    // 1. Ask lockdown where the AMFI service listens.
    let (port, ssl) = {
        let conn = mux.connect(LOCKDOWN_PORT).map_err(map_io_error)?;
        let idevice = Idevice::new(Box::new(conn), "lockdown-query");
        let mut lockdown = LockdownClient::new(idevice);
        lockdown
            .start_service(AMFI_SERVICE)
            .await
            .map_err(map_idevice_error)?
    };
    if port == 0 {
        log::warn!("AMFI service not available (port 0)");
        return Ok(None);
    }
    if ssl {
        // SSL would require pairing certificates; over USB AMFI is served
        // in plaintext. Treat a TLS demand as unsupported.
        log::warn!("AMFI service requested SSL over USB; unsupported");
        return Err(SidekickError::Unsupported);
    }

    // 2. Fresh mux connection to the AMFI port.
    let conn = mux.connect(port).map_err(map_io_error)?;
    let idevice = Idevice::new(Box::new(conn), "amfi");
    Ok(Some(AmfiClient::new(idevice)))
}

/// Developer Mode status via AMFI action 3.
///
/// `Ok(None)` when the service is unavailable (iOS < 16): Developer Mode
/// info is best effort by design and never fails the caller's flow.
async fn amfi_developer_mode_status(mux: &MuxDevice) -> Result<Option<bool>, SidekickError> {
    let Some(mut amfi) = open_amfi(mux).await? else {
        return Ok(None);
    };
    let status = amfi
        .get_developer_mode_status()
        .await
        .map_err(map_idevice_error)?;
    Ok(Some(status))
}

/// Shows the "Developer Mode" settings option via AMFI action 0 (iOS 16+/18+).
async fn amfi_reveal_developer_mode(mux: &MuxDevice) -> Result<(), SidekickError> {
    let Some(mut amfi) = open_amfi(mux).await? else {
        return Err(SidekickError::Unsupported);
    };
    amfi.reveal_developer_mode_option_in_ui()
        .await
        .map_err(map_idevice_error)
}

/// The pairing sequence: generate a host identity, send the lockdown `Pair`
/// request and wait up to [`PAIR_TIMEOUT`] for the user to tap "Trust".
///
/// On success the pairing record is persisted (atomic, 0600) and a trusted
/// session is started; Wi-Fi sync is then enabled best-effort. On timeout the
/// half-finished lockdown connection is replaced with a fresh untrusted one
/// so later calls keep working.
async fn pair_flow(
    mux: &MuxDevice,
    lockdown: &mut Option<LockdownClient>,
    pairing_dir: &Path,
    udid: &str,
    paired: &mut bool,
) -> Result<(), SidekickError> {
    let host_id = uuid::Uuid::new_v4().to_string();
    let system_buid = uuid::Uuid::new_v4().to_string();

    log::info!(
        "pairing: waiting for the Trust tap (up to {}s)",
        PAIR_TIMEOUT.as_secs()
    );

    // `LockdownClient::pair` resends the *same* request while the dialog is
    // pending (one Trust prompt, stable host identity); our deadline drops
    // the future if the user never taps.
    let pf = {
        let client = lockdown
            .as_mut()
            .ok_or(SidekickError::NotPaired)?;
        match tokio::time::timeout(
            PAIR_TIMEOUT,
            client.pair(host_id.as_str(), system_buid.as_str(), None),
        )
        .await
        {
            Ok(Ok(pf)) => pf,
            Ok(Err(e)) => {
                log::warn!("pairing failed: {e}");
                return Err(map_idevice_error(e));
            }
            Err(_elapsed) => {
                log::warn!("pairing timed out after {}s", PAIR_TIMEOUT.as_secs());
                // The pair exchange was dropped mid-flight; replace the
                // connection so later calls see a clean, untrusted session.
                *lockdown = None;
                match connect_lockdown(mux).await {
                    Ok((lc, _)) => *lockdown = Some(lc),
                    Err(e) => log::warn!("lockdown not re-established after timeout: {e}"),
                }
                return Err(SidekickError::TrustPending);
            }
        }
    };

    // Persist the record (atomic, 0600) before starting the session so the
    // pairing survives app restarts.
    let record_udid = pf.udid.clone().unwrap_or_else(|| udid.to_string());
    crate::pairing::save(pairing_dir, &record_udid, &pf).map_err(|e| {
        log::error!("impossibile salvare il record di pairing: {e}");
        SidekickError::Internal
    })?;

    // Start a trusted session with the freshly created record.
    let client = lockdown.as_mut().ok_or(SidekickError::NotPaired)?;
    match client.start_session(&pf).await {
        Ok(true) => {
            *paired = true;
            log::info!("pairing complete for {record_udid}");
        }
        Ok(false) => {
            *paired = false;
            log::warn!("sessione non avviata dopo il pairing");
            return Err(SidekickError::NotPaired);
        }
        Err(e) => {
            // Stale record: delete it so the next run re-pairs cleanly.
            let _ = std::fs::remove_file(crate::pairing::record_path(pairing_dir, &record_udid));
            *paired = false;
            return Err(map_idevice_error(e));
        }
    }

    // Wi-Fi sync best effort: a failure here must not fail the pairing.
    match client
        .set_value(
            "EnableWifiConnections",
            plist::Value::Boolean(true),
            Some("com.apple.mobile.wireless_lockdown"),
        )
        .await
    {
        Ok(_) => log::info!("wifi sync enabled after pairing"),
        Err(e) => log::warn!("could not enable wifi sync after pairing: {e}"),
    }

    Ok(())
}

impl DeviceHandle {
    /// Reads the full device info. Restores a stored pairing session when a
    /// valid pairing record exists for this UDID.
    pub fn get_device_info(&self) -> Result<DeviceInfo, SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State {
            mux,
            lockdown,
            udid,
            usb_serial,
            paired,
            rt,
            ..
        } = &mut *guard;
        rt.block_on(async {
            let client = lockdown.as_mut().ok_or(SidekickError::NotPaired)?;

            let is_paired = *paired;

            // Developer mode via AMFI (best effort; needs no pairing).
            let dev_mode = match amfi_developer_mode_status(mux).await {
                Ok(v) => v.unwrap_or(false),
                Err(e) => {
                    log::debug!("AMFI status unavailable: {e}");
                    false
                }
            };

            // Storage: com.apple.disk_usage requires a trusted session.
            let (total_bytes, available_bytes) = if is_paired {
                read_disk_usage(client).await.unwrap_or((0, 0))
            } else {
                (0, 0)
            };

            // Identity values require a trusted session; when untrusted we
            // report honest sentinels instead of guessing.
            let name = if is_paired {
                get_string(client, "DeviceName").await.unwrap_or_default()
            } else {
                String::new()
            };
            let product_type = if is_paired {
                get_string(client, "ProductType").await.unwrap_or_default()
            } else {
                String::new()
            };
            let os_version = if is_paired {
                get_string(client, "ProductVersion").await.unwrap_or_default()
            } else {
                String::new()
            };

            // ECID: UniqueChipID over lockdown when exposed (not on all
            // devices); honest "N/D" otherwise. Never fabricated.
            let ecid = if is_paired {
                client
                    .get_value(Some("UniqueChipID"), None)
                    .await
                    .ok()
                    .and_then(|v| {
                        v.as_unsigned_integer()
                            .or_else(|| v.as_signed_integer().map(|n| n as u64))
                            .map(|n| format!("{n:#x}"))
                            .or_else(|| v.as_string().map(|s| s.to_string()))
                    })
                    .unwrap_or_else(|| "N/D".into())
            } else {
                "N/D".into()
            };

            // Serial: lockdown when paired, else the USB descriptor serial.
            let serial_number = if is_paired {
                get_string(client, "SerialNumber")
                    .await
                    .filter(|s| !s.is_empty())
            } else {
                None
            }
            .or_else(|| {
                if usb_serial.is_empty() {
                    None
                } else {
                    Some(usb_serial.clone())
                }
            })
            .unwrap_or_else(|| "N/D".into());

            let udid_value = if !udid.is_empty() {
                udid.clone()
            } else {
                client
                    .get_value(Some("UniqueDeviceID"), None)
                    .await
                    .ok()
                    .and_then(|v| v.as_string().map(|s| s.to_string()))
                    .unwrap_or_default()
            };

            let friendly = if product_type.is_empty() {
                String::new()
            } else {
                friendly_name(&product_type)
            };

            Ok(DeviceInfo {
                udid: udid_value,
                name,
                product_type,
                friendly_name: friendly,
                os_version,
                serial_number,
                ecid,
                total_bytes,
                available_bytes,
                developer_mode: dev_mode,
                paired: is_paired,
            })
        })
    }

    /// Pairs with the device and waits up to ~60 s for the "Trust" tap.
    pub fn pair(&self) -> Result<(), SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State {
            mux,
            lockdown,
            pairing_dir,
            udid,
            paired,
            rt,
            ..
        } = &mut *guard;
        rt.block_on(pair_flow(mux, lockdown, pairing_dir, udid, paired))
    }

    /// Whether a trusted lockdown session is currently established.
    pub fn is_paired(&self) -> bool {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.paired && !guard.closed
    }

    /// Asks the device to show the "Developer Mode" settings option.
    pub fn reveal_developer_mode_option(&self) -> Result<(), SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State { mux, rt, .. } = &mut *guard;
        rt.block_on(amfi_reveal_developer_mode(mux))
    }

    /// Enables/disables Wi-Fi sync (requires pairing).
    pub fn set_wifi_sync(&self, enable: bool) -> Result<(), SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State { lockdown, rt, .. } = &mut *guard;
        rt.block_on(async {
            let client = lockdown.as_mut().ok_or(SidekickError::NotPaired)?;
            client
                .set_value(
                    "EnableWifiConnections",
                    plist::Value::Boolean(enable),
                    Some("com.apple.mobile.wireless_lockdown"),
                )
                .await
                .map_err(map_idevice_error)?;
            log::info!(
                "wifi sync {}",
                if enable { "enabled" } else { "disabled" }
            );
            Ok(())
        })
    }

    /// Tears down the lockdown connection and stops the mux read thread.
    /// Idempotent. Named `shutdown`, not `close`: uniffi 0.33 generated
    /// interfaces are `AutoCloseable` and a UDL method called `close`
    /// collides with the generated `AutoCloseable.close()` (two overloads,
    /// CONFLICTING_OVERLOADS in Kotlin).
    pub fn shutdown(&self) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return;
        }
        guard.closed = true;
        guard.lockdown = None;
        // Stops and joins the mux read thread; the USB fd stays owned by
        // Kotlin and is closed by the caller.
        guard.mux.close();
    }
}
