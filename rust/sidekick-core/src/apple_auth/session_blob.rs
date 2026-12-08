//! Session blob export/parse: the opaque blob that lets the Kotlin side
//! restore a session (and re-enrich it) without the password.
//!
//! Format: a binary plist dictionary with exactly two keys — the email and
//! the session data record (`spd`, the Apple "session properties" dict from
//! the login response). The password is NEVER part of the blob. The Kotlin
//! side encrypts the blob at rest with the Android Keystore (AES-GCM).

use isideload::auth::apple_account::AppleAccount;
use rootcause::prelude::*;

/// Blob key: the Apple ID email.
pub const EMAIL_KEY: &str = "email";
/// Blob key: the session data record (spd) from the login response.
pub const SPD_KEY: &str = "spd";

/// Builds the opaque session blob from a logged-in account.
pub fn export_blob(account: &AppleAccount) -> Result<Vec<u8>, Report> {
    let spd = account
        .spd
        .as_ref()
        .ok_or_else(|| report!("SPD not available, cannot export session blob"))?;

    let mut dict = plist::Dictionary::new();
    dict.insert(
        EMAIL_KEY.to_string(),
        plist::Value::String(account.email.clone()),
    );
    dict.insert(SPD_KEY.to_string(), plist::Value::Dictionary(spd.clone()));

    let mut buf = Vec::new();
    plist::to_writer_binary(&mut buf, &dict).context("Failed to serialize session blob")?;
    Ok(buf)
}

/// Parses a session blob back into `(email, spd)`.
pub fn parse_blob(blob: &[u8]) -> Result<(String, plist::Dictionary), Report> {
    let dict: plist::Dictionary =
        plist::from_bytes(blob).context("Failed to parse session blob")?;

    let email = dict
        .get(EMAIL_KEY)
        .and_then(plist::Value::as_string)
        .ok_or_else(|| report!("Session blob missing email"))?
        .to_string();
    if email.is_empty() {
        bail!("Session blob has an empty email");
    }

    let spd = dict
        .get(SPD_KEY)
        .and_then(plist::Value::as_dictionary)
        .ok_or_else(|| report!("Session blob missing session record"))?
        .clone();

    Ok((email, spd))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Round-trip through the binary plist format (no network, no account).
    #[test]
    fn blob_round_trip() {
        let mut dict = plist::Dictionary::new();
        dict.insert(
            EMAIL_KEY.to_string(),
            plist::Value::String("user@example.com".to_string()),
        );
        let mut spd = plist::Dictionary::new();
        spd.insert("dsid".to_string(), plist::Value::Integer(12345.into()));
        spd.insert(
            "fn".to_string(),
            plist::Value::String("Ada".to_string()),
        );
        dict.insert(SPD_KEY.to_string(), plist::Value::Dictionary(spd));

        let mut buf = Vec::new();
        plist::to_writer_binary(&mut buf, &dict).unwrap();

        let (email, parsed_spd) = parse_blob(&buf).unwrap();
        assert_eq!(email, "user@example.com");
        assert_eq!(
            parsed_spd.get("dsid").and_then(plist::Value::as_signed_integer),
            Some(12345)
        );
        assert_eq!(
            parsed_spd.get("fn").and_then(plist::Value::as_string),
            Some("Ada")
        );
    }

    #[test]
    fn blob_rejects_garbage() {
        assert!(parse_blob(b"not a plist").is_err());
    }

    #[test]
    fn blob_rejects_missing_keys() {
        let mut dict = plist::Dictionary::new();
        dict.insert(
            EMAIL_KEY.to_string(),
            plist::Value::String("user@example.com".to_string()),
        );
        let mut buf = Vec::new();
        plist::to_writer_binary(&mut buf, &dict).unwrap();
        assert!(parse_blob(&buf).is_err());
    }
}
