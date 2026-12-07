//! Canonical pair exchange: the lockdown `Pair` request with a correct
//! certificate chain, framed as raw plists over a second mux connection.
//!
//! Why this module exists (full analysis in `docs/PROGRESS.md`):
//! - `idevice`'s `LockdownClient::pair` builds BOTH certificates with
//!   `Profile::Root` and sends `RootCertificate == HostCertificate` (the CA
//!   cert itself). The device validates the host certificate as a leaf signed
//!   by the root key and rejects the record with `InvalidPairRecord` — this
//!   was the on-device pairing failure.
//! - `idevice`'s `send_plist` / `read_plist` are private, and its poll loop
//!   cannot be driven externally. The canonical semantics (verified against
//!   pymobiledevice3 `_request_pair` and libimobiledevice) are: send `Pair`
//!   once, block for the reply; ONLY while the device answers
//!   `PairingDialogResponsePending`, sleep 1 s and resend the SAME request on
//!   the SAME connection. Reopening between retries breaks pairing.
//!
//! The exchange runs on a SECOND [`MuxConnection`] so the untrusted connection
//! (conn1) stays intact: a timeout or denial leaves it usable and no reconnect
//! is needed. On success the caller wraps the SAME conn2 in a
//! `LockdownClient` and starts the TLS session in place.
//!
//! Certificate chain (mirrors pymobiledevice3 `pmcd_ca.py` and
//! libimobiledevice, both proven on real hardware):
//! - root: self-signed CA, empty DN, serial 1, SHA-256, validity now-60s..+10y
//! - host leaf: signed by the root key, empty DN, serial 1
//! - device leaf: signed by the root key, carries the DEVICE's public key
//!
//! The pair record sent to the device carries ONLY public material (the three
//! certificates, `HostID`, `SystemBUID` and `WiFiMACAddress` when known).
//! Private keys are never transmitted; they are stored locally in the pairing
//! record (0600 file) for the TLS session.

use std::time::Duration;

use idevice::pairing_file::PairingFile;
use plist::{Dictionary, Value};
use rsa::{
    pkcs1::DecodeRsaPublicKey,
    pkcs1v15::SigningKey,
    pkcs8::{EncodePrivateKey, LineEnding, SubjectPublicKeyInfo},
    RsaPrivateKey, RsaPublicKey,
};
use rustls_pki_types::{pem::PemObject, CertificateDer};
use sha2::Sha256;
use sidekick_usbmux::MuxConnection;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use x509_cert::{
    builder::{Builder, CertificateBuilder, Profile},
    der::{asn1::GeneralizedTime, EncodePem},
    name::Name,
    serial_number::SerialNumber,
    time::{Time, Validity},
    Certificate,
};

use crate::errors::{map_io_error, SidekickError};

/// Largest plausible `Pair` reply length (the EscrowBag is a few KB at most;
/// 1 MiB is a generous sanity cap against a corrupted length prefix).
const MAX_REPLY_LEN: u32 = 1 << 20;

/// Outcome of classifying a raw lockdown reply to a `Pair` request.
#[derive(Debug, PartialEq, Eq)]
pub enum PairReply {
    /// Device accepted the pairing; the reply may carry an `EscrowBag`.
    Accepted,
    /// Trust dialog still pending: resend the same request after ~1 s.
    Pending,
    /// User tapped "Don't Trust" (or cancelled the system dialog).
    Denied,
    /// Device is passcode-locked: pairing needs an unlocked device.
    PasswordProtected,
    /// Anything else; the payload is the device's error (for logs only).
    Failed(String),
}

/// Pairing material for ONE pairing attempt: two fresh RSA-2048 keys (root CA
/// + host) and the three-certificate chain, all in PEM form.
///
/// Private keys live only here and in the persisted pairing record (0600);
/// they are never sent to the device and never logged.
pub struct PairMaterial {
    /// Root CA private key (PKCS#8 PEM) — stored locally, never sent.
    pub root_key_pem: Vec<u8>,
    /// Host private key (PKCS#8 PEM) — stored locally, never sent.
    pub host_key_pem: Vec<u8>,
    /// Root CA certificate (self-signed, PEM).
    pub root_cert_pem: Vec<u8>,
    /// Host certificate (leaf signed by the root CA, PEM).
    pub host_cert_pem: Vec<u8>,
    /// Device certificate (leaf signed by the root CA, carrying the
    /// device's own public key, PEM).
    pub device_cert_pem: Vec<u8>,
}

/// Logs `context` with the failure detail and maps it to
/// [`SidekickError::Internal`]. The detail is structural only — it must never
/// contain key material.
fn internal<E: std::fmt::Display>(context: &'static str, e: E) -> SidekickError {
    log::error!("{context}: {e}");
    SidekickError::Internal
}

/// Builds one certificate: `public_key` inside, signed by `signing_key`.
///
/// Empty DN for subject and issuer (pmcd and libimobiledevice both use empty
/// names and the device is lenient), serial 1, SHA-256, validity now-60s to
/// now+10y (the 60 s margin absorbs clock skew; the builder auto-converts
/// GeneralizedTime to UTCTime per RFC 5280 §4.1.2.5.1).
fn make_cert(
    signing_key: &RsaPrivateKey,
    public_key: &RsaPublicKey,
    profile: Profile,
) -> Result<Certificate, SidekickError> {
    let name = Name::default();

    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|e| internal("system time before unix epoch", e))?;
    let validity = Validity {
        not_before: Time::GeneralTime(
            GeneralizedTime::from_unix_duration(now.saturating_sub(Duration::from_secs(60)))
                .map_err(|e| internal("invalid not_before", e))?,
        ),
        not_after: Time::GeneralTime(
            GeneralizedTime::from_unix_duration(now + Duration::from_secs(10 * 365 * 24 * 60 * 60))
                .map_err(|e| internal("invalid not_after", e))?,
        ),
    };

    let signer = SigningKey::<Sha256>::new(signing_key.clone());
    let spki = SubjectPublicKeyInfo::from_key(public_key.clone())
        .map_err(|e| internal("public key encoding", e))?;

    CertificateBuilder::new(
        profile,
        SerialNumber::new(&[1]).map_err(|e| internal("serial number", e))?,
        validity,
        name,
        spki,
        &signer,
    )
    .map_err(|e| internal("certificate builder", e))?
    .build()
    .map_err(|e| internal("certificate signing", e))
}

fn cert_to_pem(cert: &Certificate) -> Result<Vec<u8>, SidekickError> {
    cert.to_pem(LineEnding::LF)
        .map(String::into_bytes)
        .map_err(|e| internal("certificate -> PEM", e))
}

fn key_to_pkcs8_pem(key: &RsaPrivateKey) -> Result<Vec<u8>, SidekickError> {
    key.to_pkcs8_pem(LineEnding::LF)
        .map(|d| d.as_bytes().to_vec())
        .map_err(|e| internal("private key -> PKCS#8 PEM", e))
}

/// Generates the full pairing material for one attempt.
///
/// `device_public_key_pem` is the lockdown `DevicePublicKey` value: a PKCS#1
/// PEM ("BEGIN RSA PUBLIC KEY") served by the device pre-trust.
///
/// Two SEPARATE RSA-2048 keys are generated (root CA + host): a single key
/// with `RootCertificate == HostCertificate` is exactly the broken chain the
/// device rejects with `InvalidPairRecord`.
pub fn generate_material(device_public_key_pem: &[u8]) -> Result<PairMaterial, SidekickError> {
    let device_public_key = RsaPublicKey::from_pkcs1_pem(
        std::str::from_utf8(device_public_key_pem)
            .map_err(|e| internal("DevicePublicKey is not valid UTF-8", e))?,
    )
    .map_err(|e| internal("DevicePublicKey is not a valid PKCS#1 RSA key", e))?;

    let mut rng = rsa::rand_core::OsRng;
    let root_key =
        RsaPrivateKey::new(&mut rng, 2048).map_err(|e| internal("root key generation", e))?;
    let host_key =
        RsaPrivateKey::new(&mut rng, 2048).map_err(|e| internal("host key generation", e))?;

    let root_pub = RsaPublicKey::from(&root_key);
    let host_pub = RsaPublicKey::from(&host_key);

    // Chain: self-signed root CA; host and device leaves signed by the root.
    let root_cert = make_cert(&root_key, &root_pub, Profile::Root)?;
    let leaf_profile = || Profile::Leaf {
        issuer: Name::default(),
        enable_key_agreement: false,
        enable_key_encipherment: true,
    };
    let host_cert = make_cert(&root_key, &host_pub, leaf_profile())?;
    let device_cert = make_cert(&root_key, &device_public_key, leaf_profile())?;

    Ok(PairMaterial {
        root_key_pem: key_to_pkcs8_pem(&root_key)?,
        host_key_pem: key_to_pkcs8_pem(&host_key)?,
        root_cert_pem: cert_to_pem(&root_cert)?,
        host_cert_pem: cert_to_pem(&host_cert)?,
        device_cert_pem: cert_to_pem(&device_cert)?,
    })
}

/// Builds the canonical lockdown `Pair` request.
///
/// The pair record carries ONLY the public material the device needs to
/// validate and store the pairing: the three certificates (PEM), the host
/// identity and the WiFi MAC (when known). Private keys are NEVER sent
/// (libimobiledevice behaviour); `DevicePublicKey` is omitted too — neither
/// proven client sends it and the device already knows its own key.
/// `ProtocolVersion` is the STRING "2" (verified: both proven clients agree).
pub fn build_pair_request(
    material: &PairMaterial,
    host_id: &str,
    system_buid: &str,
    wifi_mac: &str,
    label: &str,
) -> Value {
    let mut record = Dictionary::new();
    record.insert(
        "DeviceCertificate".into(),
        Value::Data(material.device_cert_pem.clone()),
    );
    record.insert(
        "HostCertificate".into(),
        Value::Data(material.host_cert_pem.clone()),
    );
    record.insert(
        "RootCertificate".into(),
        Value::Data(material.root_cert_pem.clone()),
    );
    record.insert("HostID".into(), Value::String(host_id.to_string()));
    record.insert("SystemBUID".into(), Value::String(system_buid.to_string()));
    if !wifi_mac.is_empty() {
        record.insert("WiFiMACAddress".into(), Value::String(wifi_mac.to_string()));
    }

    let mut options = Dictionary::new();
    options.insert("ExtendedPairingErrors".into(), Value::Boolean(true));

    let mut request = Dictionary::new();
    request.insert("Label".into(), Value::String(label.to_string()));
    request.insert("Request".into(), Value::String("Pair".into()));
    request.insert("ProtocolVersion".into(), Value::String("2".into()));
    request.insert("PairRecord".into(), Value::Dictionary(record));
    request.insert("PairingOptions".into(), Value::Dictionary(options));

    Value::Dictionary(request)
}

/// Classifies a raw lockdown reply to a `Pair` request.
///
/// Error strings mirror `IdeviceError::from_device_error_type` and
/// pymobiledevice3's `_verify_request_response` (the two proven references):
/// - contains `"NSDebugDescription=Canceled by user."` -> denied
/// - `"UserDeniedPairing"` -> denied
/// - `"PasswordProtected"` -> device passcode-locked
/// - `"PairingDialogResponsePending"` -> still pending, resend
/// - anything else (or `Result: Failure` on iOS < 5) -> failure
pub fn classify_pair_reply(reply: &Dictionary) -> PairReply {
    // Request echo sanity (pmcd verifies it strictly): fail only when the key
    // is present and wrong, so an unexpected echo shape never masks the real
    // error classification below.
    if let Some(req) = reply.get("Request").and_then(|v| v.as_string()) {
        if req != "Pair" {
            return PairReply::Failed(format!("unexpected response (Request={req})"));
        }
    }

    let err = match reply.get("Error") {
        Some(Value::String(e)) => e.clone(),
        Some(other) => {
            // Non-string Error (e.g. an integer code on some paths): no known
            // mapping, treat as an opaque failure rather than guessing.
            return PairReply::Failed(format!("unmapped error value: {other:?}"));
        }
        None => {
            // iOS < 5 legacy path: no Error key, check Result instead.
            if reply.get("Result").and_then(|v| v.as_string()) == Some("Failure") {
                return PairReply::Failed("Result=Failure".into());
            }
            return PairReply::Accepted;
        }
    };

    if err.contains("NSDebugDescription=Canceled by user.") {
        return PairReply::Denied;
    }
    match err.as_str() {
        "UserDeniedPairing" => PairReply::Denied,
        "PasswordProtected" => PairReply::PasswordProtected,
        "PairingDialogResponsePending" => PairReply::Pending,
        _ => {
            let desc = reply
                .get("ErrorDescription")
                .and_then(|v| v.as_string())
                .unwrap_or_default();
            PairReply::Failed(if desc.is_empty() {
                err
            } else {
                format!("{err} ({desc})")
            })
        }
    }
}

/// Sends one plist message: u32 big-endian length + XML plist bytes.
///
/// Same framing as `idevice::Idevice::send_plist` (private there): the device
/// reads a 4-byte length prefix followed by the XML payload.
async fn send_plist_raw<T: AsyncRead + AsyncWrite + Unpin>(
    conn: &mut T,
    msg: &Value,
) -> Result<(), SidekickError> {
    let mut buf = Vec::new();
    msg.to_writer_xml(&mut buf)
        .map_err(|e| internal("plist XML encoding", e))?;
    conn.write_all(&(buf.len() as u32).to_be_bytes())
        .await
        .map_err(map_io_error)?;
    conn.write_all(&buf).await.map_err(map_io_error)?;
    conn.flush().await.map_err(map_io_error)?;
    Ok(())
}

/// Reads one raw plist reply: u32 big-endian length + payload, auto-detected
/// XML/binary. No error classification here (that is [`classify_pair_reply`]);
/// framing/parse failures surface as [`SidekickError`].
async fn read_plist_raw<T: AsyncRead + AsyncWrite + Unpin>(
    conn: &mut T,
) -> Result<Dictionary, SidekickError> {
    let mut len_buf = [0u8; 4];
    conn.read_exact(&mut len_buf).await.map_err(map_io_error)?;
    let len = u32::from_be_bytes(len_buf);
    if len > MAX_REPLY_LEN {
        log::error!("pairing: implausible reply length prefix ({len} bytes)");
        return Err(SidekickError::LockdownError);
    }
    let mut buf = vec![0u8; len as usize];
    conn.read_exact(&mut buf).await.map_err(map_io_error)?;
    let value: Value =
        plist::from_bytes(&buf).map_err(|e| internal("pairing: invalid plist payload", e))?;
    value
        .as_dictionary()
        .cloned()
        .ok_or_else(|| {
            log::error!("pairing: reply is not a dictionary");
            SidekickError::LockdownError
        })
}

/// Sends the `Pair` request and drives the pending-resend loop until the
/// device answers definitively.
///
/// Protocol semantics (verified against pymobiledevice3 `_request_pair` and
/// libimobiledevice): send once, block for the reply; ONLY while the device
/// answers `PairingDialogResponsePending`, sleep 1 s and resend the SAME
/// request on the SAME connection. Never reopen between retries — reopening
/// breaks pairing. The caller wraps this call in the overall
/// `PAIR_TIMEOUT` deadline; there is deliberately NO per-read timeout (the
/// mux read blocks until data or a USB error, and the whole-exchange timeout
/// is the only deadline).
pub async fn request_pair(
    conn: &mut MuxConnection,
    request: &Value,
) -> Result<Dictionary, SidekickError> {
    loop {
        send_plist_raw(conn, request).await?;
        let reply = read_plist_raw(conn).await?;
        match classify_pair_reply(&reply) {
            PairReply::Accepted => {
                log::info!("pairing: device accepted the pairing");
                return Ok(reply);
            }
            PairReply::Pending => {
                log::debug!("pairing: trust dialog pending, resending in 1s");
                tokio::time::sleep(Duration::from_secs(1)).await;
            }
            PairReply::Denied => {
                log::warn!("pairing: user declined the trust dialog");
                return Err(SidekickError::TrustDenied);
            }
            PairReply::PasswordProtected => {
                log::warn!("pairing: device is passcode-locked (unlock it and retry)");
                return Err(SidekickError::PasswordProtected);
            }
            PairReply::Failed(desc) => {
                log::warn!("pairing: device error: {desc}");
                return Err(SidekickError::LockdownError);
            }
        }
    }
}

/// Assembles the [`PairingFile`] to persist after a successful exchange.
///
/// Certificates are stored as DER (`CertificateDer`); private keys are stored
/// as PKCS#8 PEM — `idevice`'s TLS path parses `host_private_key` with
/// `PrivateKeyDer::from_pem_slice` (sni.rs), so PEM is REQUIRED here.
/// `host_id` / `system_buid` must be the same values sent in the request so
/// that `StartSession` values match across app restarts.
pub fn build_pairing_file(
    material: &PairMaterial,
    host_id: &str,
    system_buid: &str,
    wifi_mac: &str,
    udid: &str,
    escrow_bag: Option<Vec<u8>>,
) -> Result<PairingFile, SidekickError> {
    fn cert(pem: &[u8]) -> Result<CertificateDer<'static>, SidekickError> {
        CertificateDer::from_pem_slice(pem)
            .map_err(|e| internal("pairing certificate PEM invalid", e))
    }
    Ok(PairingFile {
        device_certificate: cert(&material.device_cert_pem)?,
        host_private_key: material.host_key_pem.clone(),
        host_certificate: cert(&material.host_cert_pem)?,
        root_private_key: material.root_key_pem.clone(),
        root_certificate: cert(&material.root_cert_pem)?,
        system_buid: system_buid.to_string(),
        host_id: host_id.to_string(),
        escrow_bag,
        wifi_mac_address: wifi_mac.to_string(),
        udid: Some(udid.to_string()),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use rsa::{
        pkcs1::EncodeRsaPublicKey,
        pkcs1v15::{Signature, VerifyingKey},
        signature::Verifier,
    };
    use x509_cert::{
        der::{referenced::OwnedToRef, Decode, DecodePem, Encode},
        ext::pkix::{BasicConstraints, KeyUsage, KeyUsages},
    };

    /// PKCS#1 PEM of a throwaway "device" public key for the tests.
    fn test_device_public_key_pem() -> Vec<u8> {
        let mut rng = rsa::rand_core::OsRng;
        let key = RsaPrivateKey::new(&mut rng, 2048).unwrap();
        RsaPublicKey::from(&key)
            .to_pkcs1_pem(LineEnding::LF)
            .unwrap()
            .as_bytes()
            .to_vec()
    }

    fn parse_cert(pem: &[u8]) -> Certificate {
        let s = std::str::from_utf8(pem).unwrap();
        Certificate::from_pem(s).expect("certificate parses from PEM")
    }

    fn rsa_pub_of(cert: &Certificate) -> RsaPublicKey {
        RsaPublicKey::try_from(cert.tbs_certificate.subject_public_key_info.owned_to_ref())
            .unwrap()
    }

    fn extension(cert: &Certificate, oid_dotted: &str) -> x509_cert::ext::Extension {
        cert.tbs_certificate
            .extensions
            .as_ref()
            .expect("V3 certificate has extensions")
            .iter()
            .find(|e| e.extn_id.to_string() == oid_dotted)
            .cloned()
            .unwrap_or_else(|| panic!("extension {oid_dotted} missing"))
    }

    /// The chain the device validates at pair time: a self-signed root CA and
    /// two leaves genuinely signed by the root key (the crate bug produced
    /// RootCertificate == HostCertificate, both Profile::Root).
    #[test]
    fn generated_chain_is_valid() {
        let device_pem = test_device_public_key_pem();
        let mat = generate_material(&device_pem).expect("material generation");

        let root = parse_cert(&mat.root_cert_pem);
        let host = parse_cert(&mat.host_cert_pem);
        let device = parse_cert(&mat.device_cert_pem);

        // Root: self-signed (its signature verifies under its own key) and a
        // CA. All DNs are empty by design (pmcd and libimobiledevice agree),
        // so issuer == subject on EVERY cert — the signature is the real
        // discriminator, checked below.
        assert_eq!(root.tbs_certificate.issuer, root.tbs_certificate.subject);
        let root_bc =
            BasicConstraints::from_der(extension(&root, "2.5.29.19").extn_value.as_bytes())
                .unwrap();
        assert!(root_bc.ca, "root certificate must be a CA");

        // Every cert (root included) carries a signature that verifies under
        // the corresponding public key: root self-signed, leaves signed by
        // the ROOT key (the crate bug produced RootCertificate ==
        // HostCertificate, both Profile::Root).
        let root_pub = rsa_pub_of(&root);
        let verify_with = |pubkey: &RsaPublicKey, cert: &Certificate| {
            let tbs = cert.tbs_certificate.to_der().unwrap();
            let sig = Signature::try_from(cert.signature.as_bytes().expect("signature")).unwrap();
            VerifyingKey::<Sha256>::new(pubkey.clone())
                .verify(&tbs, &sig)
                .expect("certificate signature must verify");
        };
        verify_with(&root_pub, &root);
        verify_with(&root_pub, &host);
        verify_with(&root_pub, &device);

        // Leaves are NOT CAs and carry TLS client-auth key usage.
        for cert in [&host, &device] {
            let bc = BasicConstraints::from_der(extension(cert, "2.5.29.19").extn_value.as_bytes())
                .unwrap();
            assert!(!bc.ca, "leaf certificate must not be a CA");
            let ku =
                KeyUsage::from_der(extension(cert, "2.5.29.15").extn_value.as_bytes()).unwrap();
            assert!(ku.0.contains(KeyUsages::DigitalSignature));
            assert!(ku.0.contains(KeyUsages::KeyEncipherment));
        }

        // Device leaf carries the DEVICE's public key; host leaf a different one.
        let device_expected = RsaPublicKey::from_pkcs1_pem(std::str::from_utf8(&device_pem).unwrap()).unwrap();
        assert_eq!(rsa_pub_of(&device), device_expected);
        assert_ne!(rsa_pub_of(&host), device_expected);

        // Keys round-trip as PKCS#8 PEM.
        for key_pem in [&mat.root_key_pem, &mat.host_key_pem] {
            let s = std::str::from_utf8(key_pem).unwrap();
            assert!(s.starts_with("-----BEGIN PRIVATE KEY-----"));
            let _parsed: RsaPrivateKey =
                rsa::pkcs8::DecodePrivateKey::from_pkcs8_pem(s).unwrap();
        }
        // The two keys are distinct.
        assert_ne!(mat.root_key_pem, mat.host_key_pem);
    }

    /// Serial numbers and the request/record envelope stay canonical.
    #[test]
    fn pair_request_envelope_is_canonical() {
        let mat = generate_material(&test_device_public_key_pem()).unwrap();
        let req = build_pair_request(&mat, "HOST-ID-1", "BUID-2", "aa:bb:cc:dd:ee:ff", "lockdown");
        let dict = req.as_dictionary().unwrap();

        let mut keys: Vec<&str> = dict.keys().map(String::as_str).collect();
        keys.sort_unstable();
        assert_eq!(
            keys,
            vec!["Label", "PairRecord", "PairingOptions", "ProtocolVersion", "Request"]
        );
        assert_eq!(dict.get("Request").and_then(|v| v.as_string()), Some("Pair"));
        assert_eq!(dict.get("ProtocolVersion").and_then(|v| v.as_string()), Some("2"));
        assert_eq!(dict.get("Label").and_then(|v| v.as_string()), Some("lockdown"));

        let record = dict.get("PairRecord").and_then(|v| v.as_dictionary()).unwrap();
        let mut rkeys: Vec<&str> = record.keys().map(String::as_str).collect();
        rkeys.sort_unstable();
        assert_eq!(
            rkeys,
            vec![
                "DeviceCertificate",
                "HostCertificate",
                "HostID",
                "RootCertificate",
                "SystemBUID",
                "WiFiMACAddress"
            ]
        );
        // NEVER any private key or the device public key in the sent record.
        assert!(!rkeys.iter().any(|k| k.contains("PrivateKey")));
        assert!(!rkeys.contains(&"DevicePublicKey"));
        assert_eq!(record.get("HostID").and_then(|v| v.as_string()), Some("HOST-ID-1"));
        assert_eq!(record.get("SystemBUID").and_then(|v| v.as_string()), Some("BUID-2"));

        // Certificates are PEM data and the root is NOT the host cert (the bug).
        let root = record.get("RootCertificate").and_then(|v| v.as_data()).unwrap();
        let host = record.get("HostCertificate").and_then(|v| v.as_data()).unwrap();
        assert_ne!(root, host, "RootCertificate must differ from HostCertificate");
        assert!(root.starts_with(b"-----BEGIN CERTIFICATE-----"));

        // Empty WiFi MAC is omitted from the record.
        let req2 = build_pair_request(&mat, "H", "B", "", "lockdown");
        let rec2 = req2.as_dictionary().unwrap().get("PairRecord").and_then(|v| v.as_dictionary()).unwrap();
        assert!(rec2.get("WiFiMACAddress").is_none());
    }

    /// Device error-string classification (mirrors from_device_error_type).
    #[test]
    fn classify_pair_reply_cases() {
        let dict = |entries: &[(&str, Value)]| -> Dictionary {
            let mut d = Dictionary::new();
            for (k, v) in entries {
                d.insert((*k).to_string(), v.clone());
            }
            d
        };

        // Success: Request echo, no Error.
        assert_eq!(
            classify_pair_reply(&dict(&[("Request", Value::String("Pair".into()))])),
            PairReply::Accepted
        );
        // Pending -> resend.
        assert_eq!(
            classify_pair_reply(&dict(&[(
                "Error",
                Value::String("PairingDialogResponsePending".into())
            )])),
            PairReply::Pending
        );
        // Denied, both spellings.
        assert_eq!(
            classify_pair_reply(&dict(&[("Error", Value::String("UserDeniedPairing".into()))])),
            PairReply::Denied
        );
        assert_eq!(
            classify_pair_reply(&dict(&[(
                "Error",
                Value::String("PairingError (NSDebugDescription=Canceled by user.)".into())
            )])),
            PairReply::Denied
        );
        // Passcode-locked device.
        assert_eq!(
            classify_pair_reply(&dict(&[("Error", Value::String("PasswordProtected".into()))])),
            PairReply::PasswordProtected
        );
        // Unknown error, with and without a description.
        assert!(matches!(
            classify_pair_reply(&dict(&[("Error", Value::String("InvalidPairRecord".into()))])),
            PairReply::Failed(_)
        ));
        assert!(matches!(
            classify_pair_reply(&dict(&[
                ("Error", Value::String("InvalidPairRecord".into())),
                ("ErrorDescription", Value::String("bad chain".into())),
            ])),
            PairReply::Failed(s) if s.contains("bad chain")
        ));
        // iOS < 5 legacy failure.
        assert!(matches!(
            classify_pair_reply(&dict(&[("Result", Value::String("Failure".into()))])),
            PairReply::Failed(_)
        ));
        // Wrong Request echo.
        assert!(matches!(
            classify_pair_reply(&dict(&[("Request", Value::String("GetValue".into()))])),
            PairReply::Failed(_)
        ));
    }

    /// The persisted record round-trips through idevice's serialize/from_bytes
    /// with REAL material — the exact path `pairing::save` / `pairing::load`
    /// take. Verified semantics (pairing_file.rs): certificates are stored on
    /// disk PEM-wrapped and come back as DER; PEM keys pass through verbatim.
    #[test]
    fn pairing_file_roundtrip_with_real_material() {
        let mat = generate_material(&test_device_public_key_pem()).unwrap();
        let pf = build_pairing_file(
            &mat,
            "HOST-UPPER",
            "BUID-UPPER",
            "aa:bb:cc:dd:ee:ff",
            "UDID-1",
            Some(vec![9, 8, 7]),
        )
        .expect("pairing file assembly");

        let bytes = pf.clone().serialize().expect("serialize");
        let back = PairingFile::from_bytes(&bytes).expect("from_bytes");

        assert_eq!(back.host_id, "HOST-UPPER");
        assert_eq!(back.system_buid, "BUID-UPPER");
        assert_eq!(back.wifi_mac_address, "aa:bb:cc:dd:ee:ff");
        assert_eq!(back.udid.as_deref(), Some("UDID-1"));
        assert_eq!(back.escrow_bag, Some(vec![9, 8, 7]));
        // Keys stay PEM byte-identical (required by idevice's TLS path,
        // which parses host_private_key with PrivateKeyDer::from_pem_slice).
        assert_eq!(back.host_private_key, mat.host_key_pem);
        assert_eq!(back.root_private_key, mat.root_key_pem);
        // Certificates round trip DER -> PEM (on disk) -> DER, byte-identical
        // to the in-memory record and to the DER of our PEM material.
        assert_eq!(back.host_certificate.as_ref(), pf.host_certificate.as_ref());
        assert_eq!(back.root_certificate.as_ref(), pf.root_certificate.as_ref());
        assert_eq!(back.device_certificate.as_ref(), pf.device_certificate.as_ref());
        let host_der = Certificate::from_pem(std::str::from_utf8(&mat.host_cert_pem).unwrap())
            .unwrap()
            .to_der()
            .unwrap();
        assert_eq!(back.host_certificate.as_ref(), host_der.as_slice());
        // On-disk format is an XML plist; its <data> fields are base64 of the
        // PEM-wrapped material (the plist encoding, not the PEM itself).
        let on_disk = String::from_utf8(bytes).unwrap();
        assert!(on_disk.contains("<plist"));
        assert!(on_disk.contains("<data>"));
    }

    /// Raw plist framing: u32 BE length prefix + XML payload, both directions,
    /// over an in-memory duplex stream (same shape as the mux connection).
    #[test]
    fn plist_framing_roundtrip() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let (mut a, mut b) = tokio::io::duplex(1 << 20);

            let mut d = Dictionary::new();
            d.insert("Request".into(), Value::String("Pair".into()));
            d.insert("Blob".into(), Value::Data(vec![0u8; 300]));
            send_plist_raw(&mut a, &Value::Dictionary(d)).await.unwrap();

            let got = read_plist_raw(&mut b).await.unwrap();
            assert_eq!(got.get("Request").and_then(|v| v.as_string()), Some("Pair"));
            assert_eq!(got.get("Blob").and_then(|v| v.as_data()).map(<[u8]>::len), Some(300));

            // Reverse direction: a large-ish payload survives the framing.
            let mut d2 = Dictionary::new();
            d2.insert("EscrowBag".into(), Value::Data(vec![7u8; 40_000]));
            send_plist_raw(&mut b, &Value::Dictionary(d2)).await.unwrap();
            let got2 = read_plist_raw(&mut a).await.unwrap();
            assert_eq!(
                got2.get("EscrowBag").and_then(|v| v.as_data()).map(<[u8]>::len),
                Some(40_000)
            );
        });
    }
}