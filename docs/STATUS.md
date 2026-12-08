# SideKick — Status (short; read this instead of PROGRESS.md)

Legend: **VERIFIED** = ran and observed on real hardware/tests. **COMPILES-ONLY** = builds, not run. **STUB** = returns `Result.failure("Non ancora implementato")`.
Full history (M0–M3 research, debugging logs, evidence): `docs/PROGRESS.md` — frozen, do not read, `grep -n` only. Add max 5 lines per milestone here, never long logs.

## Environment (machine-local, never committed)

- JDK 21 (NOT 27): `~/.gradle/gradle.properties` → `org.gradle.java.home=/usr/lib/jvm/java-21-openjdk`.
- Android SDK platform `android-36.1`, build-tools `36.1.0`, NDK `r30`; `local.properties`, `debug.keystore` gitignored.
- Rust: rustup + target `aarch64-linux-android`, `cargo-ndk` 4.1.2.
- Checks: `cd rust && cargo test --workspace && cargo clippy --workspace --all-targets`; `./gradlew testDebugUnitTest assembleDebug`; device: `./gradlew connectedDebugAndroidTest` (Pixel 8, Wi-Fi adb `192.168.188.65:<PORT>`, ask the user for the port).

## Milestones

| Milestone | State | Notes |
|---|---|---|
| M0 baseline | DONE, VERIFIED | build green |
| M1 USB + pairing | DONE, approved | attach, mux, lockdown, pairing, restore, Dev Mode read VERIFIED on iPad. AMFI reveal COMPILES-ONLY. Wi-Fi = flag only |
| M2 Apple auth + anisette | DONE, VERIFIED on device | login, 2FA (trusted device), team/account type, session restore. Anisette default `https://ani.iloader.app` (`ani.sidestore.io` cannot provision) |
| M3 IPA library | DONE, VERIFIED on device | import/edit/reset/delete, 3-active-apps limit; synthetic IPAs only |
| M4 sign + install | IN PROGRESS | see below |
| M5 Wi-Fi + auto refresh | TODO | |
| M6 hardening | TODO | Keystore encryption of pairing records/anisette/library, README |

## Open issues / limitations (carry-over)

- 2FA contract: only a code string (no SMS/number selection); `NeedsUnknown2FA` + `SubmitCode` bails.
- Session restore needs network (`AppleAccount::new` does I/O).
- `weeklyAppIdsMax` pinned to 10 (`max_quantity` semantics unverified).
- Anisette state, pairing records, `library.json`, IPAs are plaintext 0600 in app-private storage (M6).
- No asset-catalog writer: icon replacement refused (`IpaIconUnsupported`) for `Assets.car`-only apps.
- `get-task-allow` / extra entitlements are validated in M3 but applied only at signing (M4).
- Only synthetic IPAs tested; a real App Store IPA (FairPlay, `Assets.car`, big) is untested until the M4 manual test.
- `resetPairingFiles` leaves open sessions with the in-memory pairing until next attach.
- idevice cert-chain bug + `canonical_pair.rs` fix: upstream issue drafted in `docs/upstream-issue-idevice.md`, NOT opened (waiting for the user).

## M4 — sign + install: sub-tasks (one per session)

Goal and acceptance: `docs/SPEC.md` § M4. Order of `InstallStep`: APPLE_LOGIN, CERTIFICATE, APP_ID, PROVISIONING, SIGNING, UPLOAD, INSTALLATION.

- [x] **M4.1** `MuxHandle` (cloneable, no shutdown-on-drop) in `sidekick-usbmux` — commit `bb232f3`. COMPILES-ONLY.
- [x] **M4.2** `MuxProvider` in `sidekick-core/src/mux_provider.rs`: `IdeviceProvider` over `MuxHandle`+`PairingFile`, `connect` via `spawn_blocking`, Debug redacts keys. New `test-util` feature in `sidekick-usbmux` (`MuxHandle::dead_for_test`). Commit `cfdf9ee`. VERIFIED (4 host unit tests; happy-path connect only in the M4 manual test).
- [ ] **M4.3** Vault storage: implement isideload's `SideloadingStorage` with Keystore-encrypted data through a UniFFI callback (like `TwoFactorBridge`/`SessionVault`). Private keys are stored under `{sha256(email)}/key` (PKCS#8 DER) — never plaintext on disk.
- [ ] **M4.4** Rust install flow in `sidekick-core` (new module, e.g. `install.rs`), blocking FFI call with a synchronous progress callback bridge: rebuild `AppleAccount` from the session blob → `DeveloperSession::from_account` → team → `ensure_device_registered` → `CertificateIdentity::retrieve` (free-cert limit: revoke oldest, log it) → extract IPA → `Application::new` → quota pre-check (10 App IDs/week) + `register_app_ids` → `download_team_provisioning_profile` → `sign::sign` → `install::install_app` (AFC to PublicStaging + installation_proxy, progress 0–100). Apply `get-task-allow` / validated extra entitlements here.
- [ ] **M4.5** Kotlin `RealSideloadCore.install()` emitting `InstallStep` (Italian errors + technical log line) and `signOnlyApp` (zip the signed `.app` into `Payload/…ipa`, export to Downloads via MediaStore). No `SideloadCore` signature changes.
- [ ] **M4.6** DELIVERY per `docs/SPEC.md` (build, adb install, logcat, report table, manual test checklist), then STOP.

Design decisions already taken (do not re-investigate; if one turns out wrong, report it):
- `MuxDevice` must NOT be `Clone` (its `Drop` shuts the device down); use `MuxHandle` instead.
- Live `AppleAccount` is NOT kept: rebuild it per install from the session blob (one extra Apple request, no automatic retry).
- Progress to Kotlin through a hand-written callback trait + thread-local slot, synchronous on the FFI thread (same pattern as `TwoFactorBridge`).
- Open question for M4.4 (check with ONE grep when you get there): `isideload_vfs::fs::temp_dir` may not resolve to a writable path on Android; if not, set `TMPDIR` to the app cache dir or pass an already-extracted directory.
- Which runtime drives the flow (global auth RUNTIME + `AUTH_LOCK` in `apple_auth/mod.rs` vs `DeviceHandle`'s own `rt`) is still to be decided in M4.4; Apple calls must stay serialized with the auth lock.
