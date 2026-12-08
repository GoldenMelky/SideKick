//! Host tests for the TLS trust store and anisette URL normalization.
//!
//! The store is the one every isideload HTTP client uses on EVERY platform
//! (vendored `isideload::http`); these tests pin the two properties the M2
//! on-device failure was caused by: the Apple Root CA must be present (Mozilla
//! does not ship it, and gsa.apple.com chains to it) and the Mozilla bundle
//! must actually load (the anisette servers chain to public roots).

use super::normalize_anisette_url;
use x509_cert::der::Decode;

#[test]
fn anisette_url_normalization_strips_trailing_slashes_and_whitespace() {
    // Regression from the on-device log (2026-12-08): the provider appends
    // `/v3/...`, so a trailing slash produced `https://ani.sidestore.io//v3/...`.
    assert_eq!(
        normalize_anisette_url("https://ani.sidestore.io/"),
        "https://ani.sidestore.io"
    );
    assert_eq!(
        normalize_anisette_url("  https://ani.sidestore.io//  "),
        "https://ani.sidestore.io"
    );
    assert_eq!(
        normalize_anisette_url("http://192.168.188.25:6969/"),
        "http://192.168.188.25:6969"
    );
    // No trailing slash: unchanged.
    assert_eq!(
        normalize_anisette_url("https://ani.sidestore.io"),
        "https://ani.sidestore.io"
    );
}

/// Rebuilds the full DER `Name` (`SEQUENCE { ... }`) from the trust anchor
/// bytes: webpki stores `TrustAnchor::subject` as the SEQUENCE *contents*, so
/// they must be re-wrapped before comparing with a parsed certificate.
fn der_wrap_sequence(contents: &[u8]) -> Vec<u8> {
    let mut out = vec![0x30];
    let len = contents.len();
    if len < 0x80 {
        out.push(len as u8);
    } else {
        let bytes = len.to_be_bytes();
        let first = bytes.iter().position(|&b| b != 0).unwrap_or(bytes.len() - 1);
        out.push(0x80 | (bytes.len() - first) as u8);
        out.extend_from_slice(&bytes[first..]);
    }
    out.extend_from_slice(contents);
    out
}

fn apple_root_subject_der() -> Vec<u8> {
    use x509_cert::der::Encode;

    let cert = x509_cert::Certificate::from_der(isideload::sideload::cert_identity::APPLE_ROOT)
        .expect("the bundled Apple Root CA must be valid DER");
    cert.tbs_certificate
        .subject
        .to_der()
        .expect("the Apple Root CA subject must encode")
}

#[test]
fn root_store_has_mozilla_roots_and_the_apple_root_anchor() {
    let store = isideload::http::root_store().expect("the root store must build");
    // Mozilla's bundle has ~112 anchors; anything near zero means it did not
    // load and every public HTTPS endpoint would fail with UnknownIssuer.
    assert!(
        store.roots.len() > 100,
        "webpki-roots bundle did not load ({} anchors)",
        store.roots.len()
    );

    let apple_subject = apple_root_subject_der();
    assert!(
        store
            .roots
            .iter()
            .any(|anchor| der_wrap_sequence(anchor.subject.as_ref()) == apple_subject),
        "the Apple Root CA anchor is missing: gsa.apple.com would fail with UnknownIssuer"
    );
}

#[test]
fn tls_client_config_sets_alpn_and_builds() {
    let config = isideload::http::tls_client_config(false).expect("client config must build");
    // reqwest does not populate ALPN for a preconfigured backend; without it
    // GrandSlam (HTTP/2 capable) would silently fall back or fail.
    assert_eq!(
        config.alpn_protocols,
        vec![b"h2".to_vec(), b"http/1.1".to_vec()]
    );
    assert!(isideload::http::tls_client_config(true).is_ok());
}
