//! Enrichment: a logged-in [`AppleAccount`] becomes the UI-facing
//! [`AppleAccountInfo`] (team, certificate expiry, App ID counter, session
//! blob). Every value comes from Apple's servers — nothing is fabricated.
//!
//! Requires network access (developer APIs + app token). Any failure
//! propagates: the caller keeps the account signed out (honest failure, no
//! partial data shown in the UI).

use std::time::SystemTime;

use isideload::auth::apple_account::AppleAccount;
use isideload::dev::app_ids::AppIdsApi;
use isideload::dev::certificates::{CertificatesApi, DevelopmentCertificate};
use isideload::dev::developer_session::DeveloperSession;
use isideload::dev::device_type::{DeveloperDeviceType, dev_url};
use isideload::dev::teams::DeveloperTeam;
use rootcause::prelude::*;
use serde::Deserialize;

use crate::apple_auth::session_blob;

/// Free-account weekly App ID quota (Apple's documented limit for free
/// personal teams). Pinned: the `max_quantity` field returned by
/// `listAppIds` has unverified semantics, so server values are never
/// trusted for this counter (see `docs/PROGRESS.md`).
pub const FREE_WEEKLY_APP_ID_MAX: u32 = 10;

/// Everything the UI needs about a signed-in Apple account (declared in
/// `sidekick.udl`; the scaffolding generates the FFI conversion impls).
pub struct AppleAccountInfo {
    /// Apple ID email used to sign in.
    pub email: String,
    /// Display name ("First Last" from the session record); falls back to
    /// the email when unavailable.
    pub display_name: String,
    /// True when the selected team is a free personal team.
    pub is_free_account: bool,
    /// Team id selected for signing (the free team when several exist).
    pub team_id: String,
    /// Days until the active development certificate expires; 0 when no
    /// certificate exists yet.
    pub certificate_expiry_days: i32,
    /// Expiry date of the active certificate (ISO-8601 UTC); empty string
    /// when no certificate exists yet.
    pub certificate_expiry_date: String,
    /// App IDs registered this week (free-account quota: 10/week).
    pub weekly_app_ids_used: u32,
    /// Weekly App ID quota for free accounts (pinned at 10).
    pub weekly_app_ids_max: u32,
    /// Opaque session blob (binary plist: email + session record), Keystore
    /// encrypted at rest by the Kotlin side.
    pub session_blob: Vec<u8>,
}

/// One entry of the `listTeams` response. Mirrors isideload's
/// `DeveloperTeam` PLUS the `memberships` field isideload drops — the free
/// vs paid classification needs it (rules verified against siboot's
/// `minis/src/team.rs` + its tests).
#[derive(Deserialize, Debug, Clone)]
#[serde(rename_all = "camelCase")]
struct TeamEntry {
    team_id: String,
    name: Option<String>,
    r#type: Option<String>,
    status: Option<String>,
    #[serde(default)]
    memberships: Vec<MembershipEntry>,
}

#[derive(Deserialize, Debug, Clone)]
#[serde(rename_all = "camelCase")]
struct MembershipEntry {
    name: String,
}

/// Account type classification (the UI contract enum is binary
/// FREE/DEVELOPER; Unknown maps to DEVELOPER).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TeamKind {
    /// Individual team whose only membership is the free tier.
    Free,
    /// Company/organization team, or an individual team that is not free.
    Paid,
    /// Anything not covered by the known rules (logged, treated as Paid).
    Unknown,
}

/// Classifies a team using the siboot/AltSign rules:
/// - `type == "Company/Organization"` -> Paid;
/// - `type == "Individual"` with a single membership whose name contains
///   "free" (case-insensitive) -> Free;
/// - anything else -> Unknown (SideKick defaults to DEVELOPER and logs the
///   actual team data).
fn classify_team(team: &TeamEntry) -> TeamKind {
    match team.r#type.as_deref() {
        Some("Company/Organization") => TeamKind::Paid,
        Some("Individual") => {
            if team.memberships.len() == 1
                && team.memberships[0].name.to_lowercase().contains("free")
            {
                TeamKind::Free
            } else {
                TeamKind::Paid
            }
        }
        other => {
            log::warn!(
                "unrecognized team type {other:?} for team {} ({} membership(s)); \
                 treating as paid/developer",
                team.team_id,
                team.memberships.len()
            );
            TeamKind::Unknown
        }
    }
}

/// Selects the team to sign with: the free team when several exist, else
/// the first. An empty list is an error (nothing to sign with).
fn select_team(teams: &[TeamEntry]) -> Result<&TeamEntry, Report> {
    teams
        .iter()
        .find(|t| classify_team(t) == TeamKind::Free)
        .or_else(|| teams.first())
        .ok_or_else(|| report!("Apple account has no developer teams"))
}

/// Bridges a [`TeamEntry`] to isideload's `DeveloperTeam` (the dev APIs only
/// use `team_id`, but the type is part of their signatures).
fn to_isideload_team(entry: &TeamEntry) -> DeveloperTeam {
    DeveloperTeam {
        name: entry.name.clone(),
        team_id: entry.team_id.clone(),
        r#type: entry.r#type.clone(),
        status: entry.status.clone(),
    }
}

/// Days until the latest certificate expiry among `certs` (ISO-8601 string
/// for the UI). No status filtering: isideload itself never filters
/// certificates by status, and the portal shows the same set. No
/// certificate with an expiry date -> `(0, "")` (the UI warns when <= 2).
fn cert_expiry(certs: &[DevelopmentCertificate]) -> (i32, String) {
    let latest = certs
        .iter()
        .filter_map(|c| c.expiration_date)
        .max_by_key(|d| SystemTime::from(*d));

    let Some(expiry) = latest else {
        return (0, String::new());
    };

    let days = match SystemTime::from(expiry).duration_since(SystemTime::now()) {
        Ok(duration) => i32::try_from(duration.as_secs() / 86_400).unwrap_or(i32::MAX),
        // Already expired: report 0 (the UI warns).
        Err(_) => 0,
    };
    (days, expiry.to_xml_format())
}

/// Enriches a logged-in account into the UI-facing info struct.
///
/// Calls, in order: `get_app_token("xcode.auth")` (inside
/// `DeveloperSession::from_account`), `listTeams`, `listAppIds`,
/// `listAllDevelopmentCerts`. No automatic retries anywhere (lockout risk).
pub async fn enrich(account: &mut AppleAccount) -> Result<AppleAccountInfo, Report> {
    let mut session = DeveloperSession::from_account(account).await?;

    // Own listTeams parse: isideload's DeveloperTeam drops `memberships`,
    // which the free/paid classification needs.
    let teams: Vec<TeamEntry> = session
        .send_dev_request(&dev_url("listTeams", DeveloperDeviceType::Any), None, "teams")
        .await
        .context("Failed to list developer teams")?;

    let entry = select_team(&teams)?.clone();
    let kind = classify_team(&entry);
    log::info!(
        "selected team {} (type {:?}, {} membership(s)) -> {kind:?}",
        entry.team_id,
        entry.r#type,
        entry.memberships.len(),
    );
    let team = to_isideload_team(&entry);

    // App ID counter (weekly quota for free accounts).
    let app_ids = session
        .list_app_ids(&team, None::<DeveloperDeviceType>)
        .await?;
    // M9: prefer Apple's own `availableQuantity` — the remaining allowance
    // for the CURRENT 7-day window (it only drops when a NEW App ID is
    // actually created; reused ids don't consume it, and Apple resets the
    // window itself). The old len()-based count was the TOTAL number of
    // App IDs on the portal, which over-counts; kept only as a fallback
    // when Apple reports nothing.
    let max = u64::from(FREE_WEEKLY_APP_ID_MAX);
    let weekly_app_ids_used: u32 = match app_ids.available_quantity {
        Some(avail) if avail >= 0 => {
            let avail = (avail as u64).min(max);
            (max - avail) as u32
        }
        _ => u32::try_from(app_ids.app_ids.len()).unwrap_or(u32::MAX),
    };

    // Development certificate expiry (iOS platform).
    let certs = session
        .list_all_development_certs(&team, DeveloperDeviceType::Ios)
        .await?;
    let (certificate_expiry_days, certificate_expiry_date) = cert_expiry(&certs);

    // Display name from the session record; honest fallback to the email.
    let display_name = match account.get_name() {
        Ok((first, last)) => {
            let name = format!("{first} {last}").trim().to_string();
            if name.is_empty() {
                account.email.clone()
            } else {
                name
            }
        }
        Err(e) => {
            log::warn!("failed to read display name, falling back to email: {e}");
            account.email.clone()
        }
    };

    let blob = session_blob::export_blob(account)?;

    Ok(AppleAccountInfo {
        email: account.email.clone(),
        display_name,
        is_free_account: kind == TeamKind::Free,
        team_id: entry.team_id,
        certificate_expiry_days,
        certificate_expiry_date,
        weekly_app_ids_used,
        weekly_app_ids_max: FREE_WEEKLY_APP_ID_MAX,
        session_blob: blob,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(team_type: Option<&str>, memberships: &[&str]) -> TeamEntry {
        TeamEntry {
            team_id: "TEAM1".to_string(),
            name: Some("Test".to_string()),
            r#type: team_type.map(|s| s.to_string()),
            status: None,
            memberships: memberships
                .iter()
                .map(|m| MembershipEntry {
                    name: m.to_string(),
                })
                .collect(),
        }
    }

    #[test]
    fn company_organization_is_paid() {
        assert_eq!(
            classify_team(&entry(Some("Company/Organization"), &[])),
            TeamKind::Paid
        );
    }

    #[test]
    fn individual_with_free_membership_is_free() {
        assert_eq!(
            classify_team(&entry(Some("Individual"), &["Free"])),
            TeamKind::Free
        );
        assert_eq!(
            classify_team(&entry(Some("Individual"), &["free provider"])),
            TeamKind::Free
        );
    }

    #[test]
    fn individual_with_multiple_memberships_is_paid() {
        assert_eq!(
            classify_team(&entry(Some("Individual"), &["Free", "Developer"])),
            TeamKind::Paid
        );
    }

    #[test]
    fn unknown_types_are_unknown() {
        assert_eq!(classify_team(&entry(None, &[])), TeamKind::Unknown);
        assert_eq!(
            classify_team(&entry(Some("Enterprise"), &[])),
            TeamKind::Unknown
        );
    }

    #[test]
    fn free_team_preferred_over_first() {
        let teams = vec![
            entry(Some("Company/Organization"), &[]),
            entry(Some("Individual"), &["Free"]),
        ];
        let selected = select_team(&teams).unwrap();
        assert_eq!(selected.r#type.as_deref(), Some("Individual"));
    }

    #[test]
    fn first_team_when_no_free() {
        let teams = vec![
            entry(Some("Company/Organization"), &[]),
            entry(Some("Individual"), &["Developer"]),
        ];
        let selected = select_team(&teams).unwrap();
        assert_eq!(selected.r#type.as_deref(), Some("Company/Organization"));
    }

    #[test]
    fn empty_teams_is_error() {
        assert!(select_team(&[]).is_err());
    }

    #[test]
    fn cert_expiry_without_certs_is_zero() {
        assert_eq!(cert_expiry(&[]), (0, String::new()));
    }

    #[test]
    fn cert_expiry_picks_latest() {
        let mk = |days: i64| DevelopmentCertificate {
            name: None,
            certificate_id: None,
            serial_number: None,
            machine_id: None,
            machine_name: None,
            cert_content: None,
            certificate_platform: None,
            certificate_type: None,
            status: None,
            status_code: None,
            expiration_date: Some(plist::Date::from(
                SystemTime::now()
                    + std::time::Duration::from_secs(days.max(0) as u64 * 86_400),
            )),
        };
        let certs = vec![mk(3), mk(6), mk(1)];
        let (days, date) = cert_expiry(&certs);
        assert!((5..=6).contains(&days), "got {days}");
        // RFC 3339 / ISO-8601 UTC shape: 2026-01-01T00:00:00[.fraction]Z
        // (fractional seconds appear when non-zero: 20-30 chars).
        assert!(date.ends_with('Z'), "got {date}");
        assert!(date.contains('T'), "got {date}");
        assert!((20..=30).contains(&date.len()), "got {date}");
    }
}
