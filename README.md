# SideKick

Sideloading app for iOS devices: an Android (Kotlin/Compose) front end over a
Rust core that talks to the device directly (USB or Wi-Fi lockdown) and to
Apple's developer services for code signing. Built milestone by milestone per
`docs/SPEC.md`.

## Download

Prebuilt debug APK (unsigned by release, installed with your own debug key):
see the [Releases page](https://github.com/GoldenMelky/SideKick/releases) —
`app-debug.apk` plus screenshots. Or build from source below.

## Stack

- **Android**: Kotlin, Jetpack Compose, WorkManager, Android Keystore
  (AES-256-GCM for the session vault and pairing records). minSdk 24,
  compile/target SDK 36.
- **Rust core** (`rust/sidekick-core`): userspace usbmux
  (`rust/sidekick-usbmux`), the `idevice` crate (lockdown + TCP transport),
  a vendored signing/install engine (`rust/vendor/isideload`), exposed to
  Kotlin through UniFFI 0.33 (`.udl` contract). Cross-compiled for
  `aarch64-linux-android` by the Gradle `:app:buildRust` task.

## Prerequisites

- JDK 17+ (the project was developed on 21/27), Android SDK with NDK and
  CMake as configured by `app/build.gradle.kts`.
- Rust stable with the `aarch64-linux-android` target:
  `rustup target add aarch64-linux-android`.
- A physical Android device with USB debugging (or wireless adb) for real
  device testing; an iOS device paired over USB at least once.

## Build

```sh
./gradlew assembleDebug            # debug APK (builds the Rust lib too)
./gradlew testDebugUnitTest        # Kotlin unit tests (Fake core)
./gradlew test                     # everything
```

The APK lands in `app/build/outputs/apk/debug/app-debug.apk`.

Rust-side checks (host):

```sh
cd rust
cargo test -p sidekick-core --lib  # unit tests (no device hardware needed)
cargo clippy -p sidekick-core --all-targets
```

## Running against the real core vs the fake

The app picks its `SideloadCore` implementation in `SideKickApplication`:
the real Rust core by default, or `FakeSideloadCore` when built with
`-PuseFake=true` (used for UI-only development and unit tests).

## Layout

- `app/src/main/java/com/example/core/` — `SideloadCore` contract (stable),
  `real/RealSideloadCore.kt` (FFI orchestration, persistence, wireless),
  `real/VaultStore.kt` + `real/SessionVault.kt` (Keystore crypto),
  `real/PairingCryptoStore.kt` (encrypted pairing records),
  `background/` (WorkManager refresh: settings store, scheduler, worker,
  foreground service, runner).
- `rust/sidekick-core/src/` — `lib.rs` (FFI entry + logcat logger),
  `sidekick.udl` (FFI contract), `device.rs` (USB/TCP device handle,
  pairing lifecycle), `pairing.rs` (encrypted record persistence),
  `apple_auth/` (login, 2FA, session), `ipa.rs` (IPA parse/edit),
  `install.rs` (sign + install pipeline), `vault.rs`, `errors.rs`.
- `rust/sidekick-usbmux/` — userspace usbmux implementation.
- `rust/vendor/isideload/` — vendored signing/install engine (patched).
- `docs/SPEC.md` — milestone spec; `docs/STATUS.md` — current state and
  open issues.

## Security notes

- Credentials, session blobs, private keys and pairing records are encrypted
  at rest with Android Keystore AES-256-GCM (app-private storage); nothing
  secret is ever logged.
- No automatic retries are issued against Apple endpoints (only against LAN
  devices, with bounded backoff).
- Wi-Fi ("wireless") devices must have been paired over USB at least once;
  the pairing record is then reused over TCP lockdown (port 62078).

## Known limitations

See `docs/STATUS.md` → "Open issues / limitations". Highlights: 2FA accepts
only the numeric code string; the weekly app-id quota counter is
best-effort client-side state; `renewBeforeDays` is persisted but the core
re-signs every active app because no live expiry countdown exists.
