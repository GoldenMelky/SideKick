//! SideKick patch (vendored copy): the TLS backend shared by every
//! isideload HTTP client.
//!
//! reqwest 0.13 (`rustls-no-provider`) always verifies TLS through
//! rustls-platform-verifier, which is unusable for this app on Android:
//!
//! - rpv 0.7.1 reports a public certificate without an OCSP responder as
//!   revoked (rustls/rustls-platform-verifier#69). Post-2025 Let's Encrypt
//!   leaves carry no OCSP URL, so EVERY HTTPS anisette server failed the
//!   client-info request with "invalid peer certificate: Revoked"
//!   (on-device log, 2026-12-08).
//! - reqwest refuses extra roots with the platform verifier on Android, and
//!   neither Android's system trust store nor Mozilla's bundle carries the
//!   Apple Root CA that anchors gsa.apple.com, so GrandSlam failed with
//!   "invalid peer certificate: UnknownIssuer" (same log).
//!
//! SideKick therefore builds the rustls `ClientConfig` itself — Mozilla's
//! webpki-roots plus the bundled Apple Root CA, verified by webpki, with no
//! revocation checking — and installs it on the reqwest client through
//! `ClientBuilder::tls_backend_preconfigured`. Used by
//! `auth::grandslam::build_reqwest_client` and both anisette client
//! constructors.

use std::sync::Arc;

use rootcause::prelude::*;
use rustls::RootCertStore;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};

use crate::sideload::cert_identity::APPLE_ROOT;

/// Root store for every isideload HTTP client: Mozilla's trust anchors
/// (webpki-roots) plus the bundled Apple Root CA, which Mozilla's store does
/// not include but every Apple service certificate chains to.
pub fn root_store() -> Result<RootCertStore, Report> {
    let mut roots = RootCertStore {
        roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
    };
    roots
        .add(CertificateDer::from(APPLE_ROOT))
        .context("the bundled Apple Root CA is not a valid certificate")?;
    Ok(roots)
}

/// rustls `ClientConfig` for reqwest, installed with
/// `ClientBuilder::tls_backend_preconfigured`.
///
/// ALPN mirrors reqwest's `HttpVersionPref::All` default (h2 + http/1.1;
/// the `http2` feature is enabled in this crate's reqwest dependency) —
/// reqwest does not fill it in for a preconfigured backend.
///
/// `accept_invalid_certs` backs `AppleAccount::builder(..).danger_debug(true)`
/// (reqwest ignores its own `danger_accept_invalid_certs` on a preconfigured
/// backend; SideKick never enables it).
pub fn tls_client_config(accept_invalid_certs: bool) -> Result<rustls::ClientConfig, Report> {
    // `ring::default_provider` is deprecated in rustls 0.23.48 only because
    // ring has no post-quantum KEX; the endpoints here negotiate classical
    // groups, and aws-lc-rs would add a heavy native dependency.
    #[allow(deprecated)]
    let provider = rustls::crypto::ring::default_provider();
    let builder = rustls::ClientConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .context("could not build the rustls client configuration")?;
    let mut config = if accept_invalid_certs {
        builder
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(NoCertificateVerification))
            .with_no_client_auth()
    } else {
        builder
            .with_root_certificates(root_store()?)
            .with_no_client_auth()
    };
    config.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
    Ok(config)
}

/// Debug-only verifier (upstream `danger_debug`): accepts everything, like
/// reqwest's own `NoVerifier`.
#[derive(Debug)]
struct NoCertificateVerification;

impl ServerCertVerifier for NoCertificateVerification {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &rustls::DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &rustls::DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        vec![
            rustls::SignatureScheme::RSA_PKCS1_SHA1,
            rustls::SignatureScheme::ECDSA_SHA1_Legacy,
            rustls::SignatureScheme::RSA_PKCS1_SHA256,
            rustls::SignatureScheme::ECDSA_NISTP256_SHA256,
            rustls::SignatureScheme::RSA_PKCS1_SHA384,
            rustls::SignatureScheme::ECDSA_NISTP384_SHA384,
            rustls::SignatureScheme::RSA_PKCS1_SHA512,
            rustls::SignatureScheme::ECDSA_NISTP521_SHA512,
            rustls::SignatureScheme::RSA_PSS_SHA256,
            rustls::SignatureScheme::RSA_PSS_SHA384,
            rustls::SignatureScheme::RSA_PSS_SHA512,
            rustls::SignatureScheme::ED25519,
            rustls::SignatureScheme::ED448,
        ]
    }
}
