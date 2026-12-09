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
| M4 sign + install | DONE, VERIFIED on device | manual iPad test passed 2026-12-08 ("funziona perfettamente") |
| M5 Wi-Fi + auto refresh | DONE (phone-side VERIFIED) | delivered 2026-12-09; iPad-side Wi-Fi/manual checklist pending user |
| M6 hardening | DONE | delivered 2026-12-09; Wi-Fi lockdown issue documented as top open issue |

## Open issues / limitations (carry-over)

- **WI-FI CONNECTION PROBLEM (user-reported 2026-12-09, symptoms/details TBD — deferred by the user)**: investigate on a dedicated session. **Evidence captured 2026-12-09 (M6.5 smoke, live iPad at 192.168.188.11)**: NSD discovers the iPad (advertises port 32498, not 62078 — noted, but the 62078 pre-check passes); TCP connect to 62078 succeeds, then the FIRST `GetValue(UniqueDeviceID)` fails with a generic `LockdownException: LockdownError` (3/3 retries). Likely places: Kotlin `RealSideloadCore.kt` (`scanWirelessDevices`, `discoverNsd`/`resolveNsd`, `tcpReachable`, `trackWireless`, `restoreWirelessDevices`); Rust `sidekick-core/src/device.rs` (`new_tcp`, `restore_stored`, `connect_lockdown` — pairing record matched by HostID; SSL handshake / device cert validation), `lib.rs` (`open_device_tcp`); iOS side: iPad unlocked + trusted, same subnet vs phone hotspot. Next step: make the LockdownException carry the idevice error cause (currently opaque) and re-capture with `adb logcat -s SideKickCore SideKickRefresh` while scanning.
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
- [x] **M4.3** Vault storage: Keystore-backed `VaultStorage` via `VaultBridge` (UDL callback) + Kotlin `VaultStore` (AES-256-GCM, `[version][iv][ct+tag]`, atomic write). Commit `70f048c`. VERIFIED host-side; Keystore path COMPILES-ONLY (like SessionVault).
- [x] **M4.4** Rust install flow in `sidekick-core/src/install.rs`: `sign_only_app` + `DeviceHandle.install_app` (UDL: `InstallStep`, `InstallProgressBridge`). Session-blob account restore → `DeveloperSession` → device registration → pinned `Sideloader` (First team, Revoke certs, extensions ReuseMain, `VaultStorage`, `set_extra_entitlements` vendor patch; `get-task-allow` forced) → manual zip extraction (no `temp_dir`) → sign → AFC install. Commit `21cc136`. VERIFIED (60 tests, clippy, gradle); device path COMPILES-ONLY until M4.6.
- [x] **M4.5** Kotlin `RealSideloadCore.install()` (channelFlow + Rust progress bridge → `InstallStep`, Italian errors + logLine, quota pre-check `weeklyAppIdsUsed`/`weeklyAppIdsMax`, post-install bookkeeping) and `signOnlyApp` (`sign_only_app` → zip `Payload/<name>.app` → MediaStore Downloads, API 29+ only, below that an honest Italian failure). No `SideloadCore` signature changes. Commit `48fbecc`. VERIFIED (gradle unit tests + assembleDebug); device paths COMPILES-ONLY until M4.6.
- [x] **M4.6** DELIVERY done: `testDebugUnitTest assembleDebug` OK, APK installed + launched on the Wi-Fi adb device (Pixel 8, `192.168.188.65:5555`), logcat clean (no FATAL EXCEPTION; `sidekick-core 0.1.0` loaded, IPA library loaded). Manual iPad test PASSED (user confirmed 2026-12-08: "funziona perfettamente").

## M5 — Wi-Fi + automatic refresh (planning approved by the user 2026-12-08)

- [x] **M5.1** Rust TCP lockdown: generalize the install/sign pipeline over `Box<dyn IdeviceProvider>`; `DeviceHandle` gains a TCP transport; new UDL `open_device_tcp(ip_address, pairing_dir)` matching a stored pairing record by HostID. Host tests where possible. Commit `0f738df`. VERIFIED (50 cargo tests, clippy, gradle compile); TCP happy path COMPILES-ONLY (host tests cover dead-port/malformed-IP only), device check in M5.6.
- [x] **M5.2** Kotlin wireless: `scanWirelessDevices` via NsdManager (`_apple-mobdev2._tcp`, resolve + verify over TCP lockdown); `addManualWirelessDevice(name, ip)`; devices list with `ConnectionType.WIFI`. `Entry` generalized (stable negative keys for Wi-Fi, nullable `usbDevice`), `toDevice` parameterized by connection type. COMPILES-ONLY: NSD/TCP need real hardware, manual test in M5.6.
- [x] **M5.3** `setDeviceAutoRefresh(deviceId, enabled)` + per-device flag persistence (contract already carries `autoRefreshEnabled`). Plus the Wi-Fi device registry (`wireless_devices.json`, paired devices only) with startup re-hydration: reachable devices come online over TCP, unreachable ones stay as honest offline entries. COMPILES-ONLY (persistence/restore paths need device + restart).
- [x] **M5.4** `refreshAll()`: re-sign + reinstall active apps expiring within N days on reachable auto-refresh devices; fill `renewalHistory`. `install()` refactored into a shared `installFlow()` helper; history capped at 50, most-recent-first. COMPILES-ONLY (end-to-end refresh needs device + account, checked in M5.6).
- [x] **M5.5** Background: WorkManager periodic worker + foreground service (Android 14+ type `dataSync`) + POST_NOTIFICATIONS; `RefreshSettingsStore` interface injected from the Application + minimum `WirelessViewModel` change (no `SideloadCore` changes). New package `com.example.background` (store/scheduler/worker/service/runner); `RealSideloadCore` takes the optional store and honours `wifiOnly` in refreshAll. COMPILES-ONLY (job firing + FGS need device, checked in M5.6).
- [x] **M5.6** DELIVERY per `docs/SPEC.md`, then STOP. Device check 2026-12-09 on Pixel 8: app launches without crashes, scheduler logs "pianificato ogni 12h", the periodic job fired and ran refreshAll end-to-end (honest FAILED event without Apple session), FGS started/stopped cleanly. iPad-side flows (NSD hit, TCP pairing, Wi-Fi install, real refresh) = user manual checklist.

M5 design decisions:
- `idevice` 0.1.68 ships `TcpProvider` (feature `tcp`): `IdeviceProvider` over `TcpStream` + stored `PairingFile` — wireless = lockdown TCP 62078, no new crate; enable the `tcp` feature in `sidekick-core/Cargo.toml`.
- A wireless device must already be paired over USB (record `<udid>.plist`); the TCP open matches the record by the HostID from the handshake. No automatic Wi-Fi pairing setup.

Design decisions already taken (do not re-investigate; if one turns out wrong, report it):
- `MuxDevice` must NOT be `Clone` (its `Drop` shuts the device down); use `MuxHandle` instead.
- Live `AppleAccount` is NOT kept: rebuild it per install from the session blob (one extra Apple request, no automatic retry).
- Progress to Kotlin through a hand-written callback trait + thread-local slot, synchronous on the FFI thread (same pattern as `TwoFactorBridge`).
- RESOLVED (M4.4): `isideload_vfs::temp_dir` → `/tmp`, not writable on Android; SideKick extracts the IPA itself into the app cache and passes the `.app` dir to `Application::new`.
- RESOLVED (M4.4): the flow runs on the global auth RUNTIME under `AUTH_LOCK` (Apple calls serialized); the device mutex is held only for the short `mux_session()` lock.
- RESOLVED (M4.4): no isideload API reads the weekly App ID quota; the 10/week pre-check lives in Kotlin (`weeklyAppIdsUsed`), Apple's rejection maps via `map_isideload_report`.

## M6 — hardening: sub-tasks (one per session)

Goal and acceptance: `docs/SPEC.md` § M6 — Italian error mapping, cancellation, retry with backoff (never against Apple login), log level respected, Keystore encryption of pairing records, README with build steps, `./gradlew testDebugUnitTest` green.

- [x] **M6.1** Log level respected + cancellation safety: custom dynamic Rust logger (atomic level filter replacing fixed `android_logger` init), UDL `set_log_level`, Kotlin `setLogLevel` implemented (persist + apply at startup + update StateFlow); audit coroutine `catch (t: Throwable)` blocks to rethrow `CancellationException`. VERIFIED: cargo tests 50, clippy clean, gradle testDebugUnitTest green; runtime level check on device in M6.5.
- [x] **M6.2** Keystore encryption of pairing records: Rust `pairing.rs` stores records encrypted (`SKP1` magic + AES-256-GCM, UDID as AAD) through the new `PairingCryptoBridge` callback (UDL `set_pairing_crypto`, registered in the bootstrap before any device open); plaintext records upgrade on first load; legacy plaintext path kept for host tests. Kotlin `PairingCryptoStore` (Keystore alias `sidekick_pairing_key`, synchronised, never throws). VERIFIED: 51 cargo tests (incl. encrypted-format test), clippy clean, gradle testDebugUnitTest + assembleDebug green; on-device re-pair flow in M6.5.
- [x] **M6.3** Retry with backoff for Wi-Fi/TCP device connections only (never against Apple endpoints/login) + audit Italian error mapping on all user-facing paths. `openDeviceTcpWithRetry` (3 tentativi, backoff 400 ms ×3, cancellation propagates) su restore/NSD/aggiunta manuale; mapper `italianMessage` esaustivo (when senza else). VERIFIED: gradle test green; retry su Wi-Fi instabile in M6.5.
- [x] **M6.4** README with build steps; `./gradlew testDebugUnitTest assembleDebug` green; cargo tests + clippy green. README in English (stack, prerequisites, build, layout, security notes, limitations). VERIFIED: gradle + 51 cargo tests + clippy all green 2026-12-09.
- [x] **M6.5** DELIVERY per `docs/SPEC.md`, then STOP. Device check 2026-12-09 on Pixel 8: install + launch without crashes, scheduler + refresh job run, NSD discovers the iPad live; TCP 62078 connects but first GetValue fails (documented in the Wi-Fi TODO with the exact evidence).

M6 design notes:
- Contract `LogLevel` = INFO/DEBUG/VERBOSE → Android logcat I/D/V; Rust `log` crate filtered by a `static AtomicU8` checked in a small custom `log::Log` impl writing via `android_log-sys` (keeps the "SideKickCore" tag).
- Cancellation: the contract has no cancel API; "cancellation" = cooperative cancellation must work (collector cancel → flow stops, no swallowed `CancellationException`, no crashes from late FFI callbacks).

## M7–M16 — improvement plan (user-confirmed 2026-12-09, `docs/Miglioramenti.md`)

Order confirmed by the user; do not stop between milestones (user unreachable). Questions/tests go to `docs/FEEDBACK.md` (Italian), summarized at the end. UI rules: Material 3, mirror the current UI style, keep UI code clear and well-commented (another agent may rewrite it).

- [x] **M7** (punto 1) Install pipeline UI: emit STARTED **and** DONE per stage from the core (Certificado cache hit included), guaranteed stage closure in the UI, `LinearProgressIndicator` with real percentages for Signing/Upload/Installation instead of spinners. DONE: Rust emits Certificate 0% up front; Kotlin bridge closes the previous stage (DONE) before each new RUNNING and carries the percent; final close before INSTALLATION done; stepper shows Material 3 `LinearProgressIndicator` + % for running stages with known progress. VERIFIED: gradle green + 51 cargo tests; visual check on device pending (see FEEDBACK).
- [x] **M8** (punto 7) Device management: research iTunes-replacement tools (iMazing, 3uTools, Apple Configurator) and decide the cut; implement installed-apps lookup (InstallationProxy), bulk uninstall, per-app storage (house_arrest). Contract: ADD-only allowed. DONE: `list_installed_apps` + `uninstall_app` via installation_proxy (Rust+UDL+contract+Real+Fake) and "App installate" card (selection, bulk uninstall with confirm, system-apps filter) on Device screen. Storage size NOT done: no public API in the idevice crate (house_arrest only vendors containers); candidates: AFC container walk (slow) or private services — decision in FEEDBACK. Research cut (iMazing/3uTools style): worth adding later = screenshots (screenshotr, easy) and per-app file sharing (house_arrest VendContainer); skip = backup, media sync, messages. Commits `9c68a48`, `ec27dad`, `a4e4c0e`.
- [x] **M9** (punto 3) DONE: counter now derived from Apple's `availableQuantity` (only NEW app ids consume it; Apple resets the 7-day window itself → no local persistence needed, better than the planned "new-vs-reused" diff which would miss ids created from Xcode/web). Kotlin: removed optimistic +1, best-effort background refresh after install. Commits `df66d59`, `a91dcb1`.
- [x] **M10** (punto 9) i18n DONE: all user-facing strings via resources (337), full EN translation in `values-en` (IT default), core error mapper + install-stage/renewal/snackbar messages resolve in system locale; VMs get the app context from the factory. Commits `0b3235a`, `115454b`, `b4b0a6a`, `42926f7`. Left as-is: log lines (dev-facing), FakeSideloadCore (M16).
- [x] **M11** (punto 2) Real per-device "installed" state DONE: `installedBundles` cache (UDID → bundle IDs) in the core, real lookups on pair/connect, after install and uninstall, persisted in `installed_bundles.json`; library badge "Installata su N disp." + detail dialog. Contract ADD-only as authorized. Commits `7a341eb`, `bc8c0e4`.
- [x] **M12** (punti 4+5a) Multi-account Apple + certificate library DONE. M12a: per-account namespaces (`accounts.json` registry, session blob + Rust state dir keyed by sha256(email), one-shot legacy migration, logout clears only the active account). M12b: `accounts`/`selectAccount` contract (ADD-only) + switcher card (2+ accounts). M12c: `.p12`/`.pfx`+PEM import with expiry validation (`CertImport`, 5 JVM tests), Keystore-encrypted library + UI card. M12d: signing-identity picker — vendor patch (`CertificateIdentity::from_p12`, `Sideloader::set_external_identity`), optional `SigningIdentity` UDL param, "Usa per la firma" toggle in the library. Commits `74c0146`, `fe713e5`, `102cbf4`, `6dc272e`, `76c9c34`, `2e56e73`, `89f0b21`, `63e334e`. Known gaps in FEEDBACK (anisette state globale del vendor, password .p12 nel vault, limiti account gratuiti).
- [x] **M13** (punto 6) App store DONE. Contract add-only (`storeSources`, add/remove source, `refreshStoreSource`, `downloadStoreApp`); `StoreIndex` lenient parser (AltStore/Scarlet/esign dialects, 8 Robolectric tests); streamed download with sha256-while-copying + 512 MB cap; import into the IPA library with provenance in `store-origin.json`; new Store tab (source cards, catalog, download). Commits `376003b`, `cb5761e`. No default sources seeded (see FEEDBACK).
- [x] **M14** (punto 5b) Enterprise certificate sources: DONE — sorgenti aggiunte dall'utente (nessun default), repo GitHub (tree API, convenzione NexSideloading `<org>/<org>.p12` + `password.txt`) o indice JSON lenient; elenco remoto + import nella libreria M12c (password transiente, sha256 se dichiarato, p12 in cache sempre cancellato). VERIFIED: 22 unit test, parità 412/412; import su dispositivo COMPILES-ONLY (certificati al momento revocati). Avvertenze in FEEDBACK.
- [x] **M15** (punto 8) Export certificato DONE: identità Apple dell'account attivo esportata come .p12 (password = machine id, convenzione AltStore/SideStore/LiveContainer). FFI `export_signing_identity` (retrieve + as_p12), contratto add-only `exportSigningIdentity`, card + dialog (seriale/scadenza/password con copia) + salvataggio SAF in Account. Commits `89323dd`, `adb3668`, `97c8a87`. Round-trip Apple COMPILES-ONLY (test su dispositivo in FEEDBACK).
- [x] **M16** (punto 10) Fake removal DONE: gone `FakeSideloadCore` (864 lines), `SimulationControls`, `-PuseFake`/`USE_FAKE_CORE`, switch «Simula errori casuali», 3 pulsanti simulazione USB e `DeviceUiState.Error` (raggiungibile solo col simulatore). L'app usa sempre RealSideloadCore; conservato l'helper reale «Segna come attiva» (`revealDeveloperMode`). Commit `0875bb9`. VERIFIED: 15 test verdi, parità stringhe 404/404.

## Bug-fix batch (user-reported 2026-12-09, 8 items)

1. Toggle app di sistema invertito: `b1575c6` (VERIFIED via codice; test device pending). 2. Store redesign (search, icone Coil, progress determinate): `5356c9c` + core `f3e659d` (COMPILES-ONLY). 3. App+Store fused in un tab (TabRow) con sorgenti in subpage: `5356c9c` (COMPILES-ONLY). 4. Progress pipeline determinate: `4c36767`. 5. «Aggiungi account» sempre raggiungibile: `f7fdae0`. 6. Crash occasionale: BOM Compose 2024.09.00→2025.09.01 (`2722c42`; root cause system-side, vedi FEEDBACK). 7. Lag elenco app device: LazyColumn + key stabili `6b55224`. 8. Card metodo di firma + sheet (account + certificati locali/remoti): `d90da0d`. VERIFIED: 22/22 test, parità stringhe OK.
