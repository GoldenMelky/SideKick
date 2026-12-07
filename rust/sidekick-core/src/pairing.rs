//! Pairing-record persistence.
//!
//! One XML plist per device UDID (`<pairing_dir>/<udid>.plist`), written
//! atomically (tmp + rename) with 0600 permissions because the file contains
//! the host private key. The directory itself is app-private storage passed
//! in from Kotlin (`context.filesDir`); nothing here ever logs key material.

use std::io;
use std::path::{Path, PathBuf};

use idevice::pairing_file::PairingFile;

/// Path of the pairing record for `udid` inside `dir`.
pub fn record_path(dir: &Path, udid: &str) -> PathBuf {
    dir.join(format!("{udid}.plist"))
}

/// Loads the pairing record for `udid`, or `None` when missing/unparsable.
///
/// A record that fails to parse is treated as absent (the caller may delete
/// it and re-pair); the reason is logged without dumping file contents.
pub fn load(dir: &Path, udid: &str) -> Option<PairingFile> {
    let path = record_path(dir, udid);
    match PairingFile::read_from_file(&path) {
        Ok(pf) => Some(pf),
        Err(e) => {
            if path.exists() {
                log::warn!("pairing record {} unreadable: {e}", path.display());
            }
            None
        }
    }
}

/// Serializes `pf` and stores it atomically at `record_path(dir, udid)`.
pub fn save(dir: &Path, udid: &str, pf: &PairingFile) -> io::Result<()> {
    std::fs::create_dir_all(dir)?;
    let bytes = pf
        .clone()
        .serialize()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;

    let final_path = record_path(dir, udid);
    let tmp_path = final_path.with_extension("plist.tmp");
    std::fs::write(&tmp_path, &bytes)?;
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
}