//! Sign + install flows (M4.4): the real pipeline behind `sign_only_app`
//! (free FFI function) and `DeviceHandle::install_app` (UDL interface
//! method).
//!
//! Pipeline (each step emits progress through [`InstallProgressBridge`]):
//! rebuild the [`AppleAccount`] from the session blob -> `DeveloperSession`
//! -> (install only) register the device -> vendored isideload `Sideloader`
//! (certificate identity with `MaxCertsBehavior::Revoke`, app id
//! registration, provisioning profile, code signing) -> `install::install_app`
//! (AFC upload to PublicStaging + installation_proxy).
//!
//! Threading: blocking FFI. Apple calls run on the global auth runtime under
//! [`lock_auth`](crate::apple_auth) (they MUST stay serialized with the rest
//! of the auth surface); the device side goes through [`AnyProvider`]
//! (USB mux or TCP, M5) built from [`DeviceHandle::device_session`]
//! (short lock only).
//! The [`VaultBridge`] is installed in its thread-local for the duration of
//! the call (same pattern as the 2FA bridge), so the code-signing private
//! key never touches plaintext disk.
//!
//! Quota (10 new App IDs / week, free accounts): there is no portal API in
//! isideload to read the weekly counter, so the pre-check lives on the
//! Kotlin side (`weeklyAppIdsUsed`); Apple's own rejection still maps to a
//! user-facing error here.

use std::path::{Path, PathBuf};

use isideload::auth::apple_account::AppleAccount;
use isideload::dev::certificates::DevelopmentCertificate;
use isideload::dev::developer_session::DeveloperSession;
use isideload::dev::teams::TeamsApi;
use isideload::dev::devices::DevicesApi;
use isideload::sideload::builder::{
    ExtensionsBehavior, ExtensionsBehaviorSelection, MaxCertsBehavior, SideloaderBuilder,
    TeamSelection,
};
use isideload::sideload::bundle::Bundle;
use isideload::sideload::install;
use isideload::util::device::IdeviceInfo;
use plist::Dictionary;
use rootcause::prelude::*;
use zip::ZipArchive;

use crate::apple_auth::{anisette_provider, session_blob};
use crate::device::DeviceHandle;
use crate::errors::{SidekickError, map_io_error, map_isideload_report};
use crate::mux_provider::AnyProvider;
use crate::vault::{VaultBridge, VaultStorage, clear_vault_bridge, set_vault_bridge};

/// The install progress bridge, hand-written because uniffi 0.33 UDL mode
/// does NOT generate the trait for a `callback interface` (same rationale as
/// `TwoFactorBridge` / `VaultBridge`). Keep the signature in sync with
/// `sidekick.udl`. `Send + Sync` because isideload's install callback bound
/// requires it (the bridge is only ever called on the FFI thread anyway).
pub trait InstallProgressBridge: Send + Sync {
    /// Reports progress for one pipeline step; `percent` is 0-100.
    fn on_progress(&self, step: InstallStep, percent: i32);
}

/// One step of the sign+install pipeline (M4.4), in execution order.
///
/// Hand-written because uniffi 0.33 UDL mode consumes the scaffolding's
/// placeholder enum: the real type must live at the crate root (re-exported
/// from `lib.rs`), exactly like `SidekickError` in `errors.rs`. Keep the
/// variant names in sync with `sidekick.udl` — the Kotlin binding is
/// generated from the UDL, the Rust impl from this enum.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InstallStep {
    /// Rebuilding the Apple account from the session blob.
    AppleLogin,
    /// Retrieving (or creating) the code-signing certificate.
    Certificate,
    /// Registering the app id (+ app groups) on the developer portal.
    AppId,
    /// Downloading the team provisioning profile.
    Provisioning,
    /// Code-signing the extracted bundle.
    Signing,
    /// Uploading the signed bundle to the device (AFC, PublicStaging).
    Upload,
    /// Installing on the device (installation_proxy).
    Installation,
}

/// M12d: user-provided signing material (declared in `sidekick.udl`; the
/// scaffolding generates the FFI conversion impls, exactly like `IpaInfo`).
/// A PKCS#12 container (certificate + RSA private key) that replaces the
/// Apple-issued certificate identity when the user picks one in the library.
#[derive(Debug, Clone)]
pub struct SigningIdentity {
    /// Raw PKCS#12 (.p12/.pfx) container bytes.
    pub p12: Vec<u8>,
    /// Password protecting the container.
    pub password: String,
}

// ---------------------------------------------------------------------------
// No-op isideload callbacks
// ---------------------------------------------------------------------------
//
// SideKick pins every behavior (Revoke / Fixed), so the callback type
// parameters of `MaxCertsBehavior<C>` / `ExtensionsBehaviorSelection<E>` are
// phantom in the pinned variants: only the *type* of a function satisfying
// the callback trait is needed (isideload's blanket impls in
// `util/callbacks.rs` cover any `Fn` with the right output). Function
// pointer types satisfy those bounds; no function value is ever called.

type NoopCertsFuture = std::future::Ready<Result<Option<Vec<String>>, Report>>;

type NoopExtFuture = std::future::Ready<Result<ExtensionsBehavior, Report>>;

/// The concrete vendored sideloader type with SideKick's pinned callback
/// params (phantom fn-pointer types — no callback value is ever invoked).
type PinnedSideloader = isideload::sideload::sideloader::Sideloader<
    fn(Vec<DevelopmentCertificate>) -> NoopCertsFuture,
    fn(&[Bundle]) -> NoopExtFuture,
>;

// ---------------------------------------------------------------------------
// Progress mapping (pure, unit-tested)
// ---------------------------------------------------------------------------

/// Maps the vendored sign-phase progress (coarse checkpoints 0.1 certificate,
/// 0.15 app ids, 0.2 provisioning, 0.5 signing done) onto install steps.
fn sign_progress_step(f: f32) -> (InstallStep, i32) {
    let pct = |from: f32, span: f32| (((f - from) / span) * 100.0).clamp(0.0, 100.0) as i32;
    if f < 0.1 {
        (InstallStep::Certificate, pct(0.0, 0.1))
    } else if f < 0.15 {
        (InstallStep::AppId, pct(0.1, 0.05))
    } else if f < 0.2 {
        (InstallStep::Provisioning, pct(0.15, 0.05))
    } else {
        (InstallStep::Signing, pct(0.2, 0.3))
    }
}

/// Maps `install::install_app` progress (0-70 AFC upload, 70-100
/// installation_proxy) onto install steps.
fn install_progress_step(p: u64) -> (InstallStep, i32) {
    if p < 70 {
        (
            InstallStep::Upload,
            ((p as f64 / 70.0) * 100.0).clamp(0.0, 100.0) as i32,
        )
    } else {
        (
            InstallStep::Installation,
            (((p - 70) as f64 / 30.0) * 100.0).clamp(0.0, 100.0) as i32,
        )
    }
}

// ---------------------------------------------------------------------------
// Entitlements
// ---------------------------------------------------------------------------

/// Parses the user-supplied extra entitlements (plist/XML dictionary,
/// validated in M3) and forces `get-task-allow` true: sideloading always
/// produces a debuggable app (development profiles carry it anyway; forcing
/// keeps the M3 promise even if a profile ever omits it).
fn build_extra_entitlements(raw: &str) -> Result<Dictionary, SidekickError> {
    let mut dict: Dictionary = if raw.trim().is_empty() {
        Dictionary::new()
    } else {
        // Same plist parsing path as `ipa.rs` (validated XML plist).
        let value = plist::Value::from_reader(std::io::Cursor::new(raw.as_bytes()))
            .map_err(|e| {
                log::warn!("entitlements extra non valide: {e}");
                SidekickError::IpaError
            })?;
        value.into_dictionary().ok_or_else(|| {
            log::warn!("entitlements extra non è un dizionario plist");
            SidekickError::IpaError
        })?
    };
    dict.insert(
        "get-task-allow".to_string(),
        plist::Value::Boolean(true),
    );
    Ok(dict)
}

// ---------------------------------------------------------------------------
// IPA extraction
// ---------------------------------------------------------------------------

/// Extracts `ipa_path` (a zip) into `work_dir` and returns the single
/// `Payload/*.app` directory — the shape `Application::new` accepts, so the
/// vendored code never calls `isideload_vfs::fs::temp_dir()` (which resolves
/// to `/tmp`, not writable inside the Android sandbox).
fn extract_ipa(ipa_path: &Path, work_dir: &Path) -> Result<PathBuf, SidekickError> {
    let file = std::fs::File::open(ipa_path).map_err(map_io_error)?;
    let mut archive = ZipArchive::new(file).map_err(|e| {
        log::warn!("IPA non apribile: {e}");
        SidekickError::IpaError
    })?;

    std::fs::create_dir_all(work_dir).map_err(map_io_error)?;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).map_err(|e| {
            log::warn!("IPA corrotta: {e}");
            SidekickError::IpaError
        })?;
        // `enclosed_name` refuses zip-slip style entries (.., absolute).
        let Some(rel) = entry.enclosed_name() else {
            log::warn!("voce IPA saltata (percorso non sicuro)");
            continue;
        };
        let out = work_dir.join(rel);
        if entry.is_dir() {
            std::fs::create_dir_all(&out).map_err(map_io_error)?;
        } else {
            if let Some(parent) = out.parent() {
                std::fs::create_dir_all(parent).map_err(map_io_error)?;
            }
            let mut dest = std::fs::File::create(&out).map_err(map_io_error)?;
            std::io::copy(&mut entry, &mut dest).map_err(map_io_error)?;
        }
    }

    let payload = work_dir.join("Payload");
    let apps: Vec<PathBuf> = std::fs::read_dir(&payload)
        .map_err(|e| {
            log::warn!("IPA senza directory Payload: {e}");
            SidekickError::IpaError
        })?
        .filter_map(Result::ok)
        .map(|e| e.path())
        .filter(|p| p.is_dir() && p.extension().is_some_and(|ext| ext == "app"))
        .collect();
    match apps.len() {
        1 => Ok(apps.into_iter().next().expect("one app")),
        0 => {
            log::warn!("nessuna directory .app in Payload");
            Err(SidekickError::IpaError)
        }
        _ => {
            log::warn!("più directory .app in Payload: {}", apps.len());
            Err(SidekickError::IpaError)
        }
    }
}

/// Unique-ish work directory next to the IPA (the IPA lives in the app
/// cache, so this stays inside the sandbox).
fn work_dir_for(ipa_path: &Path) -> PathBuf {
    let millis = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    ipa_path
        .parent()
        .unwrap_or(Path::new("."))
        .join(format!("sidekick_extract_{millis}"))
}

// ---------------------------------------------------------------------------
// Vault bridge RAII
// ---------------------------------------------------------------------------

/// Installs the vault bridge for the duration of one FFI call and clears it
/// on exit (also clears any stale bridge first: `set_vault_bridge` asserts).
struct VaultGuard;

impl VaultGuard {
    fn install(bridge: Box<dyn VaultBridge>) -> Self {
        clear_vault_bridge();
        set_vault_bridge(bridge);
        Self
    }
}

impl Drop for VaultGuard {
    fn drop(&mut self) {
        clear_vault_bridge();
    }
}

// ---------------------------------------------------------------------------
// Shared flow pieces
// ---------------------------------------------------------------------------

/// Rebuilds the Apple account from the session blob (same steps as
/// `apple_restore_session`, minus the UI enrichment install does not need).
async fn restore_account(
    blob: &[u8],
    anisette_url: &str,
    storage_dir: &str,
) -> Result<(AppleAccount, String), Report> {
    use isideload::anisette::AnisetteDataGenerator;
    use std::sync::Arc;

    let (email, spd) = session_blob::parse_blob(blob)?;
    let provider = anisette_provider(anisette_url, storage_dir)?;
    let generator = AnisetteDataGenerator::new(Arc::new(tokio::sync::RwLock::new(provider)));
    // `None` for `err_429_retries`: no automatic retries against Apple.
    let mut account = AppleAccount::new(&email, generator, false, None, None).await?;
    account.spd = Some(spd);
    Ok((account, email))
}

/// The vendored sideloader with every SideKick-pinned behavior: first team,
/// revoke-oldest on the free-cert limit, extensions reuse the main profile,
/// Keystore-backed vault storage.
fn build_sideloader(
    dev_session: DeveloperSession,
    email: String,
    extra_entitlements: Dictionary,
    signing_identity: Option<crate::SigningIdentity>,
) -> Result<PinnedSideloader, Report> {
    let mut sideloader = SideloaderBuilder::new(dev_session, email)
        .team_selection(TeamSelection::First)
        .max_certs_behavior(MaxCertsBehavior::<
            fn(Vec<DevelopmentCertificate>) -> NoopCertsFuture,
        >::Revoke)
        .extensions_behavior(ExtensionsBehaviorSelection::<
            fn(&[Bundle]) -> NoopExtFuture,
        >::Fixed(ExtensionsBehavior::ReuseMain))
        .storage(Box::new(VaultStorage))
        .machine_name("SideKick".to_string())
        // Cleanup is SideKick's job (it owns the work dir lifecycle).
        .delete_app_after_install(false)
        .build();
    sideloader.set_extra_entitlements(extra_entitlements);
    // M12d: optional user-picked signing identity from the certificate
    // library (PKCS#12 with private key); replaces the Apple round-trip.
    if let Some(identity) = signing_identity {
        let cert_identity = isideload::sideload::cert_identity::CertificateIdentity::from_p12(
            &identity.p12,
            &identity.password,
        )?;
        sideloader.set_external_identity(cert_identity);
    }
    Ok(sideloader)
}

/// Signs [app_dir] (an extracted `.app` directory) with the given sideloader,
/// mapping the vendored progress checkpoints onto install steps.
async fn sign_with_progress<F>(
    sideloader: &mut PinnedSideloader,
    app_dir: PathBuf,
    team: isideload::dev::teams::DeveloperTeam,
    progress: &F,
) -> Result<PathBuf, Report>
where
    F: Fn(InstallStep, i32),
{
    let emit = |step: InstallStep, percent: i32| progress(step, percent);
    let progress_cb = |f: f32| {
        let (step, percent) = sign_progress_step(f);
        emit(step, percent);
        std::future::ready(())
    };
    // M7: guarantee the Certificate stage is announced even when the
    // certificate comes from the cache (the vendored progress may jump
    // straight past the 0.0-0.1 checkpoint, leaving the stage invisible).
    emit(InstallStep::Certificate, 0);
    let (signed_dir, _special) = sideloader
        .sign_app(app_dir, Some(team), false, Some(progress_cb), None, None)
        .await?;
    Ok(signed_dir)
}

// ---------------------------------------------------------------------------
// FFI entry: sign only (no device)
// ---------------------------------------------------------------------------

/// Signs an IPA without installing it; returns the path to the signed
/// `.app` bundle directory (the Kotlin side zips it for export). See the
/// UDL docs. Blocking.
#[allow(clippy::too_many_arguments)]
pub fn sign_only_app(
    session_blob: Vec<u8>,
    anisette_url: String,
    storage_dir: String,
    ipa_path: String,
    extra_entitlements: String,
    progress: Box<dyn InstallProgressBridge>,
    vault: Box<dyn VaultBridge>,
    signing_identity: Option<crate::SigningIdentity>,
) -> Result<String, SidekickError> {
    #[cfg(target_os = "android")]
    crate::init_logging();

    crate::apple_auth::init_tls()?;
    let _auth = crate::apple_auth::lock_auth();
    let _vault = VaultGuard::install(vault);

    let extra = build_extra_entitlements(&extra_entitlements)?;
    let ipa_path = PathBuf::from(&ipa_path);
    let work_dir = work_dir_for(&ipa_path);

    progress.on_progress(InstallStep::AppleLogin, 0);
    let app_dir = extract_ipa(&ipa_path, &work_dir)?;
    progress.on_progress(InstallStep::AppleLogin, 100);

    let emit = |step: InstallStep, percent: i32| progress.on_progress(step, percent);
    let result = crate::apple_auth::runtime().block_on(async {
        let (mut account, email) = restore_account(&session_blob, &anisette_url, &storage_dir)
            .await
            .context("restore account")?;
        let dev_session = DeveloperSession::from_account(&mut account).await?;
        let mut sideloader = build_sideloader(dev_session, email, extra, signing_identity)?;
        let team = sideloader.get_team().await?;
        sign_with_progress(&mut sideloader, app_dir, team, &emit).await
    })
    .map_err(|e| map_isideload_report(&e))?;

    // Success: the signed .app stays under work_dir; the Kotlin side owns
    // it from here (zips + exports, then deletes).
    log::info!("firma completata: {}", result.display());
    Ok(result.to_string_lossy().into_owned())
}

// ---------------------------------------------------------------------------
// FFI entry: export the signing identity (M15)
// ---------------------------------------------------------------------------

/// M15: the account's signing identity, exported for external tooling
/// (AltStore / SideStore / LiveContainer). Hand-written struct + UDL
/// dictionary, same pattern as [`SigningIdentity`].
#[derive(Debug, Clone)]
pub struct ExportedIdentity {
    /// PKCS#12 archive: certificate + RSA private key.
    pub p12: Vec<u8>,
    /// Archive password: the machine id (vendored `as_p12` convention,
    /// what AltStore/SideStore expect on import).
    pub password: String,
    /// Certificate serial number (uppercase, leading zeros trimmed).
    pub serial_number: String,
    /// Certificate expiry, formatted from the X.509 validity.
    pub not_after: String,
    /// Apple ID the identity belongs to.
    pub apple_id: String,
}

/// M15: exports the active account's Apple signing identity as a PKCS#12
/// archive — the same identity `sign_only_app` would use when no imported
/// certificate is selected. Blocking; requires a saved session. The export
/// resolves the identity exactly like a signing run (same pinned
/// `MaxCertsBehavior::Revoke`), so it may create/revoke portal
/// certificates: it is a user action only, never automatic.
pub fn export_signing_identity(
    session_blob: Vec<u8>,
    anisette_url: String,
    storage_dir: String,
    vault: Box<dyn VaultBridge>,
) -> Result<ExportedIdentity, SidekickError> {
    #[cfg(target_os = "android")]
    crate::init_logging();

    crate::apple_auth::init_tls()?;
    let _auth = crate::apple_auth::lock_auth();
    let _vault = VaultGuard::install(vault);

    crate::apple_auth::runtime()
        .block_on(async {
            let (mut account, email) = restore_account(&session_blob, &anisette_url, &storage_dir)
                .await
                .context("restore account")?;
            let mut dev_session = DeveloperSession::from_account(&mut account).await?;
            // Same team choice as `build_sideloader` (TeamSelection::First).
            let team = dev_session
                .list_teams()
                .await?
                .into_iter()
                .next()
                .ok_or_else(|| report!("No developer teams available"))?;
            let max_certs =
                MaxCertsBehavior::<fn(Vec<DevelopmentCertificate>) -> NoopCertsFuture>::Revoke;
            let identity = isideload::sideload::cert_identity::CertificateIdentity::retrieve(
                "SideKick",
                &email,
                &mut dev_session,
                &team,
                &VaultStorage,
                &max_certs,
            )
            .await?;
            let p12 = identity.as_p12(&identity.machine_id).await?;
            Ok(ExportedIdentity {
                serial_number: identity.get_serial_number(),
                not_after: identity.certificate.tbs_certificate.validity.not_after.to_string(),
                password: identity.machine_id.clone(),
                apple_id: email,
                p12,
            })
        })
        .map_err(|e| map_isideload_report(&e))
}

// ---------------------------------------------------------------------------
// FFI entry: sign + install on a connected device
// ---------------------------------------------------------------------------

impl DeviceHandle {
    /// UDL `install_app`: signs the IPA and installs it on this device.
    /// Blocking; requires a paired session. See the UDL docs.
    #[allow(clippy::too_many_arguments)]
    pub fn install_app(
        &self,
        session_blob: Vec<u8>,
        anisette_url: String,
        storage_dir: String,
        ipa_path: String,
        extra_entitlements: String,
        progress: Box<dyn InstallProgressBridge>,
        vault: Box<dyn VaultBridge>,
        signing_identity: Option<crate::SigningIdentity>,
    ) -> Result<(), SidekickError> {
        #[cfg(target_os = "android")]
        crate::init_logging();

        // Short lock: take the device session + pairing material, then run
        // the long flow without holding the device mutex.
        let (session, udid, pairing_dir) = self.device_session()?;
        let pairing_file = crate::pairing::load(&pairing_dir, &udid)
            .ok_or(SidekickError::NotPaired)?;
        let provider = AnyProvider::new(session, pairing_file, format!("sidekick-{udid}"));

        crate::apple_auth::init_tls()?;
        let _auth = crate::apple_auth::lock_auth();
        let _vault = VaultGuard::install(vault);

        let extra = build_extra_entitlements(&extra_entitlements)?;
        let ipa_path = PathBuf::from(&ipa_path);
        let work_dir = work_dir_for(&ipa_path);

        progress.on_progress(InstallStep::AppleLogin, 0);
        let app_dir = extract_ipa(&ipa_path, &work_dir)?;
        progress.on_progress(InstallStep::AppleLogin, 100);

        let emit = |step: InstallStep, percent: i32| progress.on_progress(step, percent);
        crate::apple_auth::runtime().block_on(async {
            let (mut account, email) = restore_account(&session_blob, &anisette_url, &storage_dir)
                .await
                .context("restore account")?;
            let dev_session = DeveloperSession::from_account(&mut account).await?;
            let mut sideloader =
                build_sideloader(dev_session, email, extra, signing_identity)?;
            let team = sideloader.get_team().await?;

            // Register this device on the portal (part of the certificate
            // phase from the UI's point of view).
            let device_info = IdeviceInfo::from_device(&provider).await?;
            sideloader
                .get_dev_session()
                .ensure_device_registered(&team, &device_info.name, &device_info.udid, None)
                .await
                .context("device registration")?;

            let signed_dir = sign_with_progress(&mut sideloader, app_dir, team, &emit).await?;

            emit(InstallStep::Upload, 0);
            install::install_app(&provider, &signed_dir, |p: u64| {
                let (step, percent) = install_progress_step(p);
                emit(step, percent);
            })
            .await
            .context("install on device")?;

            Ok::<_, Report>(())
        })
        .map_err(|e| map_isideload_report(&e))?;

        // Success: remove the whole work dir (extraction + signed bundle).
        if let Err(e) = std::fs::remove_dir_all(&work_dir) {
            log::warn!("impossibile rimuovere {}: {e}", work_dir.display());
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use zip::{ZipWriter, write::SimpleFileOptions};

    /// Builds a minimal synthetic IPA (Payload/Hello.app/Info.plist + a
    /// dummy binary) in a temp dir and returns its path.
    fn synthetic_ipa(dir: &Path) -> PathBuf {
        let ipa_path = dir.join("hello.ipa");
        let file = std::fs::File::create(&ipa_path).expect("create ipa");
        let mut zip = ZipWriter::new(file);
        let opts = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);

        zip.start_file("Payload/Hello.app/Info.plist", opts)
            .expect("start plist");
        zip.write_all(b"<?xml version=\"1.0\"?><plist version=\"1.0\"><dict/></plist>")
            .expect("write plist");
        zip.start_file("Payload/Hello.app/Hello", opts)
            .expect("start binary");
        zip.write_all(&[0xCA, 0xFE, 0xBA, 0xBE]).expect("write binary");
        zip.finish().expect("finish zip");
        ipa_path
    }

    #[test]
    fn extract_ipa_finds_the_single_app_dir() {
        let dir = std::env::temp_dir().join(format!("sidekick_install_test_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("mkdir");
        let ipa = synthetic_ipa(&dir);

        let work = dir.join("work");
        let app = extract_ipa(&ipa, &work).expect("extract");
        assert!(app.ends_with("Payload/Hello.app"), "unexpected app dir: {app:?}");
        assert!(app.join("Hello").is_file(), "binary not extracted");
        assert!(app.join("Info.plist").is_file(), "plist not extracted");

        std::fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn extract_ipa_rejects_an_archive_without_payload() {
        let dir = std::env::temp_dir().join(format!("sidekick_install_test_nopayload_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("mkdir");
        let ipa = dir.join("empty.ipa");
        let file = std::fs::File::create(&ipa).expect("create");
        let mut zip = ZipWriter::new(file);
        zip.start_file("README.txt", SimpleFileOptions::default())
            .expect("start");
        zip.write_all(b"no payload here").expect("write");
        zip.finish().expect("finish");

        assert!(matches!(
            extract_ipa(&ipa, &dir.join("work")),
            Err(SidekickError::IpaError)
        ));
        std::fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn sign_progress_maps_checkpoints_to_steps() {
        assert_eq!(sign_progress_step(0.0).0, InstallStep::Certificate);
        assert_eq!(sign_progress_step(0.05).0, InstallStep::Certificate);
        assert_eq!(sign_progress_step(0.1).0, InstallStep::AppId);
        assert_eq!(sign_progress_step(0.12).0, InstallStep::AppId);
        assert_eq!(sign_progress_step(0.15).0, InstallStep::Provisioning);
        assert_eq!(sign_progress_step(0.18).0, InstallStep::Provisioning);
        assert_eq!(sign_progress_step(0.2).0, InstallStep::Signing);
        assert_eq!(sign_progress_step(0.4).0, InstallStep::Signing);
        // Percentages stay inside 0-100.
        for f in [0.0, 0.05, 0.1, 0.15, 0.2, 0.3, 0.5, 0.9] {
            let (_, p) = sign_progress_step(f);
            assert!((0..=100).contains(&p), "percent out of range for {f}: {p}");
        }
    }

    #[test]
    fn install_progress_maps_upload_then_installation() {
        assert_eq!(install_progress_step(0).0, InstallStep::Upload);
        assert_eq!(install_progress_step(35).0, InstallStep::Upload);
        assert_eq!(install_progress_step(69).0, InstallStep::Upload);
        assert_eq!(install_progress_step(70).0, InstallStep::Installation);
        assert_eq!(install_progress_step(100).0, InstallStep::Installation);
        assert_eq!(install_progress_step(100).1, 100);
    }

    #[test]
    fn extra_entitlements_merge_and_force_get_task_allow() {
        // Empty input still forces get-task-allow.
        let dict = build_extra_entitlements("").expect("empty");
        assert_eq!(
            dict.get("get-task-allow"),
            Some(&plist::Value::Boolean(true))
        );

        // User entries survive; a user attempt to disable get-task-allow
        // does not.
        let dict = build_extra_entitlements(
            "<dict><key>com.apple.developer.team-identifier</key><string>ABC123</string>\
             <key>get-task-allow</key><false/></dict>",
        )
        .expect("parse");
        assert_eq!(
            dict.get("com.apple.developer.team-identifier"),
            Some(&plist::Value::String("ABC123".into()))
        );
        assert_eq!(
            dict.get("get-task-allow"),
            Some(&plist::Value::Boolean(true))
        );

        // Garbage is rejected.
        assert!(matches!(
            build_extra_entitlements("this is not a plist at all"),
            Err(SidekickError::IpaError)
        ));
    }
}