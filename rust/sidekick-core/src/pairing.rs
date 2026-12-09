//! Pairing-record persistence.
//!
//! One record per device UDID (`<pairing_dir>/<udid>.plist`), written
//! atomically (tmp + rename) with 0600 permissions because the file contains
//! the host private key. The directory itself is app-private storage passed
//! in from Kotlin (`context.filesDir`); nothing here ever logs key material.
//!
//! M6.2: when a [`PairingCryptoBridge`] is registered (Kotlin Keystore
//! AES-256-GCM), records are stored encrypted with a `SKP1` magic header and
//! the UDID as additional authenticated data. Plaintext records written by
//! older builds are upgraded on the first load that has a bridge. Without a
//! bridge (host tests, pre-registration window) the legacy plaintext format
//! is used unchanged.

use std::io;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use base64::Engine;
use idevice::pairing_file::PairingFile;

const B64: base64::engine::GeneralPurpose =
    base64::engine::GeneralPurpose::new(&base64::alphabet::STANDARD, base64::engine::general_purpose::NO_PAD);

/// Magic header marking an encrypted pairing record.
const MAGIC: &[u8; 4] = b"SKP1";

/// Keystore-backed crypto callback (M6.2), implemented in Kotlin.
///
/// Values cross the FFI boundary base64-encoded (same convention as
/// `VaultBridge`); `aad` is the device UDID. The Kotlin implementation MUST
/// NEVER throw (JNA): every failure returns `null`.
pub trait PairingCryptoBridge {
    fn encrypt(&self, plain_b64: String, aad: String) -> Option<String>;
    fn decrypt(&self, cipher_b64: String, aad: String) -> Option<String>;
}

/// Makes the JNA-backed bridge usable from any thread.
///
/// SAFETY: the Kotlin implementation (`PairingCryptoStore`) creates a fresh
/// `Cipher` per call and synchronises Keystore access, so shared use of the
/// underlying object is sound.
struct ThreadSafeBridge(Arc<dyn PairingCryptoBridge>);
unsafe impl Send for ThreadSafeBridge {}
unsafe impl Sync for ThreadSafeBridge {}

static BRIDGE: Mutex<Option<ThreadSafeBridge>> = Mutex::new(None);

/// Registers the crypto bridge (idempotent; the last registration wins).
pub fn set_crypto_bridge(bridge: Arc<dyn PairingCryptoBridge>) {
    *BRIDGE.lock().unwrap_or_else(|e| e.into_inner()) = Some(ThreadSafeBridge(bridge));
}

fn crypto_bridge() -> Option<Arc<dyn PairingCryptoBridge>> {
    BRIDGE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .map(|b| b.0.clone())
}

/// Path of the pairing record for `udid` inside `dir`.
pub fn record_path(dir: &Path, udid: &str) -> PathBuf {
    dir.join(format!("{udid}.plist"))
}

/// Loads the pairing record for `udid`, or `None` when missing/unparsable.
///
/// A record that fails to parse or decrypt is treated as absent (the caller
/// may delete it and re-pair); the reason is logged without dumping file
/// contents. A legacy plaintext record is upgraded to the encrypted format
/// when a bridge is registered.
pub fn load(dir: &Path, udid: &str) -> Option<PairingFile> {
    let path = record_path(dir, udid);
    let raw = match std::fs::read(&path) {
        Ok(bytes) => bytes,
        Err(e) => {
            if path.exists() {
                log::warn!("pairing record unreadable: {e}");
            }
            return None;
        }
    };

    if raw.starts_with(MAGIC) {
        let Some(bridge) = crypto_bridge() else {
            log::warn!("encrypted pairing record but no crypto bridge registered");
            return None;
        };
        let Some(plain_b64) = bridge.decrypt(B64.encode(&raw[MAGIC.len()..]), udid.to_string())
        else {
            log::warn!("pairing record decrypt failed for {udid}");
            return None;
        };
        let Ok(bytes) = B64.decode(plain_b64.as_bytes()) else {
            log::warn!("pairing record decrypt payload malformed for {udid}");
            return None;
        };
        match PairingFile::from_bytes(&bytes) {
            Ok(pf) => Some(pf),
            Err(e) => {
                log::warn!("pairing record {} unparsable: {e}", path.display());
                None
            }
        }
    } else {
        match PairingFile::from_bytes(&raw) {
            Ok(pf) => {
                // Legacy plaintext record: upgrade it when we can.
                if crypto_bridge().is_some() {
                    if let Err(e) = save(dir, udid, &pf) {
                        log::warn!("pairing upgrade for {udid} failed: {e}");
                    }
                }
                Some(pf)
            }
            Err(e) => {
                log::warn!("pairing record {} unreadable: {e}", path.display());
                None
            }
        }
    }
}

/// Serializes `pf` and stores it atomically at `record_path(dir, udid)`.
///
/// Encrypted (magic header + Keystore AES-GCM via the registered bridge)
/// when a bridge is available; plaintext plist otherwise.
pub fn save(dir: &Path, udid: &str, pf: &PairingFile) -> io::Result<()> {
    std::fs::create_dir_all(dir)?;
    let bytes = pf
        .clone()
        .serialize()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;

    let payload = match crypto_bridge() {
        Some(bridge) => {
            let cipher_b64 = bridge
                .encrypt(B64.encode(&bytes), udid.to_string())
                .ok_or_else(|| {
                    io::Error::new(io::ErrorKind::Other, "crypto bridge refused encrypt")
                })?;
            let cipher = B64
                .decode(cipher_b64.as_bytes())
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "bad cipher payload"))?;
            let mut out = Vec::with_capacity(MAGIC.len() + cipher.len());
            out.extend_from_slice(MAGIC);
            out.extend_from_slice(&cipher);
            out
        }
        None => bytes,
    };

    let final_path = record_path(dir, udid);
    let tmp_path = final_path.with_extension("plist.tmp");
    std::fs::write(&tmp_path, &payload)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&tmp_path, std::fs::Permissions::from_mode(0o600))?;
    }
    std::fs::rename(&tmp_path, &final_path)?;
    log::info!("pairing record stored for {udid}");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use idevice::pairing_file::PairingFile;
    use rustls::pki_types::CertificateDer;

    /// Builds a PairingFile with dummy (non-X.509) material. The rustls path
    /// of `idevice` only PEM-wraps / base64-decodes these, it never validates
    /// them, so a serialize -> from_bytes round trip is well-defined.
    fn dummy_pairing_file() -> PairingFile {
        PairingFile {
            device_certificate: CertificateDer::from(vec![0xDE, 0xAD, 0xBE, 0xEF]),
            host_private_key: vec![1, 2, 3, 4],
            host_certificate: CertificateDer::from(vec![0xCA, 0xFE]),
            root_private_key: vec![5, 6],
            root_certificate: CertificateDer::from(vec![0xBA, 0xAA]),
            system_buid: "BUID-123".into(),
            host_id: "HOST-456".into(),
            escrow_bag: Some(vec![7, 8, 9]),
            wifi_mac_address: "aa:bb:cc:dd:ee:ff".into(),
            udid: Some("00008112-001E28A40E8A401E".into()),
        }
    }

    #[test]
    fn record_path_uses_udid_plist() {
        let dir = Path::new("/data/data/app/files/pairing");
        assert_eq!(
            record_path(dir, "UDID-1"),
            Path::new("/data/data/app/files/pairing/UDID-1.plist")
        );
    }

    #[test]
    fn load_missing_returns_none() {
        let dir = std::env::temp_dir().join("sidekick-pairing-test-missing");
        let _ = std::fs::remove_dir_all(&dir);
        assert!(load(&dir, "NOPE").is_none());
    }

    #[test]
    fn save_then_load_roundtrip() {
        let dir = std::env::temp_dir().join(format!("sidekick-pairing-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);

        let pf = dummy_pairing_file();
        save(&dir, "UDID-RT", &pf).expect("save");

        // File exists with owner-only permissions.
        let path = record_path(&dir, "UDID-RT");
        assert!(path.exists());
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&path).unwrap().permissions().mode();
            assert_eq!(mode & 0o777, 0o600, "pairing record must be 0600");
        }
        // No .tmp leftover.
        assert!(!path.with_extension("plist.tmp").exists());

        let loaded = load(&dir, "UDID-RT").expect("load round trip");
        assert_eq!(loaded.host_id, "HOST-456");
        assert_eq!(loaded.system_buid, "BUID-123");
        assert_eq!(loaded.wifi_mac_address, "aa:bb:cc:dd:ee:ff");
        assert_eq!(loaded.udid.as_deref(), Some("00008112-001E28A40E8A401E"));
        // Private keys are stored verbatim by idevice: serialize() PEM-wraps
        // raw key bytes (the rustls TLS path requires PEM), and read keeps
        // the file content as-is. So the round trip of a raw key is its
        // PEM-wrapped form. Real records from pair() already carry PEM keys
        // and round trip byte-identical.
        let expected_key =
            b"-----BEGIN PRIVATE KEY-----\nAQIDBA==\n-----END PRIVATE KEY-----".to_vec();
        assert_eq!(loaded.host_private_key, expected_key);
        assert_eq!(loaded.escrow_bag, Some(vec![7, 8, 9]));
        assert_eq!(loaded.device_certificate.as_ref(), &[0xDE, 0xAD, 0xBE, 0xEF]);

        std::fs::remove_dir_all(&dir).ok();
    }

    /// Transparent bridge: returns its input unchanged, so records written
    /// with a bridge registered keep round-tripping for every other test
    /// (tests run in parallel and the bridge registry is process-global).
    struct TransparentBridge;

    impl PairingCryptoBridge for TransparentBridge {
        fn encrypt(&self, plain_b64: String, _aad: String) -> Option<String> {
            Some(plain_b64)
        }
        fn decrypt(&self, cipher_b64: String, _aad: String) -> Option<String> {
            Some(cipher_b64)
        }
    }

    #[test]
    fn encrypted_format_when_bridge_registered() {
        set_crypto_bridge(Arc::new(TransparentBridge));
        let dir =
            std::env::temp_dir().join(format!("sidekick-pairing-enc-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);

        let pf = dummy_pairing_file();
        save(&dir, "UDID-ENC", &pf).expect("save");

        // With a bridge the record carries the SKP1 magic header.
        let raw = std::fs::read(record_path(&dir, "UDID-ENC")).expect("read record");
        assert!(raw.starts_with(MAGIC), "record must be encrypted");

        let loaded = load(&dir, "UDID-ENC").expect("load encrypted record");
        assert_eq!(loaded.host_id, "HOST-456");
        assert_eq!(loaded.device_certificate.as_ref(), &[0xDE, 0xAD, 0xBE, 0xEF]);

        std::fs::remove_dir_all(&dir).ok();
    }
}