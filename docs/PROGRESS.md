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
| `idevice` 0.1.68 (MIT, updated 2026-09) | CHOSEN (locked) | Source review done (see M1 research): `Idevice::new(Box<dyn ReadWrite>, label)` accepts our custom mux stream; `LockdownClient`/`PairingFile`/`AmfiClient` APIs verified; features `ring`+`pair`+`amfi` cross-compile for aarch64-linux-android (VERIFIED via cargo-ndk build). |
| `isideload` 0.5.2 (MIT, updated 2026-10) | Candidate for M2–M4 | Apple ID auth (GrandSlam/SRP), anisette v3 remote provider (default URL `https://ani.iloader.app`), dev cert / App ID / provisioning profile management, signing, install. Used by CrossCode/iloader. Must verify Android buildability (reqwest/websocket deps) and license fit. |
| `rusb` / libusb on Android | REJECTED | 0.9.4 exposes no fd-wrapping (`open_device_with_fd`/`wrap_sys_device` absent — grep-verified). Transport = raw `USBDEVFS_BULK` ioctls on the fd from `UsbDeviceConnection.getFileDescriptor()`, no libusb dependency. |

### M1 research (USB mux + pairing) — findings, all source-verified

**usbmux wire protocol** (read from usbmuxd C source at `/tmp/opencode/usbmuxd`, cross-checked
against an independent raw implementation, `@limrun/ui` `usbmux.ts`, WebUSB):

- Interface: Apple VID `0x5ac`, PIDs `0x1290..0x12bf` (+`0x8600` T2, +`0x1901..0x1905` restore);
  mux interface = class `0xFF` / subclass `0xFE` / protocol `2`; two bulk endpoints (IN/OUT).
- **v1 framing** (always used for the VERSION exchange): 8-byte header — `protocol u32 BE`,
  `length u32 BE` (includes header). Protocols: `0`=VERSION, `1`=CONTROL, `2`=SETUP, `6`=TCP.
- **v2 framing**: 16-byte header — protocol, length, `magic 0xfeedface`, `tx_seq u16 BE`,
  `rx_seq u16 BE`. All integers big-endian.
- Handshake: host sends VERSION `{major=2, minor=0, padding=0}` (three `u32 BE`) in **v1 framing**
  (20 bytes total). Device answers in v1 framing too (framing version is only agreed here).
  If device major ≥ 2 → host sends SETUP: protocol `2`, v2 framing, payload = single byte `0x07`;
  that packet carries `tx_seq=0`, `rx_seq=0xFFFF`; device does not reply.
- After SETUP, host→device packets use `tx_seq` = own packet counter (1,2,3,…) and `rx_seq` =
  last `rx_seq` seen from the device (init `0xFFFF`, updated on every received packet).
  These are NOT connection ids.
- **Connection identity = TCP header sport/dport.** 20-byte BSD `tcphdr`: sport, dport (u16 BE),
  seq, ack (u32 BE), byte12 = `0x50` (data offset 5), byte13 = flags, win (u16 BE, **scaled ×256**),
  checksum/urgent = 0. Flags: SYN `0x02`, RST `0x04`, ACK `0x10`.
- Connect flow: host allocates sport (ephemeral; usbmuxd starts at 1, limrun at 49152 — either ok),
  sends SYN(seq=0, ack=0, win=512 ⇒ 128 KiB window). Device replies SYN|ACK → host does
  `seq+=1; ack=device_seq+1`, sends bare ACK → connected. RST during connect = refused
  (lockdown errors surface later as lockdown-level errors). Unknown-connection packets get an
  anonymous RST from the device side.
- Data: device prompt-ACKs are expected from us; correct semantics = immediate cumulative ACK
  (`ack = seq + payload_len`), as done by limrun (usbmuxd itself ties acks to client consumption —
  event-loop artifact, not required by the device). Window flow-control on send:
  `sendable = rx_win − (tx_seq − rx_ack)`; for M1 lockdown traffic (few KiB) a fixed 512 window
  (128 KiB) with no send-side throttling is sufficient (limrun does exactly this).
- Fragmentation: a packet may arrive split at `USB_MRU = 16384`; reassemble until `length` reached.
  Our OUT transfers use `USB_MTU = 3×16384 = 49152` max; **ZLP required after any OUT transfer
  whose length % endpoint `wMaxPacketSize` == 0** (usbmuxd `usb.c` does the same).
- Transport on Android: raw `USBDEVFS` ioctls on the fd from `UsbDeviceConnection.getFileDescriptor()`
  (verified in NDK r30 sysroot `linux/usbdevice_fs.h`): `USBDEVFS_BULK` `_IOWR('U',2)` with
  `{ep u32, len u32, timeout s32, data ptr}` = simplest sync path; `USBDEVFS_CONTROL` `_IOWR('U',0)`
  as fallback. Interface claimed Java-side (`claimInterface`); kernel claim state is shared through
  the same usbdevfs file, so ioctl transfers work on the duped fd. If a bulk ioctl fails with a
  permission/claim error, issue `USBDEVFS_CLAIMINTERFACE` `_IOR('U',15)` (ignore `-EBUSY`).

**idevice 0.1.68 API surface** (read from crate source in cargo registry):

- `Idevice::new(socket: Box<dyn ReadWrite>, label)`; `ReadWrite = tokio::io::AsyncRead + AsyncWrite
  + Unpin + Send + Sync + Debug` (blanket impl). `Idevice` is concrete (socket boxed inside).
- `LockdownClient::new(idevice)`, `LOCKDOWND_PORT = 62078`; `get_value(key, domain)`,
  `set_value`, `start_session(&PairingFile)` (rustls TLS, uses pair-record root certs + host cert),
  `start_service(name) -> (port, ssl)` (no SSL over USB), `pair(host_id, system_buid, host_name)`.
- `pair()` internally loops with 1 s sleep while `IdeviceError::PairingDialogResponsePending`
  (code 30) → wrap in a 60 s timeout for the Trust-tap flow. `UserDeniedPairing` = 31.
  Returns full `PairingFile` incl. `HostPrivateKey` + `EscrowBag`.
- `PairingFile::serialize()` → plist XML bytes; `read_from_file`/`from_bytes`/`from_value` to load.
  Fields include device/host certs, root certs, `system_buid`, `host_id`, `escrow_bag`,
  `wifi_mac_address`, `udid`. → pairing persistence per UDID in filesDir = serialize/deserialize.
- `AmfiClient::new(idevice)`; service `com.apple.amfi.lockdown`; actions: `0` = reveal developer
  mode option in Settings (iOS 18+), `1` = enable (reboot), `2` = accept dialogue, `3` = status →
  bool, `4` = trust app signer (M4). Service connection: StartService on lockdown (session first),
  then a fresh mux connection to the returned port, plaintext plist (no TLS over USB).
- Cargo features: `default = ["aws-lc"]` → must use `default-features = false` + `["ring", "pair",
  "amfi"]` (later `installation_proxy`, `afc`). `rustls`/`tokio-rustls` with ring backend.

**Lockdown values** (keys verified against pymobiledevice3 + libimobiledevice ecosystem):

- Device info: `DeviceName`, `ProductType`, `ProductVersion`, `UniqueDeviceID`, `SerialNumber`,
  `UniqueChipID` (ECID; not on all devices), `WiFiMACAddress`.
- Storage: domain `com.apple.disk_usage` → `TotalDiskCapacity`, `TotalDataCapacity`,
  `TotalDataAvailable`, `AmountDataAvailable` (bytes). idevice has no storage API → use get_value.
- Wi-Fi sync: domain `com.apple.mobile.wireless_lockdown`, key `EnableWifiConnections` (bool),
  via SetValue/GetValue — verified in pymobiledevice3 `lockdown.py`
  (`set_enable_wifi_connections`). (`EnableWifiDebugging` is a different thing — Wi-Fi *debugging*.)
- Developer mode: prefer amfi action 3 over the `DeveloperModeStatus` lockdown key (unverified).
- Wi-Fi discovery (M5 context): `_apple-mobdev2._tcp` Bonjour; authTag = HMAC-SHA256(HKDF-SHA512
  (HostID), identifier) — pair record holds everything needed.

**UniFFI** (book + crates.io, current as of 2026-12):

- Version `0.33.0` (backend crates versioned together). Kotlin backend uses **JNA** (`jna` AAR
  ≥ 5.12.0 — works on Android arm64; book documents the Android Gradle integration explicitly).
  The new `uniffi-bindgen-kotlin-jni` backend is experimental → not used.
- Flow: UDL file + `uniffi_build::generate_scaffolding!` (build.rs) for the cdylib; Kotlin bindings
  via `uniffi-bindgen generate sidekick.udl --language kotlin`. To avoid a global `cargo install`,
  vendor a tiny workspace tool crate wrapping `uniffi_bindgen`.
- Errors: UniFFI throws foreign exceptions for `Err`; M1 API kept **synchronous** (Kotlin calls on
  `Dispatchers.IO`), blocking USB I/O inside Rust via `tokio::task::spawn_blocking`.
- `jvm` interop note (book): if Rust spawns threads calling back into Kotlin, attach via JNI
  `AttachCurrentThread`. M1 has no Rust→Kotlin callbacks → not needed yet.

**Decisions:**

- `rusb` rejected for transport: 0.9.4 has no fd-wrapping (`open_device_with_fd`/`wrap_sys_device`
  absent — grep-verified). Raw `USBDEVFS` ioctls instead (NDK sysroot headers verified).
- Mux implemented in a dedicated Rust crate `sidekick-usbmux` (no Android deps → host-side unit
  tests with framing fixtures); `sidekick-core` (cdylib) composes it with `idevice` + UniFFI.
- `getFileDescriptor()` is `@hide` → Kotlin uses reflection (standard approach; method present in
  AOSP since API 12 era). Public alternative `UsbDeviceConnection.bulkTransfer` exists but would
  push I/O into Kotlin; fd + ioctls keeps the mux layer in Rust as required.
- Model friendly names: small static ProductType→name table, fallback = raw ProductType (real value).

### Rust workspace + Gradle build wiring (M1 step 2)

Rust workspace at `rust/` with three members:

- `sidekick-usbmux` — userspace usbmux multiplexer (no Android deps; host-side unit tests).
  Stub only for now; the mux implementation + framing tests land next.
- `sidekick-core` — cdylib+rlib, UniFFI 0.33, `idevice` 0.1.68 pinned
  (`default-features = false`, features `ring`/`pair`/`amfi`), composes usbmux + lockdown.
  Smoke-test UDL exposes `core_version()` to prove the FFI pipeline.
- `sidekick-bindgen` — vendored `uniffi-bindgen` wrapper (calls `uniffi_bindgen::bindings::generate`
  with `TargetLanguage::Kotlin`), so no global `cargo install` is needed. Config from
  `sidekick-core/uniffi.toml` (`package_name = com.example.core.real.uniffi`, `cdylib_name = sidekick_core`).

Gradle (`app/build.gradle.kts`), all before `preBuild` so plain `assembleDebug` suffices:

- `generateUniffiBindings` (Exec) → `cargo run -p sidekick-bindgen` writes Kotlin bindings to
  `build/generated/uniffi/kotlin`, registered as a generated Kotlin source via
  `androidComponents.onVariants { variant.sources.kotlin.addGeneratedSourceDirectory(...) }`
  (AGP 9 built-in Kotlin: only the `kotlin` source set / variant API is supported).
- `buildRust` (Exec) → `cargo ndk -t arm64-v8a -P 24 build --release -p sidekick-core`, output
  `libsidekick_core.so` → `app/src/main/jniLibs/arm64-v8a`. NDK home resolved from
  `local.properties` (`sdk.dir/ndk/<highest>`), exported as `ANDROID_NDK_HOME`.
- `buildConfigField USE_FAKE_CORE` (default `false`, override `-PuseFake=true`) selects the core impl.
- JNA dependency `net.java.dev.jna:jna:5.19.1@aar` (UniFFI Kotlin backend runtime; ≥5.12 required).

**VERIFIED** — `./gradlew assembleDebug` BUILD SUCCESSFUL (2026-12-06). APK contains
`lib/arm64-v8a/libsidekick_core.so` (549 KB, only `libdl`/`libc` NEEDED) and `libjnidispatch.so`
(JNA). Generated `sidekick.kt` exposes `coreVersion()`. Cross-compile of `ring`/`idevice`/`uniffi`
for aarch64-linux-android succeeds. `Cargo.lock` committed for reproducibility.

## Open issues

- `getFileDescriptor()` reflection must be validated on the real device during M1 delivery.
- `git push` to origin still blocked (no credentials/gh CLI) — commits remain local.
