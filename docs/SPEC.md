# SideKick – Core implementation spec

Single source of truth for the agent. At the start of a task read only the section of the current milestone (plus the rules below); do not re-read this file or `docs/STATUS.md` later in the same session. Current state, open issues and sub-tasks live in `docs/STATUS.md`; `docs/PROGRESS.md` is a frozen archive (grep only). Only the user edits this file; if you think it must change, propose the change and wait.

Report to the user in Italian. Code and comments in English. User-visible error strings in Italian.

## Goal

SideKick is an Android app that signs iOS IPAs with a FREE Apple ID and installs/refreshes them on an iPhone/iPad over USB (OTG) and Wi-Fi. The UI (Kotlin/Compose) and the contract `SideloadCore` already exist, with a `FakeSideloadCore`. You write the real core behind the interface.

## Workflow rules

1. Work on branch `feat/real-core`.
2. COMMIT AFTER EVERY CHANGE: one logical change per commit, conventional messages (`feat:`, `fix:`, `build:`, `test:`, `docs:`). Never batch, never rewrite history. Try `git push -u origin feat/real-core` at the end of each milestone; if auth fails, do not loop, just note it in the report.
3. NEVER INVENT APIs. Before using a crate/class/protocol detail, check it with ONE targeted `grep -n -A 20` in the source (`~/.cargo/registry/src/*`, vendored crates, Android SDK sources), never by reading whole modules, then write the code: a compile error is the verification. If still unsure, write a minimal compile test. Names and byte values marked "verify" are from memory and may be wrong.
4. Do NOT change `SideloadCore` signatures or the Compose UI. You may add new interfaces/classes. Allowed UI exceptions are only those explicitly listed in this file. If a contract change is truly needed, stop and send a proposal.
5. Keep `docs/STATUS.md` (state / how verified / open issues) current: at most 5 lines per sub-task, no long logs, commit it with the sub-task. `docs/PROGRESS.md` is frozen.
6. Never claim something works unless you ran it. Label every feature VERIFIED (ran and observed, say on what), COMPILES-ONLY or STUB. A STUB must return `Result.failure("Non ancora implementato")`, never fake success or fake data. A path that was never executed is not VERIFIED.
7. Secrets: never log or commit Apple ID, password, tokens, cert private keys, pairing records. Redact in logs. Tokens/keys are stored encrypted with an Android Keystore key. Never store the password.
8. Limited context: small steps, never read a whole file over 200 lines or the same range twice, re-read only the lines you are about to edit, run builds/tests often.
9. Machine-local setup is never committed: `~/.gradle/gradle.properties` (JDK 21, not 27), `local.properties`, `debug.keystore`.
10. Milestones are split into sub-tasks in `docs/STATUS.md`. Do ONE sub-task per session: commit, update STATUS, report in at most 10 lines, STOP. The full DELIVERY below happens at the end of the milestone (last sub-task).

## Apple-facing rules (apply to every milestone)

- No automatic retries against Apple endpoints: at most one attempt per user action. On error, show the message and stop (risk of account lockout).
- Tests that need real credentials are `#[ignore]` and read environment variables. The agent does NOT run them; the user tests logins by hand on the phone.
- Never put real Apple IDs, passwords or tokens in code, tests, logs, commits or STATUS.md.
- Free account limits to respect: max 3 active apps, 10 App IDs per week, 7-day certificates/profiles.

## Architecture

- Rust workspace `rust/sidekick-core` (cdylib + rlib), bindings via UniFFI. Use rustls, not openssl. Only arm64-v8a is required.
- Gradle task `buildRust` (cargo-ndk) before preBuild; `.so` into `app/src/main/jniLibs/arm64-v8a`. `buildConfigField USE_FAKE_CORE` (default false, override with `-PuseFake=true`).
- Kotlin: `core/real/RealSideloadCore : SideloadCore` holds the StateFlows and persistence, delegates to Rust. `SideKickApplication` picks Real or Fake.
- `UsbBridge` (Kotlin): UsbManager, attach/detach, permission, passes the USB fd to Rust.
- Rust modules: usb_mux, lockdown/pairing (incl. `canonical_pair.rs`), services (afc, installation_proxy, amfi), apple_auth, provisioning, ipa, signer, store.
- Reuse existing crates where possible (`idevice`, `isideload`, `apple-codesign`/zsign, `rusb`). Document each choice in STATUS.md (one line).

## USB without usbmuxd (implemented in M1, kept for reference)

Android has no usbmuxd. The mux layer runs in userspace: Rust opens the device from the Kotlin-provided fd, finds the usbmux interface, implements the mux protocol (handshake, per-connection seq/ack/window) and exposes `connect(port)` as an async stream. Lockdown runs on port 62078 over it; services are started with StartService and reached through the same mux. Reference: libimobiledevice/usbmuxd (`src/usb.c`, `src/device.c`).

## Milestones

### M1 – USB + pairing: DONE (approved by the user)
Verified on hardware: attach, mux handshake, lockdown info, pairing with Trust tap, persisted pairing record, session restore after restart, AMFI Developer Mode status with Dev Mode ON, real values in the UI.
Honest labels to keep in STATUS.md:
- Dev Mode status read = VERIFIED (only with Dev Mode ON).
- AMFI reveal = COMPILES-ONLY (never run with Dev Mode OFF).
- Wi-Fi sync = flag set only; real Wi-Fi connection is NOT verified (M5).
Open items:
- Sentinel values (battery -1%, "N/D") must never be shown as data: hide the field or show "—". Allowed UI exception: minimal change in the Dispositivo screen.
- Pairing records are 0600 in app-private storage, plaintext: encrypt with an Android Keystore key in M6.
- Document the idevice bug (RootCertificate == HostCertificate) and the `canonical_pair.rs` fix; draft the upstream issue in `docs/upstream-issue-idevice.md` without opening it.

### M2 – Apple auth + anisette
- `login(email, password, onTwoFactor)`: SRP/GrandSlam auth, anisette from `anisetteUrl` (default https://ani.iloader.app; https://ani.sidestore.io is dead for provisioning since 2026-10 — Apple-side 401, see `docs/PROGRESS.md` (archive); verify a candidate with a plain GET that it responds, without logging in, and document the outcome; if dead, report and propose alternatives), 2FA through the callback (trusted device or SMS code).
- Return `AppleAccount` with REAL data: team id, account type FREE/DEVELOPER, certificate expiry, App ID counter. No defaults.
- Session: Rust returns an opaque blob; Kotlin encrypts it with Android Keystore (AES-GCM) and stores it. Never the password.
- Implement `testAnisette`, `setAnisetteUrl`, `logout`.
- Test the SRP/2FA state machine with mocked HTTP responses where possible.
- DELIVERY then STOP. The report must include the exact checklist for a manual login test (fields, expected screens, what must appear after 2FA).

### M3 – IPA library
- `importIpa(Uri)`: copy via ContentResolver to `filesDir/ipas/<id>/original.ipa`; parse Info.plist (binary or XML): name, bundle id, version, build, MinimumOSVersion, largest AppIcon (iOS PNGs may be CgBI-crushed: handle), size.
- `editIpa(IpaEdits)`: display name, bundle id (auto-generate = deterministic suffix from team id), version, build, min iOS, icon replacement; flags: remove app extensions (PlugIns/, Extensions/, Watch), remove device restrictions (UISupportedDevices), file sharing (UIFileSharingEnabled + LSSupportsOpeningDocumentsInPlace), force debug (get-task-allow), validated extra entitlements. Never touch `original.ipa`; `resetAppToOriginal` rebuilds from it.
- `deleteApp`, persisted `apps` flow, `setAppActive` enforcing max 3 active apps on FREE accounts (`Result.failure` on the 4th).
- Tests with a tiny synthetic IPA built in the test. No copyrighted apps in the repo.

### M4 – Sign + install
- `install(appId, deviceId)` emits `InstallStep` in order: APPLE_LOGIN, CERTIFICATE (reuse or create via CSR; if the free-account cert limit is hit, revoke the oldest and log it explicitly), APP_ID (explicit App ID; enforce 10/week with a clear message), PROVISIONING (register UDID, fetch profile), SIGNING (nested frameworks/dylibs first, embed profile, entitlements from profile + edits), UPLOAD (AFC to PublicStaging, verify), INSTALLATION (installation_proxy, progress mapped to `InstallStep.progress`). Errors become `StepState.ERROR` with an Italian message plus a technical log line.
- `signOnlyApp`: export the signed IPA to Downloads via MediaStore.
- Installing over an existing app with the same bundle id keeps its data.
- ACCEPTANCE: a small test IPA provided by the user installs on the iPad and launches after trusting the developer cert in Settings.

### M5 – Wi-Fi + automatic refresh
- Discovery with NsdManager (`_apple-mobdev2._tcp`, verify); lockdown over TCP 62078 with the stored pairing record. Implement `scanWirelessDevices`, `addManualWirelessDevice`, `setDeviceAutoRefresh`. Must work when the iPad joins this phone's hotspot.
- `refreshAll()`: re-sign + reinstall active apps expiring within N days, for devices with auto-refresh on and reachable; fill `renewalHistory`.
- Background: WorkManager periodic worker + foreground service (correct type for Android 14+); handle POST_NOTIFICATIONS. `WirelessViewModel` keeps frequency/days/wifiOnly/notify in memory only: add a new `RefreshSettingsStore` interface (injected from the Application) and the minimum ViewModel change to persist it, without touching `SideloadCore`.

### M6 – Hardening
Italian error mapping, cancellation, retry with backoff (never against Apple login), log level respected, Keystore encryption of pairing records, README with build steps, `./gradlew testDebugUnitTest` green.

## DELIVERY (end of each gated milestone, and at the very end)

1. `./gradlew testDebugUnitTest assembleDebug`.
2. `adb connect 192.168.188.65:<PORT>`. Wireless-debugging ports change: if the connect fails, ask the user for the current port (and pairing code if needed). Do not guess beyond 5555. Then `adb devices`.
3. `adb install -r app/build/outputs/apk/debug/app-debug.apk`, launch with `adb shell am start -n <applicationId>/com.example.MainActivity`, then `adb logcat -d` and check for "FATAL EXCEPTION" or native crashes.
4. Final report in Italian: (a) table feature | VERIFIED / COMPILES-ONLY / STUB | how verified; (b) "Pronta all'uso?": YES only if the M1–M4 acceptance steps passed on real hardware, otherwise NO with the exact blockers; (c) step-by-step checklist of what the user must test, with the expected result of each step; (d) known limitations; (e) last commit hash and how to roll back.
5. Then STOP and wait for the user's explicit confirmation before the next milestone.
