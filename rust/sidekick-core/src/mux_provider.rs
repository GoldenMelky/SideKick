//! [`MuxProvider`]: an `idevice::IdeviceProvider` backed by our userspace mux.
//!
//! The sign + install flow (M4) talks to the device through the `idevice`
//! crate (lockdown, AFC, installation_proxy). Those APIs accept any
//! [`IdeviceProvider`]; this module adapts our own [`MuxHandle`] (from
//! `sidekick-usbmux`, no system usbmuxd involved) to that trait so the vendored
//! isideload code can reuse it unchanged.
//!
//! The provider owns a cloneable [`MuxHandle`] and the device's
//! [`PairingFile`]; every future it returns owns its own clones, so callers
//! can drop the provider while a connection is being established.
//! [`MuxHandle::connect`] blocks on the device's SYN-ACK, so it runs inside
//! `tokio::task::spawn_blocking` (the caller must therefore drive the future
//! on a tokio runtime — the global auth runtime used by M4.4).

use std::future::Future;
use std::pin::Pin;

use idevice::pairing_file::PairingFile;
use idevice::provider::IdeviceProvider;
use idevice::{Idevice, IdeviceError};
use sidekick_usbmux::MuxHandle;

/// An [`IdeviceProvider`] that opens connections through an existing
/// [`MuxHandle`] (userspace usbmux, one device).
pub struct MuxProvider {
    handle: MuxHandle,
    pairing_file: PairingFile,
    label: String,
}

impl MuxProvider {
    /// Builds a provider for the device behind `handle`.
    ///
    /// `pairing_file` is the record persisted for this device (see
    /// [`crate::pairing`]); `label` identifies the connection in logs
    /// (typically the device name or UDID).
    pub fn new(handle: MuxHandle, pairing_file: PairingFile, label: impl Into<String>) -> Self {
        Self {
            handle,
            pairing_file,
            label: label.into(),
        }
    }
}

// Manual Debug: PairingFile derives Debug and would dump the host/root
// private keys into any log line. Print only non-secret metadata.
impl std::fmt::Debug for MuxProvider {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MuxProvider")
            .field("handle", &self.handle)
            .field("label", &self.label)
            .field("pairing_file", &"<redacted>")
            .finish()
    }
}

impl IdeviceProvider for MuxProvider {
    /// Opens a TCP-in-mux connection to `port` on the device and wraps it in
    /// an [`Idevice`]. The blocking mux handshake runs on the blocking pool.
    fn connect(
        &self,
        port: u16,
    ) -> Pin<Box<dyn Future<Output = Result<Idevice, IdeviceError>> + Send>> {
        let handle = self.handle.clone();
        let label = self.label.clone();
        Box::pin(async move {
            let conn = tokio::task::spawn_blocking(move || handle.connect(port))
                .await
                .map_err(|e| {
                    IdeviceError::InternalError(format!("mux connect task failed: {e}"))
                })?
                .map_err(IdeviceError::from)?;
            Ok(Idevice::new(Box::new(conn), label))
        })
    }

    fn label(&self) -> &str {
        &self.label
    }

    /// Returns a clone of the pairing record held by the provider.
    fn get_pairing_file(
        &self,
    ) -> Pin<Box<dyn Future<Output = Result<PairingFile, IdeviceError>> + Send>> {
        let pairing_file = self.pairing_file.clone();
        Box::pin(async move { Ok(pairing_file) })
    }
}

/// M5: either transport, one type. The install/sign flow needs a single
/// concrete `IdeviceProvider` (isideload's APIs are generic over it), so the
/// two providers are wrapped in this enum and every call delegates.
pub enum AnyProvider {
    Usb(MuxProvider),
    Tcp(idevice::provider::TcpProvider),
}

impl AnyProvider {
    /// Builds the provider matching `session` (see
    /// [`crate::device::DeviceSession`]).
    pub fn new(
        session: crate::device::DeviceSession,
        pairing_file: PairingFile,
        label: impl Into<String>,
    ) -> Self {
        let label = label.into();
        match session {
            crate::device::DeviceSession::Usb(handle) => AnyProvider::Usb(MuxProvider::new(
                handle,
                pairing_file,
                label.clone(),
            )),
            crate::device::DeviceSession::Tcp(addr) => AnyProvider::Tcp(
                idevice::provider::TcpProvider {
                    addr,
                    scope_id: None,
                    pairing_file,
                    label,
                },
            ),
        }
    }
}

// Manual Debug (same redaction rule as MuxProvider): PairingFile carries the
// host private key, which must never reach a log line.
impl std::fmt::Debug for AnyProvider {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AnyProvider::Usb(p) => f
                .debug_struct("AnyProvider::Usb")
                .field("inner", p)
                .finish(),
            AnyProvider::Tcp(p) => f
                .debug_struct("AnyProvider::Tcp")
                .field("addr", &p.addr)
                .field("label", &p.label)
                .field("pairing_file", &"<redacted>")
                .finish(),
        }
    }
}

impl IdeviceProvider for AnyProvider {
    fn connect(
        &self,
        port: u16,
    ) -> Pin<Box<dyn Future<Output = Result<Idevice, IdeviceError>> + Send>> {
        match self {
            AnyProvider::Usb(p) => p.connect(port),
            AnyProvider::Tcp(p) => p.connect(port),
        }
    }

    fn label(&self) -> &str {
        match self {
            AnyProvider::Usb(p) => p.label(),
            AnyProvider::Tcp(p) => p.label(),
        }
    }

    fn get_pairing_file(
        &self,
    ) -> Pin<Box<dyn Future<Output = Result<PairingFile, IdeviceError>> + Send>> {
        match self {
            AnyProvider::Usb(p) => p.get_pairing_file(),
            AnyProvider::Tcp(p) => p.get_pairing_file(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use idevice::pairing_file::PairingFile;
    use rustls::pki_types::CertificateDer;

    /// The provider must satisfy the full trait bound set (the trait itself
    /// already requires Unpin + Send + Sync + Debug).
    const _: fn() = || {
        fn assert_provider<P: IdeviceProvider>() {}
        assert_provider::<MuxProvider>();
        assert_provider::<AnyProvider>();
    };

    /// A PairingFile with dummy material — see `pairing::tests` for why the
    /// rustls path never validates it.
    fn dummy_pairing_file() -> PairingFile {
        PairingFile {
            device_certificate: CertificateDer::from(vec![0xDE, 0xAD, 0xBE, 0xEF]),
            host_private_key: b"SUPER-SECRET-HOST-KEY".to_vec(),
            host_certificate: CertificateDer::from(vec![0xCA, 0xFE]),
            root_private_key: b"SUPER-SECRET-ROOT-KEY".to_vec(),
            root_certificate: CertificateDer::from(vec![0xBA, 0xAA]),
            system_buid: "BUID-123".into(),
            host_id: "HOST-456".into(),
            escrow_bag: None,
            wifi_mac_address: "aa:bb:cc:dd:ee:ff".into(),
            udid: Some("00008112-001E28A40E8A401E".into()),
        }
    }

    fn test_provider() -> MuxProvider {
        MuxProvider::new(
            sidekick_usbmux::MuxHandle::dead_for_test(),
            dummy_pairing_file(),
            "iPad-test",
        )
    }

    /// Current-thread tokio runtime (the `rt` feature is enough); the
    /// production flow runs on the global auth runtime instead.
    fn rt() -> tokio::runtime::Runtime {
        tokio::runtime::Builder::new_current_thread()
            .build()
            .expect("build current-thread runtime")
    }

    #[test]
    fn label_is_returned_verbatim() {
        let p = test_provider();
        assert_eq!(p.label(), "iPad-test");
    }

    #[test]
    fn get_pairing_file_returns_a_clone_of_the_stored_record() {
        let p = test_provider();
        let pf = rt().block_on(p.get_pairing_file()).expect("pairing file");
        assert_eq!(pf.host_id, "HOST-456");
        assert_eq!(pf.system_buid, "BUID-123");
        assert_eq!(pf.host_private_key, dummy_pairing_file().host_private_key);
    }

    #[test]
    fn connect_on_a_dead_handle_fails_with_an_io_error() {
        // The dead handle reports NotConnected before any fd access, so this
        // exercises the provider's error mapping end to end on the host.
        let p = test_provider();
        let err = rt().block_on(p.connect(62078)).expect_err("must fail");
        assert!(
            matches!(err, IdeviceError::Socket(_)),
            "expected a socket/io error, got {err:?}"
        );
    }

    #[test]
    fn debug_does_not_leak_private_keys() {
        let p = test_provider();
        let dbg = format!("{p:?}");
        assert!(dbg.contains("iPad-test"), "label missing from Debug: {dbg}");
        assert!(dbg.contains("<redacted>"), "pairing file not redacted: {dbg}");
        assert!(!dbg.contains("SUPER-SECRET-HOST-KEY"));
        assert!(!dbg.contains("SUPER-SECRET-ROOT-KEY"));
    }

    // NOTE: the happy-path `connect` (SYN -> SYN-ACK -> Idevice) cannot be
    // unit-tested on the host: MuxDevice::open requires a real USB bulk fd.
    // It is covered by the M4 manual test on the iPad.
}