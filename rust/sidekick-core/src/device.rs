//! The connected-device handle: mux + lockdown + pairing lifecycle behind FFI.
//!
//! Threading model: every FFI method locks `State`, then runs one blocking
//! `Runtime::block_on`. The mutex guarantees a single driver of the
//! current-thread runtime at any time. To keep the borrow checker happy
//! across the guard's `Deref`, each method destructures `&mut *guard` into
//! per-field references before entering `block_on`.

use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Duration;

use idevice::pairing_file::PairingFile;
use idevice::services::amfi::AmfiClient;
use idevice::services::installation_proxy::InstallationProxyClient;
use idevice::services::lockdown::LockdownClient;
use idevice::{Idevice, IdeviceService, ReadWrite};
use sidekick_usbmux::{MuxDevice, MuxHandle, UsbEndpoints};
use tokio::io::AsyncWriteExt;

use crate::canonical_pair;
use crate::errors::{map_idevice_error, map_io_error, SidekickError};
use crate::model_names::friendly_name;

/// How long `pair()` waits for the user to tap "Trust" before giving up.
const PAIR_TIMEOUT: Duration = Duration::from_secs(60);

/// Lockdown service port (verified in usbmuxd / lockdown headers).
const LOCKDOWN_PORT: u16 = 62078;
/// AMFI service for the Developer Mode option (iOS 16+).
const AMFI_SERVICE: &str = "com.apple.amfi.lockdown";

/// Internal state guarded by a mutex; every FFI method locks it first.
/// How the device is reachable: over USB (muxed on the single device fd
/// Kotlin owns) or over TCP (lockdown port 62078, Wi-Fi syncing). Both
/// transports speak the same lockdown protocol once connected.
enum Transport {
    Usb(MuxDevice),
    Tcp(IpAddr),
}

/// M5: the device side of the install/sign flow, decoupled from the device
/// mutex. `Usb` carries a cloneable mux handle (the flow multiplexes over
/// it); `Tcp` only needs the address (the flow dials fresh connections).
pub(crate) enum DeviceSession {
    Usb(MuxHandle),
    Tcp(IpAddr),
}

impl Transport {
    /// Opens a fresh connection to `port`. USB multiplexes over the device
    /// fd; TCP dials the address directly (lockdown port, or a service port
    /// lockdown reported). The stream is boxed into the trait object
    /// `Idevice::new` consumes.
    async fn connect(&self, port: u16) -> Result<Box<dyn ReadWrite>, SidekickError> {
        match self {
            Transport::Usb(mux) => {
                let conn = mux.connect(port).map_err(map_io_error)?;
                Ok(Box::new(conn))
            }
            Transport::Tcp(addr) => {
                let stream = tokio::net::TcpStream::connect((*addr, port)).await.map_err(
                    |e| {
                        log::warn!("connessione TCP a {addr}:{port} fallita: {e}");
                        SidekickError::NetworkError
                    },
                )?;
                Ok(Box::new(stream))
            }
        }
    }

    /// Releases transport resources. USB: stops and joins the mux read
    /// thread. TCP: nothing — connections are owned by their callers.
    fn close(&mut self) {
        if let Transport::Usb(mux) = self {
            mux.close();
        }
    }
}

struct State {
    transport: Transport,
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
/// M8: an app installed on the device, as reported by the device's
/// `installation_proxy` service. `display_name`/`version`/`application_type`
/// are best effort: installd does not report them on every iOS version, so
/// they may be empty (the UI falls back to the bundle id).
pub struct InstalledApp {
    pub bundle_id: String,
    pub display_name: String,
    pub version: String,
    /// "User", "System", "Hosted"... as reported by the device; empty when unknown.
    pub application_type: String,
}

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

        let transport = Transport::Usb(mux);
        let (lockdown, udid) = rt.block_on(connect_lockdown(&transport))?;

        let mut state = State {
            transport,
            lockdown: Some(lockdown),
            udid,
            usb_serial: serial_number,
            pairing_dir: PathBuf::from(pairing_dir),
            paired: false,
            closed: false,
            rt,
        };

        // Best effort: if a stored pairing record exists, restore the session.
        let restored = restore_stored(&mut state);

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

    /// M5.1: opens a device over TCP (Wi-Fi syncing, lockdown port 62078).
    /// The UDID is read from the pre-trust lockdown connection and used to
    /// find the stored pairing record; without a record the handle opens
    /// untrusted and `pair()`/trust is required before any real operation.
    pub fn new_tcp(ip_addr: IpAddr, pairing_dir: String) -> Result<Self, SidekickError> {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|e| {
                log::error!("impossibile avviare il runtime: {e}");
                SidekickError::Internal
            })?;

        let transport = Transport::Tcp(ip_addr);
        let (lockdown, udid) = rt.block_on(connect_lockdown(&transport))?;

        let mut state = State {
            transport,
            lockdown: Some(lockdown),
            udid,
            usb_serial: String::new(),
            pairing_dir: PathBuf::from(pairing_dir),
            paired: false,
            closed: false,
            rt,
        };

        let restored = restore_stored(&mut state);

        log::info!("dispositivo TCP aperto: udid={} paired={restored}", state.udid);

        Ok(Self {
            inner: Mutex::new(state),
        })
    }
}

/// Best effort: restores the stored pairing session when a record exists
/// for this UDID; drops stale records so the next run re-pairs cleanly.
/// Returns whether the session is now trusted.
fn restore_stored(state: &mut State) -> bool {
    let State {
        transport,
        lockdown,
        udid,
        paired,
        rt,
        pairing_dir,
        ..
    } = state;
    if let Some(pf) = crate::pairing::load(pairing_dir, udid) {
        log::info!("restoring stored pairing for {udid}");
        match rt.block_on(restore_session(transport, lockdown, paired, &pf)) {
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
}

/// Connects a fresh lockdown client over the transport and reads the UDID
/// (one of the few values lockdown serves before trust).
async fn connect_lockdown(transport: &Transport) -> Result<(LockdownClient, String), SidekickError> {
    log::debug!("lockdown: connect -> porta {LOCKDOWN_PORT}");
    let conn = transport.connect(LOCKDOWN_PORT).await?;
    log::debug!("lockdown: connesso, prima GetValue(UniqueDeviceID)");
    let idevice = Idevice::new(conn, "lockdown");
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
    transport: &Transport,
    lockdown: &mut Option<LockdownClient>,
    paired: &mut bool,
    pf: &PairingFile,
) -> Result<(), SidekickError> {
    // Drop the previous (untrusted) client before reconnecting.
    *lockdown = None;
    let mut client = connect_lockdown(transport).await?.0;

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
/// exist (iOS < 16).
///
/// The `StartService` query MUST run on a trusted (TLS) session: the device
/// rejects it on a plaintext connection with `SessionInactive` (observed
/// on-device). When a lockdown client is supplied we use it; otherwise we
/// fall back to a fresh untrusted connection (best effort only).
///
/// Some devices (observed on iPadOS) additionally require TLS on the AMFI
/// connection itself (`EnableServiceSSL: true`); we then upgrade in place
/// with the pairing record — the same mechanism as the lockdown session and
/// exactly what the crate's `IdeviceService::connect` does. AMFI only exists
/// on iOS 16+, so `legacy` is always false there.
async fn open_amfi(
    transport: &Transport,
    paired: Option<&mut LockdownClient>,
    pairing_dir: &Path,
    udid: &str,
) -> Result<Option<AmfiClient>, SidekickError> {
    // 1. Ask lockdown where the AMFI service listens.
    let (port, ssl) = if let Some(client) = paired {
        client
            .start_service(AMFI_SERVICE)
            .await
            .map_err(map_idevice_error)?
    } else {
        let conn = transport.connect(LOCKDOWN_PORT).await?;
        let idevice = Idevice::new(conn, "lockdown-query");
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

    // 2. Fresh connection to the AMFI port (mux channel or TCP dial).
    let conn = transport.connect(port).await?;
    let mut idevice = Idevice::new(conn, "amfi");

    // 3. Upgrade to TLS in place when the service demands it.
    if ssl {
        let Some(pf) = crate::pairing::load(pairing_dir, udid) else {
            log::warn!("AMFI service requires SSL but no pairing record found");
            return Err(SidekickError::NotPaired);
        };
        idevice
            .start_session(&pf, false)
            .await
            .map_err(map_idevice_error)?;
    }

    Ok(Some(AmfiClient::new(idevice)))
}

/// Opens a fresh installation_proxy client: asks lockdown for the service
/// port and connects to it (same start-service + optional TLS-upgrade
/// dance as [`open_amfi`]). Installation proxy is what powers
/// `Lookup`/`Uninstall`, the M8 device app management.
async fn open_installation_proxy(
    transport: &Transport,
    paired: Option<&mut LockdownClient>,
    pairing_dir: &Path,
    udid: &str,
) -> Result<InstallationProxyClient, SidekickError> {
    let service: String = InstallationProxyClient::service_name().into();

    // 1. Ask lockdown where the service listens (needs a trusted session,
    //    same rule as AMFI: plaintext StartService gets SessionInactive).
    let (port, ssl) = if let Some(client) = paired {
        client
            .start_service(&*service)
            .await
            .map_err(map_idevice_error)?
    } else {
        let conn = transport.connect(LOCKDOWN_PORT).await?;
        let idevice = Idevice::new(conn, "lockdown-query");
        let mut lockdown = LockdownClient::new(idevice);
        lockdown
            .start_service(&*service)
            .await
            .map_err(map_idevice_error)?
    };
    if port == 0 {
        log::error!("servizio installation_proxy non disponibile (porta 0)");
        return Err(SidekickError::Unsupported);
    }

    // 2. Fresh connection to the service port (mux channel or TCP dial).
    let conn = transport.connect(port).await?;
    let mut idevice = Idevice::new(conn, "installation-proxy");

    // 3. Upgrade to TLS in place when the service demands it.
    if ssl {
        let Some(pf) = crate::pairing::load(pairing_dir, udid) else {
            log::warn!("installation_proxy richiede SSL ma nessun pairing record trovato");
            return Err(SidekickError::NotPaired);
        };
        idevice
            .start_session(&pf, false)
            .await
            .map_err(map_idevice_error)?;
    }

    Ok(InstallationProxyClient::new(idevice))
}

/// Developer Mode status via AMFI action 3.
///
/// `Ok(None)` when the service is unavailable (iOS < 16): Developer Mode
/// info is best effort by design and never fails the caller's flow.
async fn amfi_developer_mode_status(
    transport: &Transport,
    paired: Option<&mut LockdownClient>,
    pairing_dir: &Path,
    udid: &str,
) -> Result<Option<bool>, SidekickError> {
    let Some(mut amfi) = open_amfi(transport, paired, pairing_dir, udid).await? else {
        return Ok(None);
    };
    let status = amfi
        .get_developer_mode_status()
        .await
        .map_err(map_idevice_error)?;
    Ok(Some(status))
}

/// Shows the "Developer Mode" settings option via AMFI action 0 (iOS 16+/18+).
async fn amfi_reveal_developer_mode(
    transport: &Transport,
    paired: Option<&mut LockdownClient>,
    pairing_dir: &Path,
    udid: &str,
) -> Result<(), SidekickError> {
    let Some(mut amfi) = open_amfi(transport, paired, pairing_dir, udid).await? else {
        return Err(SidekickError::Unsupported);
    };
    amfi.reveal_developer_mode_option_in_ui()
        .await
        .map_err(map_idevice_error)
}

/// The pairing sequence (canonical exchange in `canonical_pair.rs`):
/// 1. read the device public key + WiFi MAC from lockdown (served pre-trust);
/// 2. generate a fresh host identity and a correct certificate chain;
/// 3. run the lockdown `Pair` request on a SECOND mux connection, waiting up
///    to [`PAIR_TIMEOUT`] for the user to tap "Trust";
/// 4. persist the record (atomic, 0600), start the TLS session on the same
///    connection and enable Wi-Fi sync best-effort.
///
/// The exchange never touches the existing untrusted connection (conn1), so a
/// timeout or denial leaves it usable and no reconnect is needed. The
/// certificate chain is root CA + host/device leaves (the `idevice` crate
/// sends RootCertificate == HostCertificate, which the device rejects with
/// `InvalidPairRecord` — see `docs/PROGRESS.md`).
async fn pair_flow(
    mux: &MuxDevice,
    lockdown: &mut Option<LockdownClient>,
    pairing_dir: &Path,
    udid: &str,
    paired: &mut bool,
) -> Result<(), SidekickError> {
    // 1. Material the device serves before trust, over conn1.
    let (device_public_key, wifi_mac) = {
        let client = lockdown.as_mut().ok_or(SidekickError::NotPaired)?;
        let device_public_key = client
            .get_value(Some("DevicePublicKey"), None)
            .await
            .map_err(map_idevice_error)?
            .as_data()
            .ok_or_else(|| {
                log::error!("lockdown: DevicePublicKey not served");
                SidekickError::LockdownError
            })?
            .to_vec();
        // Best effort: the record simply omits the MAC when unknown.
        let wifi_mac = get_string(client, "WiFiAddress").await.unwrap_or_default();
        (device_public_key, wifi_mac)
    };

    // 2. Fresh host identity + certificate chain. Uppercase UUIDs: the values
    //    are persisted in the record and must match across restarts.
    let host_id = uuid::Uuid::new_v4().to_string().to_uppercase();
    let system_buid = uuid::Uuid::new_v4().to_string().to_uppercase();
    let material = canonical_pair::generate_material(&device_public_key)?;
    let request = canonical_pair::build_pair_request(
        &material,
        &host_id,
        &system_buid,
        &wifi_mac,
        "SideKick",
    );

    // 3. The exchange runs on a second connection; conn1 stays intact.
    let mut conn2 = mux.connect(LOCKDOWN_PORT).map_err(map_io_error)?;

    log::info!(
        "pairing: waiting for the Trust tap (up to {}s)",
        PAIR_TIMEOUT.as_secs()
    );
    // Resend-on-pending and the 60 s deadline are both inside the exchange
    // (canonical_pair::request_pair); there is deliberately no per-read
    // timeout — the mux read blocks until data or a USB error.
    let reply = match tokio::time::timeout(
        PAIR_TIMEOUT,
        canonical_pair::request_pair(&mut conn2, &request),
    )
    .await
    {
        Ok(Ok(reply)) => reply,
        Ok(Err(e)) => {
            // Denied / locked device / protocol error: RST conn2, keep conn1.
            let _ = conn2.shutdown().await;
            log::warn!("pairing failed: {e}");
            return Err(e);
        }
        Err(_elapsed) => {
            log::warn!("pairing timed out after {}s", PAIR_TIMEOUT.as_secs());
            let _ = conn2.shutdown().await;
            return Err(SidekickError::TrustPending);
        }
    };

    // 4. Persist the record before the TLS session so the pairing survives
    //    app restarts. The EscrowBag (when present) unlocks the device while
    //    locked; it is part of the record.
    let escrow_bag = reply
        .get("EscrowBag")
        .and_then(|v| v.as_data())
        .map(|b| b.to_vec());
    let pf = canonical_pair::build_pairing_file(
        &material,
        &host_id,
        &system_buid,
        &wifi_mac,
        udid,
        escrow_bag,
    )?;
    crate::pairing::save(pairing_dir, udid, &pf).map_err(|e| {
        log::error!("impossibile salvare il record di pairing: {e}");
        SidekickError::Internal
    })?;

    // 5. TLS session over the SAME connection (conn2), upgraded in place.
    //    Any `Ok` from start_session is success: the bool is the legacy flag
    //    (iOS < 5), NOT a success indicator.
    let idevice = Idevice::new(Box::new(conn2), "lockdown");
    let mut trusted = LockdownClient::new(idevice);
    let _legacy = match trusted.start_session(&pf).await {
        Ok(legacy) => legacy,
        Err(e) => {
            // Record no longer usable: delete it so the next run re-pairs.
            let _ = std::fs::remove_file(crate::pairing::record_path(pairing_dir, udid));
            *paired = false;
            return Err(map_idevice_error(e));
        }
    };
    *paired = true;
    *lockdown = Some(trusted);
    log::info!("pairing complete for {udid}");

    // 6. Wi-Fi sync best effort: a failure here must not fail the pairing.
    if let Some(client) = lockdown.as_mut() {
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
            transport,
            lockdown,
            udid,
            usb_serial,
            pairing_dir,
            paired,
            rt,
            ..
        } = &mut *guard;
        rt.block_on(async {
            let client = lockdown.as_mut().ok_or(SidekickError::NotPaired)?;

            let is_paired = *paired;

            // Developer mode via AMFI (best effort). The StartService query
            // needs the trusted session; unpaired the device answers
            // SessionInactive and we simply report false.
            let dev_mode = match amfi_developer_mode_status(transport, Some(&mut *client), pairing_dir, udid)
                .await
            {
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
    /// USB only: Wi-Fi devices must be paired over USB first (the pairing
    /// exchange needs the mux connection type; design decision in STATUS).
    pub fn pair(&self) -> Result<(), SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State {
            transport,
            lockdown,
            pairing_dir,
            udid,
            paired,
            rt,
            ..
        } = &mut *guard;
        match transport {
            Transport::Usb(mux) => {
                rt.block_on(pair_flow(mux, lockdown, pairing_dir, udid, paired))
            }
            Transport::Tcp(_) => {
                log::error!("pairing via Wi-Fi non supportato: serve una connessione USB");
                Err(SidekickError::Unsupported)
            }
        }
    }

    /// Whether a trusted lockdown session is currently established.
    pub fn is_paired(&self) -> bool {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.paired && !guard.closed
    }

    /// M4.4: everything the sign+install flow needs from the device side,
    /// taken under a short lock: a device session (USB mux handle or TCP
    /// address), the UDID and the pairing dir. The (long) install flow then
    /// runs WITHOUT holding this mutex, so the UI can still query the device
    /// state meanwhile.
    pub(crate) fn device_session(&self) -> Result<(DeviceSession, String, PathBuf), SidekickError> {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        if !guard.paired {
            return Err(SidekickError::NotPaired);
        }
        let session = match &guard.transport {
            Transport::Usb(mux) => DeviceSession::Usb(mux.handle()),
            Transport::Tcp(addr) => DeviceSession::Tcp(*addr),
        };
        Ok((session, guard.udid.clone(), guard.pairing_dir.clone()))
    }

    /// Asks the device to show the "Developer Mode" settings option.
    pub fn reveal_developer_mode_option(&self) -> Result<(), SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State {
            transport,
            lockdown,
            udid,
            pairing_dir,
            rt,
            ..
        } = &mut *guard;
        rt.block_on(amfi_reveal_developer_mode(
            transport,
            lockdown.as_mut(),
            pairing_dir,
            udid,
        ))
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

    /// M8: lists the apps installed on this device via `installation_proxy`
    /// (`Lookup`). `user_only` filters to user-installed apps; `false`
    /// returns everything (system apps included). Blocking: call from
    /// `Dispatchers.IO`, never the main thread.
    pub fn list_installed_apps(&self, user_only: bool) -> Result<Vec<InstalledApp>, SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State {
            transport,
            lockdown,
            udid,
            pairing_dir,
            rt,
            ..
        } = &mut *guard;
        rt.block_on(async {
            let mut proxy =
                open_installation_proxy(transport, lockdown.as_mut(), pairing_dir, udid).await?;
            let filter = if user_only { Some("User") } else { None };
            let apps = proxy
                .get_apps(filter, None)
                .await
                .map_err(map_idevice_error)?;
            let mut out: Vec<InstalledApp> = apps
                .into_iter()
                .map(|(bundle_id, info)| {
                    // installd key names vary across iOS versions: try the
                    // known candidates and take the first non-empty.
                    let field = |key: &str| {
                        info.as_dictionary()
                            .and_then(|dict| dict.get(key))
                            .and_then(|v| v.as_string())
                            .unwrap_or_default()
                            .to_string()
                    };
                    let display_name = ["CFBundleDisplayName", "Title", "DisplayName"]
                        .iter()
                        .map(|k| field(k))
                        .find(|v| !v.is_empty())
                        .unwrap_or_default();
                    let version = ["CFBundleShortVersionString", "Version", "BundleVersion"]
                        .iter()
                        .map(|k| field(k))
                        .find(|v| !v.is_empty())
                        .unwrap_or_default();
                    let application_type = field("ApplicationType");
                    InstalledApp {
                        display_name: if display_name.is_empty() {
                            bundle_id.clone()
                        } else {
                            display_name
                        },
                        version,
                        application_type,
                        bundle_id,
                    }
                })
                .collect();
            out.sort_by_key(|a| a.display_name.to_lowercase());
            log::info!(
                "installation_proxy: {} app elencate (user_only={user_only})",
                out.len()
            );
            Ok(out)
        })
    }

    /// M8: uninstalls an app from this device via `installation_proxy`
    /// (`Uninstall`). The app's container/data is NOT removed (matching the
    /// iOS "Offload unused apps" semantics at the service level). Blocking.
    pub fn uninstall_app(&self, bundle_id: String) -> Result<(), SidekickError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.closed {
            return Err(SidekickError::UsbError);
        }
        let State {
            transport,
            lockdown,
            udid,
            pairing_dir,
            rt,
            ..
        } = &mut *guard;
        rt.block_on(async {
            let mut proxy =
                open_installation_proxy(transport, lockdown.as_mut(), pairing_dir, udid).await?;
            proxy
                .uninstall(bundle_id.clone(), None)
                .await
                .map_err(map_idevice_error)?;
            log::info!("app disinstallata: {bundle_id}");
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
        // USB: stops and joins the mux read thread (the USB fd stays owned
        // by Kotlin and is closed by the caller). TCP: no-op.
        guard.transport.close();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// M5: a malformed IP is rejected before any I/O, with an honest error
    /// (no device, no network involved).
    #[test]
    fn tcp_open_rejects_malformed_ip() {
        let result = crate::open_device_tcp("not-an-ip".into(), "/tmp".into());
        match result {
            Ok(_) => panic!("a malformed IP must be rejected"),
            Err(e) => assert!(matches!(e, SidekickError::InvalidArgument)),
        }
    }

    /// M5: opening TCP against a dead address fails fast (nothing listens
    /// on 127.0.0.1:62078 in a test environment; the connect is refused).
    #[test]
    fn tcp_open_to_dead_port_fails() {
        let result = DeviceHandle::new_tcp(
            "127.0.0.1".parse().unwrap(),
            std::env::temp_dir().join("sidekick-tcp-test").display().to_string(),
        );
        match result {
            Ok(_) => panic!("connecting to a dead port must fail"),
            Err(e) => assert!(
                matches!(e, SidekickError::NetworkError | SidekickError::Timeout),
                "unexpected error variant: {e:?}"
            ),
        }
    }
}
