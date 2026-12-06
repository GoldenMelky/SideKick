# SideKick Core — Progress Log

Legend: **VERIFIED** = ran and observed. **COMPILES-ONLY** = builds but not run. **STUB** = returns `Result.failure("Non ancora implementato")`.

## Build prerequisites (environment)

- **JDK 21 required — NOT JDK 27.** AGP 9.1.1 `JdkImageTransform` fails with JDK 27's
  `jlink` ("cannot find the build signature in the java.base … likely from an earlier build")
  because Android's `core-for-system-modules.jar` predates jlink's build-signature check.
  Fix is machine-local: `~/.gradle/gradle.properties` → `org.gradle.java.home=/usr/lib/jvm/java-21-openjdk`.
- Android SDK: platform `android-36.1`, build-tools `36.1.0`, NDK `r30` (`~/Android/Sdk`),
  `local.properties` (gitignored, machine-local).
- Rust: rustup with target `aarch64-linux-android`; `cargo-ndk` 4.1.2.
- `debug.keystore`: generated locally (`keytool`, alias `androiddebugkey`, store/key pass `android`),
  gitignored, never committed. `signingConfigs` in `app/build.gradle.kts` untouched.

## Milestones

### M0 — Baseline

- [x] `./gradlew assembleDebug` passes on `feat/real-core` (base `d7c94bb`).
      **VERIFIED** — ran, `BUILD SUCCESSFUL in 35s` (2026-12-06, JDK 21).

### Crate evaluation (reuse-before-write survey)

| Crate | Verdict | Notes |
|---|---|---|
| `idevice` 0.1.68 (MIT, updated 2026-09) | Candidate — source review pending | Pure Rust iOS service library (lockdown, pair, afc, installation_proxy, amfi, house_arrest, …) behind feature flags; has a provider abstraction; TLS backends: aws-lc (default), ring, openssl. Must verify: provider trait pluggability for a custom usbmux transport, Android/aarch64 buildability, TLS backend choice (no openssl per project rules). |
| `isideload` 0.5.2 (MIT, updated 2026-10) | Candidate for M2–M4 | Apple ID auth (GrandSlam/SRP), anisette v3 remote provider (default URL `https://ani.iloader.app`), dev cert / App ID / provisioning profile management, signing, install. Used by CrossCode/iloader. Must verify Android buildability (reqwest/websocket deps) and license fit. |
| `rusb` / libusb on Android | Pending decision | Project rules suggest `open_device_with_fd`; must verify rusb exposes fd wrapping on Android. Fallback (documented in M1 plan): raw `USBDEVFS_*` ioctls on the fd from `UsbDeviceConnection.getFileDescriptor()` — no libusb dependency. |

## Open issues

- (none yet)
