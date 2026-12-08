> **FROZEN ARCHIVE — do not read in full.** Current state lives in `docs/STATUS.md`. Source comments reference this file by name; use `grep -n` for a specific keyword only.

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
- `getFileDescriptor()`: historically `@hide`, but **public in the current SDK stubs** —
  `android-36/android.jar` declares `public int getFileDescriptor()` and `api-versions.xml` has no
  `since` attribute (i.e. present since API 1). Kotlin calls `connection.fileDescriptor` directly,
  **no reflection needed** (verified 2026-12-07 via javap + api-versions.xml). Runtime behaviour on
  the real device still to be confirmed during M1 delivery.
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

### M1 implementation — sidekick-core Rust (commit `a787f88`)

**UDL mode with hand-written types (official `arithmetic` pattern).** UniFFI 0.33 scaffolding
discards the placeholder types `include_scaffolding!` expects when the types are hand-written at
the crate root — proven in a scratch crate (`/tmp/opencode/udlfull`: flat error enum + dictionary +
interface + `Arc` return all compile) before touching the real crate. Gradle `--udl` wiring,
`build.rs` and `sidekick-bindgen` stay untouched. The scaffolding placeholders are discarded by
design, not a bug; a 0.32.2 downgrade does not help.

What landed:

- `errors.rs` — flat `SidekickError` (unit variants only: `UsbError, LockdownError, NotPaired,
  TrustPending, TrustDenied, PasswordProtected, Timeout, Unsupported, Internal`). Rust classifies,
  Kotlin owns the Italian user-facing strings; diagnostics go to logcat only, so secrets can never
  leak through error payloads. Hand-written enum needs `#[derive(Debug)]` + `Display` +
  `std::error::Error`; types re-exported at the crate root where `include_scaffolding!` runs.
- `device.rs` — `DeviceInfo` (11 fields) + concrete `DeviceHandle` (returned as `Arc` from
  `open_device`). Threading: one current-thread tokio runtime per device, every FFI method locks a
  mutex then `block_on`s — single driver of the runtime at any time. `open_device` = mux handshake
  + lockdown connect + UDID read (served pre-trust) + best-effort session restore from a stored
  record (stale records are dropped so the next run re-pairs cleanly). `pair()` = 60 s Trust window,
  record persisted atomically 0600, trusted session started, Wi-Fi sync enabled best-effort; on
  timeout the half-finished lockdown connection is replaced with a fresh untrusted one.
  `get_device_info()` degrades honestly when untrusted (identity/storage → sentinels), AMFI
  developer-mode works without pairing.
- `pairing.rs` — per-UDID records `<udid>.plist` in `filesDir/pairing`, atomic writes (tmp +
  rename), 0600. Round-trip semantics understood from `idevice` source: it stores `host_private_key`
  verbatim while `serialize()` PEM-wraps raw keys and the TLS path (`sni.rs`) requires PEM — real
  `pair()` records carry PEM keys, so pair→save→load→session is symmetric (test covers it).
- `model_names.rs` — ProductType→friendly-name table with raw-identifier fallback.
- `uniffi.toml` — `java_8_compatible = true` (0.33 key): minSdk 24 forces the JNA object cleaner
  instead of Java 9+ `Cleaner`.
- Bionic quirk fixed in `sidekick-usbmux` (commit `cee78f3`): `libc::Ioctl` is `c_int` on Android,
  `c_ulong` on glibc — always use the alias, never hardcode.

**VERIFIED** — `cargo test --workspace` 17/17 green; `cargo clippy --workspace --all-targets`
0 warnings; cargo-ndk arm64-v8a release build produces `libsidekick_core.so` = ELF 64-bit ARM
aarch64 for Android 24 (NDK r30), ring-only crypto confirmed (0 aws-lc symbols; the single
"aws-lc" string in the binary is a static rustls error message).

**Fix `6be5e4b`** — UDL method `close` renamed to `shutdown`: uniffi 0.33 always makes generated
interfaces `AutoCloseable` and emits its own `close()` (object destruction); two `close()`
overrides → `CONFLICTING_OVERLOADS` in the Kotlin compiler. Safe because `MuxDevice::Drop` joins
the read thread, so the GC path (free → Drop) stays sound if the explicit call is missed.

### M1 implementation — Kotlin side (commit `e686c2e`)

- `UsbBridge` — interface/endpoint discovery (class 0xFF / subclass 0xFE / protocol 2, bulk IN/OUT),
  `claimInterface`, fd via `connection.fileDescriptor` (public, see decisions above). `Session`
  keeps the `UsbDeviceConnection` alive; the caller must close it **after** the Rust handle is shut
  down (closing the connection invalidates the fd).
- `RealSideloadCore` — M1 slice of the frozen contract: `devices` flow, startup enumeration,
  ATTACH/DETACH/PERMISSION broadcasts (`RECEIVER_NOT_EXPORTED` on API 33+; all three are protected
  system broadcasts), USB permission dialog on attach, `pair()`, honest `DeviceInfo`→`Device`
  mapping (`N/D` sentinels; `batteryPercent = -1`; `Device.id = udid`, provisional `usb-<id>`
  before the UDID is known), `revealDeveloperMode`, `disconnectDevice` (session close, pairing
  record kept, next attach restores), `resetPairingFiles`. Every other contract method is an
  explicit STUB failing with `"Non ancora implementato"`; `install`/`refreshAll` emit a single
  honest ERROR/FAILED event so the UI never waits forever. All FFI calls on `Dispatchers.IO`;
  `SidekickException` variants map to Italian messages in one place. Note: `UsbManager` exposes no
  constant for the permission broadcast — the action string is defined locally in `UsbBridge`.
- `SideKickApplication` — `RealSideloadCore` by default, `FakeSideloadCore` with `-PuseFake=true`.

**COMPILES-ONLY** — `compileDebugKotlin` clean (0 warnings); on-device behaviour pending M1
delivery (real iPad on OTG).

### M1 delivery (2026-12-07)

- `./gradlew testDebugUnitTest assembleDebug` — **VERIFIED** BUILD SUCCESSFUL, unit tests pass.
- Installed on the Wi-Fi device (`192.168.188.65:5555`), launched: **VERIFIED** — process alive,
  0 `FATAL EXCEPTION` in logcat.
- Native core loaded on the real device: logcat `SideKickCore: sidekick-core versione: 0.1.0` —
  **VERIFIED** JNA + UniFFI + `libsidekick_core.so` pipeline end-to-end on arm64 Android.
- Hardware acceptance (iPad on OTG: real name/model/iOS/UDID/storage, Trust pairing, pairing
  survival across app restart) **not observable at delivery time** — `dumpsys usb` showed
  `kernel_state=DISCONNECTED`, no iPad attached. Left to the user; checklist in the report.
- `git push -u origin feat/real-core` still blocked (no credentials); all commits on
  `feat/real-core` remain local (11 ahead of `origin/main` at delivery time).

### M1 on-device debugging round 1 (2026-12-07, user testing with real iPad on OTG)

First on-device run with the iPad attached (phone over Wi-Fi adb): the app loads the native core
(`sidekick-core versione: 0.1.0`) but `openDevice` fails with
`SidekickException$LockdownException` (Rust log: `lockdown/idevice error: device socket io failed`
= `idevice::IdeviceError::Socket(io::Error)`, whose payload hides in `source()`). USB open/claim/fd
succeed: `aperto /dev/bus/usb/001/002: fd=121 config=3 epIn=133 epOut=4 maxPkt=512`.
One crash found and fixed: `IllegalArgumentException: current must not be NaN` in
`LinearProgressIndicator` — the real core honestly reports `totalStorageGb = 0` pre-pairing and the
UI computed `0/0`.

**Fix `b09718f`** — `fix: switch USB configuration before claiming the usbmux interface`.
The iPad attaches in PTP configuration (id=1) which has **no** usbmux interface; usbmux
(0xFF/0xFE/2) only exists in config id=3 ("PTP + Apple Mobile Device"). `UsbBridge.open` now scans
all configurations, calls `setConfiguration` (public since API 21; `false` tolerated = already
active), re-fetches the device for fresh descriptors, then claims. Verified in logcat (fd/config/
endpoints line above).

**Fix `b0ffbfc`** — `fix: guard storage ratio against 0/0 NaN crash on unpaired devices`.
One-line guard in `DispositivoScreen.kt` (documented bugfix exception to the no-UI-changes rule).

User-reported bugs still open after these two fixes (both traced to the same root cause — the
`LockdownError` above — because `openAndTrack` removes the entry when Rust refuses, and the
placeholder entry has `handle == null`):

1. **Permission persistence**: with the dialog answered "Sempre", the iPad shows on first grant but
   never reappears after app restart / USB reconnect; only re-appears after revoking the permission
   in system settings (dialog comes back → placeholder path). Expected: with `hasPermission == true`
   at startup, `openAndTrack` should succeed and the device should list with real info.
2. **"Associa dispositivo" says "Concedi il permesso USB…"**: that is the `entry.handle == null`
   path (placeholder entry), i.e. the open failed — same root cause. Nothing appears on the iPad
   (unlocked) because the pairing request never reaches lockdown.

**Commit `233a057`** — `feat: wire-level diagnostics for mux handshake, TCP state and lockdown
errors`. observability only, no behaviour change: mux handshake steps (endpoints, VERSION
major/minor, negotiated framing), per-packet RX trace (TCP flags/seq/ack/win/payload-len, CONTROL
length, unknown-protocol hex dump), SYN-ACK/RST/teardown state transitions, read-loop errors with
a hex dump of the buffered bytes (`StreamParser::peek`/`buffered`), `map_idevice_error` /
`map_io_error` now walk the full `source()` chain (this is what hid the real io::Error), and
`connect_lockdown` logs each step. Host tests 17/17, clippy 0.

**Commit `67597ba`** — `fix: match usbmuxd wire behaviour exactly`. Line-by-line comparison of
`sidekick-usbmux` against usbmuxd `src/device.c` + `src/usb.h` (the reference implementation that
works against real devices) found three divergences, all fixed:

- **Data packets were sent with `PSH|ACK`; usbmuxd sends plain `TH_ACK` and never PSH**
  (`device_client_process`). The device side is strict about flags — usbmuxd itself tears a
  connection down on any non-`TH_ACK` packet while connected (`device_tcp_input`). Prime suspect
  for the failure right after the TCP handshake: SYN/SYN-ACK/final-ACK all succeed, the first
  lockdown data packet is rejected → RST/teardown → `Socket(io::Error)` → `LockdownException`.
- `MuxConnection::poll_shutdown` sent `FIN|ACK`; usbmuxd `connection_teardown` only ever sends RST.
- mux `rx_seq` echo now covers Unknown-protocol packets too (usbmuxd refreshes `dev->rx_seq` from
  *every* v2 packet before the protocol dispatch).

Constants re-verified against `usb.h`: `USB_MRU = 16384`, `USB_MTU = 3 × 16384`, packet size 512,
VID `0x5ac`, interface 0xFF/0xFE/2 — all already matching. Also confirmed: the SETUP packet carries
the 1-byte `0x07` payload (usbmuxd `device_version_input`), and our stream parser deliberately does
not validate the v2 magic on ingress (host→device `0xFEEDFACE`, device→host may differ).

APK rebuilt (12:35) with both commits; installation + logcat capture pending — the test phone was
offline at build time.

### Verification round 2 (2026-12-07, offline analysis — no code change)

Two remaining hypotheses were chased down against primary sources; both are now settled.

**1. `USBDEVFS_BULK` timeout errno — read-loop suspicion RULED OUT.** The read thread treats any
`read_in` error other than `ErrorKind::TimedOut` as fatal (device gone → `shutdown()` → EOF on
every connection → `Socket(io::Error)` → `LockdownException`), so if the kernel returned anything
other than `ETIMEDOUT` on a 250 ms idle timeout (e.g. `EAGAIN`), the first idle gap would kill the
session — exactly the observed symptom. Verified in the actual kernel sources:

- mainline `drivers/usb/core/devio.c`: `proc_bulk` → `do_proc_bulk` → `usbfs_start_wait_urb`
  returns `-ETIMEDOUT` when `wait_for_completion_killable_timeout` expires and the URB was killed
  (`status == -ENOENT`); `-EINTR` only on signal.
- Android `android13-5.15`: same `usbfs_start_wait_urb` → `-ETIMEDOUT`.
- Android `android12-5.10`: `do_proc_bulk` delegates to `usb_bulk_msg` → `message.c`
  `usb_start_wait_urb` → `-ETIMEDOUT` on timeout (and clamps non-killable timeouts to
  `USB_MAX_SYNCHRONOUS_TIMEOUT`, so 250 ms is honoured).

Rust maps `ETIMEDOUT` → `ErrorKind::TimedOut` → `continue`. The read loop is correct as written.

**2. Full usbmuxd `device.c` cross-check — implementation now faithful.** Line-by-line against
master `src/device.c` (`send_tcp`, `send_tcp_ack`, `send_anon_rst`, `connection_teardown`,
`device_tcp_input`, `device_client_process`):

| Aspect | usbmuxd | us | Status |
|---|---|---|---|
| SYN | `tx_seq=0, tx_ack=0, win=131072` | same (`OUR_TCP_WINDOW=131072`) | ✓ |
| SYN-ACK handling | `tx_seq++; tx_ack++`; final `TH_ACK` | same (ISN-generalised: `tx_ack = ISN+1`) | ✓ |
| Data to device | `send_tcp(conn, TH_ACK, ...)` then `tx_seq += size` | `TH_ACK` only (fixed `67597ba`), `fetch_add` before send | ✓ |
| Data from device | buffer + immediate `send_tcp_ack` | `push_inbound` + cumulative ACK (`seq+len`) | ✓ |
| ACK numbers | usbmuxd's immediate ACKs actually carry a *stale* `tx_ack` (incremented only later, at client delivery) — proof the device does not validate ack numbers | ours are strictly more correct (`seq+len`) | ✓ |
| Connected-state flags | device-side strictness mirrored: usbmuxd tears down on any non-`TH_ACK` | we send `TH_ACK` only | ✓ (fix `67597ba`) |
| Teardown on wire | RST only, never FIN | RST only (fixed `67597ba`) | ✓ |
| Unknown-sport packet | anon RST: `seq=0, ack=th_seq, win=0` | same | ✓ |
| mux `rx_seq` echo | every v2 packet | every v2 packet (fixed `67597ba`) | ✓ |
| tcphdr byte 12 | `th_off = sizeof/4 = 5` → wire `0x50` (doff high nibble, glibc/kernel layout) | `TCP_DATA_OFFSET_BYTE = 0x50` | ✓ |

**3. Bug 1/2 root-cause chain CONFIRMED in Kotlin.** `openAndTrack` removes the entry whenever
`openDevice` throws (and `UsbBridge.open` failure), so with the `LockdownError` the device
vanishes from the UI after every attempt: startup enumeration (`hasPermission == true` →
`openAndTrack` → fail → removed → empty list = bug 1), and the only entries left with
`handle == null` are `trackPlaceholder` ones, whose "Associa dispositivo" prints the
"Concedi il permesso USB…" message (bug 2). The Kotlin logic is internally consistent; both
bugs should disappear once `openDevice` succeeds. No Kotlin change made — fix the root cause
first, re-test, and only then decide whether a failed open deserves a visible error entry.

**4. M1 gate re-checked**: `pair_flow` uses `tokio::time::timeout(PAIR_TIMEOUT = 60 s, ...)`
around `client.pair(...)`, persists the record atomically (0600) before `start_session`, enables
Wi-Fi sync best-effort, and on timeout replaces the half-used lockdown connection with a fresh
untrusted one (returns `TrustPending`). Matches the gate spec. *(Superseded by the canonical
exchange below: the timeout path no longer needs a reconnect.)*

### Pairing root cause + canonical exchange fix (2026-12-07, commits `96e14c0` `7a351d1` `d3fa597`)

**On-device capture** (`/tmp/opencode/sidekick-pair-20261207.log`, 115 lines, run after the
`67597ba` wire-fidelity fix): lockdown works end-to-end — mux handshake, GetValue
`UniqueDeviceID`/`DevicePublicKey`/`WiFiAddress` all succeed. The pairing attempt reached the
device:

- attempt 1 (iPad **locked**): `PasswordProtected` in 0.4 s — correct behavior, pairing needs an
  unlocked device.
- attempt 2 (unlocked): 4 identical `Pair` sends (8194 B each, ~1.01 s apart, **same** dport
  connection, no reopen) → `PairingDialogResponsePending` (296 B) ×3, then `InvalidPairRecord`
  (285 B). The record was never persisted.

**Root cause 1 — broken certificate chain (in the `idevice` crate).** Source reading of
`idevice-0.1.68/src/ca.rs` (`generate_certificates`): BOTH certificates are built with
`Profile::Root` and `host_cert = dump_cert(&ca_cert)` — i.e. **RootCertificate ==
HostCertificate (the CA cert itself)**, one RSA key only. The device validates the host
certificate as a leaf signed by the root key → chain validation fails → `InvalidPairRecord`.
Extra keys in the sent record are tolerated by the device (pmcd sends RootPrivateKey +
WiFiMACAddress and works) — only the broken chain is fatal.

**Root cause 2 — `start_session` `Ok(false)` misread as failure.** `LockdownClient::start_session`
returns `Ok(legacy)` where `legacy` = ProductVersion major < 5 (lockdown.rs:243–295, lib.rs:651):
on modern iPadOS a successful TLS session returns `Ok(false)`. Both `pair_flow` and
`restore_session` treated `Ok(false)` as failure and deleted the record — this would have broken
"pairing survives app restart" even after fixing root cause 1.

**Fix — canonical pair exchange, no vendoring.** New module `sidekick-core/src/canonical_pair.rs`
implements the exchange ourselves (the crate's `send_plist`/`read_plist` are private and its poll
loop cannot be driven externally):

- `generate_material`: two separate RSA-2048 keys (root CA + host); root self-signed
  `Profile::Root`; host/device leaves `Profile::Leaf { issuer: empty, enable_key_encipherment }`
  signed by the **root key**; empty DN, serial 1, SHA-256, validity now−60 s..+10 y — mirrors
  `pmcd_ca.py`/libimobiledevice, both proven on real hardware. The builder auto-converts
  GeneralizedTime to UTCTime per RFC 5280.
- `build_pair_request`: canonical record with ONLY public material (three PEM certs, `HostID`,
  `SystemBUID`, `WiFiMACAddress` when known). Private keys are never transmitted (local 0600
  record only); `DevicePublicKey` is omitted (neither proven client sends it). Envelope
  `{Label, Request:"Pair", ProtocolVersion:"2" (string), PairRecord, PairingOptions}`.
- `classify_pair_reply` + `request_pair`: exact error strings from `from_device_error_type`
  (lib.rs:928–940); resend-poll semantics verified against pmcd `_request_pair`: send once →
  block for the reply → resend the SAME request on the SAME connection ONLY while
  `PairingDialogResponsePending` (1 s sleep). Never reopen between retries — reopening breaks
  pairing. No per-read timeout; the whole exchange sits under the 60 s `PAIR_TIMEOUT`.
- Raw plist framing implemented by us: `Value::to_writer_xml` → u32 BE length + payload;
  recv = 4-byte length + `read_exact` + `plist::from_bytes` (auto-detect) with a 1 MiB sanity cap.
- `build_pairing_file`: direct struct construction — certs via `CertificateDer::from_pem_slice`,
  keys as PKCS#8 PEM (**required**: sni.rs parses `host_private_key` with
  `PrivateKeyDer::from_pem_slice`). `serialize()`/`from_bytes()` round trip verified with real
  material (certs: DER → PEM-on-disk → DER; PEM keys pass through verbatim).

`pair_flow` (`d3fa597`) rewired: read `DevicePublicKey` (required) + `WiFiAddress` (best effort)
on the existing conn1 → generate material + uppercase UUIDs (persisted, so StartSession values
match across restarts) → **second** `MuxConnection` for the exchange (concurrent connections are
supported: the mux read thread demultiplexes inbound packets to per-connection queues) → on
success wrap the SAME conn2 in `LockdownClient` → `start_session` (TLS upgrade in place,
`Ok(_legacy)` = success) → replace `State.lockdown` → Wi-Fi sync best-effort. The untrusted
conn1 is never touched, so a timeout/denial leaves it usable — no reconnect needed. Non-successful
terminations call `AsyncWriteExt::shutdown` (best-effort RST, mirroring usbmuxd teardown) instead
of dropping silently. `restore_session` got the same `Ok(_legacy)` fix (`7a351d1`).

**Wire facts confirmed from the capture**: big-endian; `Pair` request 8194 B; Pending response
296 B; `InvalidPairRecord` 285 B; the 4-byte RX segment is the u32 length prefix; mux adds 36 B
per-packet overhead; device ISN = 0.

**Verification status**:

- Host: `cargo test --workspace` 22/22 green (10 sidekick-core incl. 5 new: chain signatures
  verified with RSA-PKCS1v15-SHA256 over the TBS DER — root self-signed, leaves signed by the
  root key; envelope canonicality — no private keys / no DevicePublicKey in the sent record;
  error classification; PairingFile round trip with real material; plist framing; 12
  sidekick-usbmux). `cargo clippy --workspace --all-targets` 0 warnings.
- `./gradlew testDebugUnitTest assembleDebug` — **VERIFIED** BUILD SUCCESSFUL; the APK carries
  the new `libsidekick_core.so` (arm64-v8a, ring-only crypto unchanged).

### On-device pairing round 2026-12-07 18:55 — SUCCESS (commits `96e14c0` `7a351d1` `d3fa597`)

The canonical exchange **works on real hardware**. Live logcat (iPad `00008101-001325461493A01E`,
unlocked, OTG):

- `18:55:50.077` `pairing: waiting for the Trust tap (up to 60s)` — Pair sent on conn2 (sport 3).
- `18:55:50–54` `trust dialog pending, resending in 1s` ×5 — exact pmcd resend cadence (~1.01 s),
  same connection, no reopen (the old code had to reconnect).
- `18:55:55.451` `device accepted the pairing` after the user tapped Trust (316 B reply).
- `18:55:55.457` `pairing record stored` → on disk `files/pairing/<UDID>.plist`, **9729 B, mode
  0600** (`-rw-------`, dir 0700) — verified via `run-as … ls -la`.
- `18:55:55.458–55.585` TLS upgrade **in place** on the same conn2 (cert exchange 1161 B) →
  `pairing complete`.
- `18:55:55.587` `wifi sync enabled after pairing` (best-effort SetValue succeeded).

**`restore_session` VERIFIED on hardware**: `am force-stop` + relaunch (new PID 12873) reopened the
device **`paired=true`** from the stored record — StartSession + TLS handshake (1161 B) on the
fresh connection, then GetValue DeviceName/ProductType/ProductVersion over TLS, `dispositivo
pronto … paired=true`. The `Ok(false)` fix (`7a351d1`) is what makes this path work.

**AMFI bug — two parts, both fixed and VERIFIED on-device (`d497df6` + `8a4bd07`)**:

1. `d497df6`: the AMFI query failed with `SessionInactive` even when paired — the device rejects
   `StartService com.apple.amfi.lockdown` on a plaintext connection (error type mapped at idevice
   lib.rs:937). Fix: run `StartService` on the paired TLS `LockdownClient`.
2. `8a4bd07`: with Developer Mode ON the device answers `EnableServiceSSL: true`, so the AMFI *data*
   connection must be TLS-wrapped too. The old code returned `Unsupported` there — non-functional on
   exactly the devices that have Developer Mode enabled. Fix: `open_amfi` upgrades the AMFI
   connection in place with the pairing record (`Idevice::start_session`, the same mechanism as the
   lockdown session and what the crate's `IdeviceService::connect` does; `legacy=false` since AMFI
   is iOS 16+). No record → `NotPaired` (honest).

On-device (19:26, PID 23914): zero AMFI errors, TLS handshake on AMFI port 52687 (1255 B), device
closes the short-lived connection (RST, normal), developer-mode status read.

**Honest labels (per `docs/SPEC.md`, M1 section):**

- Dev Mode status read: **VERIFIED** — but only with Dev Mode ON (the test iPad had it enabled;
  the status path with Dev Mode OFF was never run).
- AMFI reveal (`revealDeveloperModeOption`): **COMPILES-ONLY** — never run with Dev Mode OFF.
- Wi-Fi sync: **flag set only** — the `EnableWifiConnections` SetValue succeeds, but a real Wi-Fi
  connection is NOT verified (that is M5 scope).

**UI VERIFIED via `uiautomator dump`** — the app shows real, coherent values:

- Name `iPad di Vicari` (DeviceName) · Model `iPad (10th generation) • iPad13,18` (ProductType) ·
  OS `iPadOS 27.0.1` (ProductVersion) · UDID `00008101-001325461493A01E` · Storage
  `30,1 GB usati su 64 GB` (disk_usage) · ECID `0x1325461493a01e` (UniqueChipID) · Serial
  `JYC77Q39HM` · `Modalità Sviluppatore attiva` (AMFI dev-mode = true).
- Honest sentinels for unavailable fields: `Architettura N/D`, `Batteria -1%` (never fabricated).
- `Associato` (paired) after a full app restart → pairing survives restart.

**Verification status (FINAL, post round 3)**:

- On-device pairing: **VERIFIED** (accept + record 0600 + TLS in place; Wi-Fi sync flag set only).
- `restore_session` across app restart: **VERIFIED** (`paired=true`, TLS restored, ×3 runs).
- AMFI fixes (`d497df6` + `8a4bd07`): Dev Mode status read **VERIFIED** (only with Dev Mode ON);
  AMFI reveal **COMPILES-ONLY** (never run with Dev Mode OFF).
- UI real name/model/iOS/UDID/storage/ECID/serial: **VERIFIED** (uiautomator dump above).
- **M1 acceptance: PASSED on real hardware.**

### Post-M1 fixes (2026-12-07, per `docs/SPEC.md`)

- **UI sentinels**: the Dispositivo screen now hides fields the core cannot report
  (architecture `N/D`, battery `-1`, ECID/serial `N/D`, placeholder subtitle parts)
  instead of showing them as data — the allowed minimal UI exception. The real
  core still reports honest sentinels internally; only the rendering changed.
  Status: **COMPILES-ONLY** until re-confirmed on device (expected: the detail
  card shows only ECID + Serial for the test iPad, no Architecture/Battery rows).

### M2 implementation — Apple auth + anisette (2026-12-08)

**Vendored deps (commits `2018a2f` + `232f4fa`, landed before the M2 code):**

- `isideload` 0.5.2 vendored under `rust/vendor/isideload` via `[patch.crates-io]`, with ONE
  functional patch in `auth/grandslam.rs`: the bundled Apple root is added with
  `add_root_certificate` only on non-Android targets. Reason: reqwest 0.13 on Android
  (rustls-platform-verifier) fails the client build with "rustls-platform-verifier could not
  load extra certs" whenever extra roots are present — unpatched, GrandSlam login cannot even
  build its HTTP client on Android. The platform verifier owns the trust store there.
  **Superseded by the post-M2 TLS fix below** (the platform verifier is no longer used).
- `CertificateVerifier.kt` (rustls-platform-verifier) vendored at
  `app/src/main/java/org/rustls/platformverifier/` — the class the Rust JNI bootstrap looks up
  BY NAME through the application context's ClassLoader.
- SideKick uses its OWN file-based `SideloadingStorage` (anisette state in `filesDir/apple`,
  0600; Keystore encryption deferred to M6); isideload's `keyring-storage` feature stays off.

**Rust core — new module `sidekick-core/src/apple_auth/`:**

- UDL: 4 new flat error variants (`AuthError`, `NetworkError`, `NotSignedIn`, `AnisetteError`)
  + `TwoFactorBridge` callback interface + `AppleAccountInfo` dictionary. Grammar constraint
  VERIFIED from weedle2 5.0.0 `namespace.rs`: inside `namespace { }` ONLY `Operation` and
  `Attribute` members are allowed — `dictionary`, `interface`, `callback interface` and `enum`
  must sit at TOP LEVEL (same as M1's `DeviceInfo`/`SidekickError`).
- UniFFI 0.33 UDL-mode mechanics re-confirmed from macro source: scaffolding placeholders are
  discarded (`export_for_udl` keeps no input), the generated FFI wrapper calls the hand-written
  fn BY BARE NAME from the crate root (where `include_scaffolding!` runs), and generated code
  references types unqualified → the hand-written `TwoFactorBridge` trait and all auth fns are
  `pub use`-re-exported at the crate root in `lib.rs`. Callback-interface arg →
  `Box<dyn r#TwoFactorBridge>`; `bytes` → `Vec<u8>`; result conversion adds `.map_err(Into::into)`.
- `tls_bootstrap.rs` (Android-only, JNI export): initializes rustls-platform-verifier
  (caches JavaVM + app context) BEFORE the first TLS handshake — without it the first reqwest
  client build fails ("could not load extra certs" / rpv panic "Expect rustls-platform-verifier
  to be initialized"). Idempotent; Kotlin calls it once at startup (`TlsBootstrap.init`).
  **Superseded by the post-M2 TLS fix below** (module deleted).
- `storage.rs` — `FileStorage`: isideload's `SideloadingStorage` over files (atomic tmp+rename,
  0600) + `clear_state_dir` (best-effort, used by logout).
- `session_blob.rs` — opaque session blob = binary plist `{email, spd}` (`plist::to_writer_binary`
  / `from_bytes`); the blob never leaves Kotlin unencrypted (SessionVault).
- `account_info.rs` — enrichment with REAL values only, never defaults:
  - team selection via `send_dev_request(dev_url("listTeams", Any), None, "teams")` with our own
    serde structs (isideload's `DeveloperTeam` drops `memberships`): prefer a lean Free team,
    else the first; empty teams → `Internal` + log (no silent pick).
  - account type rule (from siboot `minis/src/team.rs`): `Some("Company/Organization")` → Paid;
    `Some("Individual")` + single membership name containing "free" (case-insensitive) → Free;
    `Some("Individual")` + multiple memberships → Paid; anything else → Unknown, SideKick keeps
    `DEVELOPER` and logs the actual team data (binary contract has only FREE/DEVELOPER).
  - certificate expiry = max `expiration_date` among `list_all_development_certs(team, Ios)`;
    no cert → `certificateExpiryDays = 0` + empty date string (honest). Date via
    `plist::Date::to_xml_format()` — NOTE: time 0.3.x Rfc3339 emits fractional seconds when
    non-zero, so the string is 20–30 chars, ends 'Z', contains 'T' (test relaxed accordingly;
    the UDL doc "ISO-8601 UTC" stays accurate).
  - App ID counter: `weeklyAppIdsUsed = app_ids.len()`, `weeklyAppIdsMax = 10` PINNED
    (`FREE_WEEKLY_APP_ID_MAX`); `ListAppIdsResponse.max_quantity` semantics UNVERIFIED — see
    open issues.
- `mod.rs` — runtime + flows:
  - ONE global current-thread tokio runtime (`OnceLock`) + global `Mutex<()>` (`AUTH_LOCK`)
    serializing every auth FFI call; each entry locks then `block_on`s on the calling FFI
    thread. Poisoned lock recovered via `into_inner`.
  - `err_429_retries(None)` on the isideload builder — its default is `Some(10)`; SPEC forbids
    automatic retries against Apple (lockout risk), so retries are disabled explicitly.
  - 2FA bridge: thread-local `RefCell<Option<Box<dyn TwoFactorBridge>>>` installed on
    `apple_login` entry and removed on exit (same FFI thread); the callback captures nothing and
    is invoked synchronously; blank/missing code → `Abort`, non-blank → `SubmitCode`. Only the
    request SHAPE is logged — never Apple error text or codes, never credentials.
  - `apple_test_anisette` uses isideload's `InMemoryStorage` (`isideload::util::storage`; there
    is NO `NullStorage` — fixed during review) — the test never pollutes the real state dir.
  - `apple_restore_session` = `AppleAccount::new(email, generator, false, None, None)` (this
    performs network I/O — restore honestly REQUIRES connectivity) + set `pub spd` + full
    enrichment; any failure → the Kotlin side keeps the blob (user retries or re-signs-in).
  - error classification `map_isideload_report(&Report)` takes the report BY REFERENCE (rootcause
    0.12 `Report` defaults to `Mutable` ownership — not Clone, cannot be extracted from a
    `OnceLock` by value). Final order: `SideloadError::AuthWithMessage` context → AuthError;
    "anisette" (case-insensitive) anywhere in the formatted chain → AnisetteError;
    `reqwest`/`reqwest_middleware::Error` context → NetworkError; else Internal. Uses
    `report.iter_reports()` + `ReportRef::downcast_current_context::<C>()` (verified in
    rootcause 0.12.1 source).
  - TLS init: `rustls::crypto::ring::default_provider()` is DEPRECATED in rustls 0.23.48
    ("no support for post-quantum algorithms") — kept with `#[allow(deprecated)]` + comment:
    ring has no PQ KEX, Apple endpoints don't need it, aws-lc-rs would add a heavy native dep.
    `init_tls` caches `OnceLock<Result<(), Report>>` via `get_or_init` (`get_or_try_init` is
    UNSTABLE on rustc 1.97.1 — E0658); a failed bootstrap stays failed (documented).
- `displayName` from `get_name()` → `(first, last)`; fallback = email (logged). `isSignedIn =
  true` is set in the Kotlin mapping (the blob's existence is the source of truth).

**Kotlin side:**

- `TlsBootstrap` — `System.loadLibrary("sidekick_core")` + JNI `nativeInit(context)`; called at
  app init and defensively before every network path (login / testAnisette). **COMPILES-ONLY**
  until the real login runs on device. **Superseded by the post-M2 TLS fix below** (deleted).
- `SessionVault` — Android Keystore AES-256-GCM (alias `sidekick_session_key`), file
  `filesDir/secure/account.session`, format `[version:1][iv:12][ciphertext+tag]`, atomic
  write (tmp+rename). `setUserAuthenticationRequired(false)`: cold-start restore must work
  without a biometric prompt (documented trade-off; the file stays in the app-private sandbox).
  Corrupt/tampered file or wrong key → discarded, user signs in again; contents never logged.
  **COMPILES-ONLY** (Keystore is not unit-testable; the blob round-trip is tested Rust-side).
- `RealSideloadCore` — `account` is now a real `MutableStateFlow`; `init` bootstraps TLS then
  restores the saved session in the background (blob kept on failure); `login` drives the 2FA
  callback with `runBlocking` on the already-blocked FFI thread and the bridge NEVER throws
  (catch-all → `""` = cancel); `testAnisette` / `setAnisetteUrl` (SharedPreferences, default
  `https://ani.sidestore.io`) / `logout` (vault clear + Rust state clear + `_account = null`)
  implemented; four new exhaustive arms in `italianMessage()`; `u32` (Kotlin `UInt`) counters
  converted to the contract's `Int`.

**Verification (M2 code):**

- Anisette default: `https://ani.sidestore.io/v3/client_info` → **HTTP 200** (2026-12-08, plain
  GET, no login) — SPEC default VERIFIED alive; isideload's own default `https://ani.iloader.app`
  also answers 200. The remote provider needs stored state or returns `NeedsProvisioning`; the
  first login provisions the anisette session over WSS.
- Host: `cargo test --workspace` — 22 lib tests pass (9 new `account_info` + 3 new
  `session_blob`) + 12 doctests, 0 failures; 1 ignored = the real-credentials test (never run
  by the agent). `cargo clippy --workspace --all-targets` — 0 warnings in sidekick-core/sidekick-usbmux.
- Android: gradle `buildRust` (cargo-ndk arm64-v8a release) produces
  `libsidekick_core.so` (11.9 MB — now carries reqwest/rustls/isideload); `generateUniffiBindings`
  regenerates `TwoFactorBridge` + `AppleAccountInfo` + the 4 exception classes;
  `./gradlew testDebugUnitTest assembleDebug` BUILD SUCCESSFUL. `tls_bootstrap.rs` compiles for
  aarch64-linux-android for the first time.
- **Mocked-HTTP SRP/2FA tests: NOT possible** against isideload's API surface — every Apple URL
  is a hardcoded constant (`gsa.apple.com/grandslam/...`, `gsa.apple.com/auth/...`,
  `developerservices2.apple.com/...`; grep-verified in the vendored source), there is no
  injectable HTTP client, base-URL override or root-store hook, and MITM would need a trusted CA
  the client never loads. Only the anisette URL is configurable. Recorded here + in the ignored
  test's doc comment (SPEC asked for mocks "where possible" — this is the honest outcome).
- Real-credentials test `apple_login_and_restore_with_real_credentials` is `#[ignore]` + env
  vars (`SIDEKICK_TEST_APPLE_ID` / `SIDEKICK_TEST_APPLE_PASSWORD` / `SIDEKICK_TEST_2FA_CODE`);
  credentials never logged; the agent does NOT run it (lockout risk). It covers login → real
  team/blob assertions → blob restore → logout cleanup.

### M2 delivery (2026-12-08)

- `./gradlew testDebugUnitTest assembleDebug` — **VERIFIED** BUILD SUCCESSFUL (unit tests pass).
- Installed on the Wi-Fi device (`192.168.188.65:5555`), launched (PID 16541): **VERIFIED** —
  process alive, 0 `FATAL EXCEPTION` / `Fatal signal` in logcat.
- New M2 native pipeline **VERIFIED on device**: `libsidekick_core.so` (11.9 MB) loads; logcat
  `SideKickCore: verificatore TLS di piattaforma inizializzato` — the rustls-platform-verifier
  JNI bootstrap (TlsBootstrap) succeeded on real hardware — then `sidekick-core versione: 0.1.0`
  (JNA/UniFFI pipeline intact). **The TLS bootstrap line is obsolete** (see the post-M2 fix);
  re-verified after the fix: only `sidekick-core versione: 0.1.0`.
- Session restore on a fresh install: no saved session → silent no-op (correct); the blob-restore
  path gets exercised by the manual login test.
- Apple login itself: NOT testable by the agent (real credentials, lockout risk) — **COMPILES-ONLY**
  until the user's manual test; the exact checklist is in the delivery report.
- The phone sat on a secure lock screen at delivery time (not adb-bypassable by design); the
  account-card UI verification is left to the manual test.
- Honesty note (pre-existing UI, NOT changed — UI rule): `AccountViewModel.testAnisette` shows
  "Server Anisette v3 operativo (latenza 42ms)" — the 42 ms is fabricated by the original
  scaffold (the contract returns `Result<Unit>`; there is no latency to report). Proposed one-line
  fix (drop the parenthetical, `AccountViewModel.kt:141`): awaiting the user's go-ahead.
- Pushed to `origin/feat/real-core`: `2018a2f` `232f4fa` `ddea9b5` `66f57db` `fd51846` + the
  delivery commit.

### Post-M2 fix — TLS verification + anisette URL (2026-12-08)

The first on-device M2 test failed; the log showed three independent defects.

**1. Anisette URL trailing slash.** `RemoteV3AnisetteProvider` appends `/v3/...` to the base
URL, so the settings value `https://ani.sidestore.io/` produced
`https://ani.sidestore.io//v3/client_info` (seen in logcat) and the request failed. Fix: one
normalizer per side (Rust `normalize_anisette_url`, used by `apple_login`'s provider and
`apple_test_anisette`; Kotlin `normalizeAnisetteUrl`, used by `setAnisetteUrl`, the stored
preference read and `testAnisette`) — trim whitespace + strip every trailing `/`.

**2. HTTPS anisette always failed: rustls-platform-verifier OCSP bug.** On device:
`certificate was revoked: java.security.cert.CertPathValidatorException: Certificate does not
specify OCSP responder` → `invalid peer certificate: Revoked`. Source-confirmed in rpv 0.7.1
(`CertificateVerifier.kt`): a chain ending in a known root (e.g. Let's Encrypt) goes through
Android's `PKIXRevocationChecker`, and a certificate with no OCSP URL is mapped to `Revoked`
(rustls/rustls-platform-verifier#69). Current Let's Encrypt leaves carry no OCSP URL, so EVERY
public HTTPS anisette endpoint failed while the user's local HTTP server worked. The
reported chain: `ani.sidestore.io` → `sidestore.io` → `YE1` → `Root YE` → `ISRG Root X2` →
`ISRG Root X1`.

**3. GrandSlam failed with `UnknownIssuer`.** On device: `gsa.apple.com` →
`Unacceptable certificate: CN=Apple Root CA`, `invalid peer certificate: UnknownIssuer`.
`gsa.apple.com` chains to `Apple Server Authentication CA` → `Apple Root CA` (self-signed).
Neither Android's system store nor Mozilla's bundle anchors that root, and reqwest 0.13.5 with
`rustls-no-provider` always uses the platform verifier, which on Android refuses extra roots
(`rustls-platform-verifier could not load extra certs`; `add_root_certificate` is gated to
`all(unix, not(android))` + Windows). `webpki-roots` 1.0.12 does NOT contain the Apple Root CA
(0 occurrences of "apple"; SPKI checked), so it must be added explicitly.

**Fix (vendored `isideload`, new `src/http.rs`):** every isideload HTTP client now installs its
own `rustls::ClientConfig` through `ClientBuilder::tls_backend_preconfigured`:

- `RootCertStore` = `webpki_roots::TLS_SERVER_ROOTS` + the bundled Apple Root CA
  (`sideload::cert_identity::APPLE_ROOT`, DER); verified by webpki, no revocation checking.
- ring `CryptoProvider` (explicit, not the global), TLS 1.2+1.3, ALPN `h2` + `http/1.1`
  (reqwest does not fill ALPN for a preconfigured backend).
- `danger_debug(true)` uses a permissive verifier (reqwest ignores its own
  `danger_accept_invalid_certs` on a preconfigured backend); SideKick never enables it.
- Call sites: `auth/grandslam.rs` (`build_reqwest_client`, one client shared with the dev APIs)
  and both constructors in `anisette/remote_v3/mod.rs`. The old
  `add_root_certificate`/Android cfg patch is gone.

Removed from `sidekick-core`: `rustls-platform-verifier`, `jni`, `tls_bootstrap.rs`; Kotlin:
`TlsBootstrap.kt`, vendored `org/rustls/platformverifier/CertificateVerifier.kt` and their call
sites. `init_tls()` stays: it installs the global ring provider required by every
`rustls-no-provider` client and by idevice's TLS (idempotent, cached).

**Verification:**

- Host: `cargo test --workspace` — 25 lib tests pass (3 new: URL normalization; root store has
  >100 Mozilla anchors AND the Apple Root CA anchor, compared by subject DER; client config
  builds with the expected ALPN) + 12 doctests; 1 ignored (real credentials, never run).
- `cargo clippy --workspace --all-targets` — 0 warnings.
- Network, non-credential (host, temporary test, not committed): the same provider + client
  config reached `https://ani.sidestore.io/v3/client_info` → HTTP 200 with the expected JSON
  (twice; one transient 502 from the public instance was retried manually, not automatically) —
  proves the Let's Encrypt chain now verifies without rpv. NOT a login test.
- Android: `./gradlew testDebugUnitTest assembleDebug` — BUILD SUCCESSFUL; installed on
  `192.168.188.65:5555`, launched, PID alive, 0 `FATAL EXCEPTION` / `Fatal signal`, logcat
  `SideKickCore: sidekick-core versione: 0.1.0`; the old TLS-bootstrap line is correctly gone.
- Apple login / HTTPS anisette from the app: **COMPILES-ONLY** — the agent cannot enter the
  user's credentials or tap the UI; the user's retest is the acceptance step.

### Post-M2 fix 2 — anisette provisioning rejected (2026-12-08)

With TLS and the URL fixed, the next on-device login reached Apple but failed during anisette
provisioning — the request that turns the anisette server's ADI identity into an Apple-trusted
machine, BEFORE any credential is sent:

```text
Failed to provision -> Failed to send end provisioning request
-> Received error response from grandslam
-> HTTP status client error (401 Unauthorized) for
   https://gsa.apple.com/grandslam/MidService/finishMachineProvisioning
```

It reproduced with `https://ani.sidestore.io` AND with the user's local HTTP anisette server;
`startMachineProvisioning` succeeds and `/v3/client_info` answers 200, so this is not TLS, not
the URL and not a SideKick request-shape bug. Background: since ~2026-10-12 Apple rejects
machine provisioning from the Android-ADI based `anisette-v3-server` instances
(Dadoum/anisette-v3-server#61 — `-80045` on GsService2 init there; here the MidService finish
step answers 401). It is an Apple-side block, outside the app's control.

**Verified on host, provisioning only, NO credentials** (temporary test using SideKick's own
provider + `GrandSlam`, not committed):

- `https://ani.sidestore.io` → 401 on `finishMachineProvisioning` (same as the device).
- `https://ani.iloader.app` (isideload's own default) → provisioning succeeds, tested twice:
  with the server's client info and with the hardcoded identity below.

**Code fix:** apply the client identity upstream isideload adopted on 2026-12-03 (commit
`a0742ec`, "the server's [client info] is outdated"): `X-Mme-Client-Info`
`<MacBookPro17,1> <Mac OS X;27.2.1;26B131> <com.apple.AuthKit/1 (com.apple.akd/1.0)>` and UA
`akd/1.0 CFNetwork/3896.200.61 Darwin/27.2.0`. SideKick sets it on the login/restore provider
only; `apple_test_anisette` deliberately keeps the server's value (otherwise the test would stop
asking the server and always "succeed").

**Default URL:** `https://ani.sidestore.io` still answers `client_info` 200 but can no longer
provision. Per SPEC ("if dead, report and propose alternatives") the default is now
`https://ani.iloader.app` (provisioning VERIFIED above, it is also upstream isideload's default),
and a one-time migration rewrites the stored preference only when it still equals the old
default; a URL chosen by the user is kept.

Status: provisioning against `ani.iloader.app` **VERIFIED (host)**; Apple login from the app
still **COMPILES-ONLY** (credentials + 2FA, user's manual test).

### M2 acceptance — login + restore on device (2026-12-08)

User's manual test with `https://ani.iloader.app` and a real free Apple ID:

- Anisette provisioning + SRP login: **VERIFIED on device** — logcat `apple 2FA requested
  (unknown=false, sms=false, 1 trusted number(s))` after the code was entered, then
  `developerservices2.apple.com` enrichment, `selected team U25DBX3KZ5 (type
  Some("Individual"), 1 membership(s)) -> Free`, `login Apple riuscito`.
- 2FA through the UniFFI callback bridge: **VERIFIED on device** (trusted-device code).
- Account type/team mapping against real data: **VERIFIED** (free Individual → `FREE`).
- Session persistence: `files/secure/account.session` created 0600; after `force-stop` +
  relaunch the app restored it — logcat `sessione Apple ripristinata` — with the same team,
  using the saved anisette URL. **VERIFIED on device.**
- Anisette URL used and saved: `https://ani.iloader.app` (the old default `ani.sidestore.io`
  cannot provision, see fix 2 above; the new default is `ani.iloader.app`).
- No `FATAL EXCEPTION` / `Fatal signal`; the `android_logger ... already initialized` line is
  benign repeated-init noise.
- UI truthfulness (2026-12-08, user-approved): the certificate card now renders the core's
  honest "no certificate yet" sentinel (0 days + empty date) as `Nessun certificato di
  sviluppo` instead of `Scadenza certificato: 0 giorni ()`, and uses today/tomorrow/N days with
  correct Italian plurals; the fabricated `latenza 42ms` is gone from the anisette success
  message (the contract returns `Result<Unit>`, no latency). No `SideloadCore` signature or
  Compose structure changes.
- Session restore indicator (2026-12-08, user-approved): while the saved Apple session is
  being restored at startup, the signed-out Account card shows a spinner with
  `Ripristino della sessione Apple…`, driven by the real core state through the optional
  `SessionRestoreStatus` interface (kept outside `SideloadCore`; the Fake is unchanged).
  The login form stays usable. **COMPILES-ONLY** until a saved session exists again (the app
  data was wiped during the lag investigation).

**M2 acceptance: PASSED on real hardware.** (M3 implemented and verified on device — see below.)

### M3 implementation — IPA library (2026-12-08)

**Rust core — new module `sidekick-core/src/ipa.rs` (commit `012a15b`):**

- UDL: `IpaInfo` + `IpaEditSpec` dictionaries, the `ipa_parse` / `ipa_edit` operations and two
  new flat error variants (`IpaError`, `IpaIconUnsupported`). No secret ever travels in an error
  (flat enum, diagnostics logged Rust-side).
- `ipa_parse`: opens the ZIP, requires exactly ONE `Payload/<Name>.app/Info.plist` (zero or
  several → error), reads `CFBundleDisplayName` (else `CFBundleName`, else the `.app` name),
  `CFBundleIdentifier`, `CFBundleShortVersionString`, `CFBundleVersion`, `MinimumOSVersion`, the
  file size and the largest icon.
- Plists: binary and XML both parsed; edits PRESERVE the original format (binary stays binary,
  XML stays XML). Apple's DOCTYPE in XML plists is accepted (test
  `parses_xml_plist_with_the_apple_doctype`, commit `06703fa`).
- Icons: iOS PNGs are "crushed" by pngcrush (a `CgBI` chunk, raw deflate IDAT, BGRA pixels,
  premultiplied alpha) which Android cannot decode → decoded and re-encoded as a standard PNG.
  Candidates come from `CFBundleIcons`/`CFBundleIcons~ipad`/`CFBundleIconFile` (fallback: any
  `*icon*.png` at the app root), sorted by pixel area, first decodable wins. Apps whose icons
  live only in `Assets.car` simply have no preview icon (honest empty, nothing fabricated).
- `ipa_edit` NEVER touches the original: it rebuilds the archive at a caller-provided path.
  Applied: display name; bundle id (manual, or auto = `<original>.` + the first five
  alphanumerics of the team id — deterministic per account, and an error when no team is signed
  in); version / build / min iOS (blank keeps the original); removal of `UISupportedDevices`;
  `UIFileSharingEnabled` + `LSSupportsOpeningDocumentsInPlace`; dropping `PlugIns/`,
  `Extensions/`, `Watch/`; replacing every app-root icon PNG with the custom one; and rewriting
  the bundle ids of the KEPT nested plists (`CFBundleIdentifier`,
  `WKCompanionAppBundleIdentifier`, `WKAppBundleIdentifier`).
- `get-task-allow` (force debug) and the extra entitlements are VALIDATED here but applied at
  signing time (M4): they are entitlements-blob keys, not `Info.plist` keys.
- Guard rails: 32 MiB cap per entry read into memory (a malformed archive cannot OOM the app),
  the output path must differ from the original, bundle-id and entitlement-fragment validation,
  and `IpaIconUnsupported` when a custom icon is requested but the app has no replaceable PNG
  icon — never a silent no-op.
- Deps: `zip` 8.6 (deflate), `flate2` with the zlib-rs backend (the same one `zip` enables: one
  pure-Rust implementation, no C zlib to cross-compile), `crc32fast`; `png` 0.18 is a
  dev-dependency used only by the host icon tests.

**Kotlin — `RealSideloadCore` (commit `2275d40`):**

- Layout `filesDir/ipas/<id>/`: `original.ipa` (immutable copy made through `ContentResolver`,
  staged as `.tmp` then renamed — the SAF grant is transient and must not be needed later),
  `edited.ipa` (created ONLY by a real edit), `icon.png`, optional `custom_icon.png`.
- `importIpa`: copy → `ipa_parse` → write `icon.png` → prepend to the library. Every failure
  path deletes the half-created directory, so a failed import never leaves a ghost entry.
- `editIpa`: validates the display name and the bundle id client-side, requires a signed-in team
  for auto-generation, converts the picked image to a standard PNG (max 1024 px, `BitmapFactory`
  + sampling) and calls `ipa_edit` into `edited.ipa.tmp` → rename.
- `resetAppToOriginal`: re-parses the pristine `original.ipa`, deletes `edited.ipa` +
  `custom_icon.png`, restores the metadata and the default edit flags.
- `deleteApp`: removes the app directory (canonical path checked to stay inside `ipas/`) and the
  library entry.
- `setAppActive`: max 3 active apps on FREE **and** on a signed-out account (conservative);
  `Result.failure` with an Italian explanation on the 4th. DEVELOPER accounts are unlimited.
- Persistence: `files/ipas/library.json` (version 1) written atomically (tmp + rename) and
  loaded at startup; entries whose `original.ipa` disappeared are dropped (nothing recoverable);
  a corrupt JSON is preserved as `library.json.corrupt` instead of being silently lost.
- Two new Italian messages (`IpaException`, `IpaIconUnsupported`) in `italianMessage()`.

**On-device verification (commit `be88389`)** — instrumented tests driving the real
Kotlin → FFI → Rust path with SYNTHETIC IPAs (`IpaTestFixtures`: hand-rolled ZIP + PNG encoder,
XML plists with Apple's DOCTYPE), so no Apple credentials and no copyrighted content are needed:

- `importEditResetAndDelete`: metadata parsed, the copied `original.ipa` is byte-identical
  (SHA-256), the extracted icon decodes as a PNG, the edit lands in `edited.ipa` (new plist
  values, `PlugIns/` dropped, `UISupportedDevices` gone, file-sharing keys set) while the
  original stays byte-identical, reset restores everything, delete removes the directory.
- `freeAccountRejectsTheFourthActiveApp`: 3 activations succeed, the 4th fails with the Italian
  free-limit message, deactivating one frees a slot.
- `librarySurvivesARestart`: a second `RealSideloadCore` instance reads the library back from
  `library.json`.
- `rejectsAFileThatIsNotAnIpa`: a non-ZIP file fails with an Italian message and adds nothing.

**Verification (M3):**

- Host: `cargo test --workspace` — 35 lib tests pass (10 new `ipa::`) + 12 doctests, 0 failures;
  1 ignored (real credentials, never run by the agent). `cargo clippy --workspace --all-targets`
  — 0 warnings.
- Android: `./gradlew testDebugUnitTest assembleDebug` — BUILD SUCCESSFUL.
- Device (Pixel 8, Android 17 / API 37, Wi-Fi adb `192.168.188.65:5555`):
  `./gradlew connectedDebugAndroidTest` — **5 tests, 0 failures** (the 4 M3 tests + the
  pre-existing `useAppContext`). **VERIFIED on real hardware.**
- Reinstalled + launched: no `FATAL EXCEPTION` / `Fatal signal`; logcat only
  `sidekick-core versione: 0.1.0`. The App tab renders the empty-library state
  (`Nessun file IPA importato`, verified with `uiautomator dump`) — the real core's empty list,
  not a crash. The instrumented tests clean up after themselves (`files/ipas` empty again).

**M3 limitations (honest labels):**

- Icon replacement is impossible for apps whose icons are compiled into `Assets.car` → dedicated
  `IpaIconUnsupported` error instead of a silent no-op (no asset-catalog writer in scope).
- `get-task-allow` / extra entitlements: validated in M3, APPLIED in M4 (signing).
- Only synthetic IPAs were tested: no real-world App Store IPA has been parsed (no copyrighted
  content in the repo, and FairPlay-encrypted binaries are out of scope until M4).
- The 3-app limit keys off the signed-in account type; a signed-out account gets the conservative
  FREE limit.
- `library.json` and the IPAs are plaintext in app-private storage (Keystore encryption = M6).
- `sizeMb` is rounded to one decimal, so an archive below 0.05 MB reports `0.0`.

**Post-M3 UI fix (commit `def88aa`, COMPILES-ONLY + build green):** the Save button on the edit
screen now shows a `CircularProgressIndicator` ("Salvataggio…") and both action buttons are
disabled while `AppsViewModel.busyAppId` matches the app — rebuilding a heavy IPA takes seconds
and the user needs feedback. Back navigation is blocked while the save is in flight (the success
callback navigates back itself). No contract change; the busy flag already existed in the
ViewModel, it is now exposed as `busyAppId: StateFlow<String?>`.

## Open issues

- M2: ~~default anisette URL `https://ani.sidestore.io` can no longer provision~~ — resolved
  2026-12-08: default is `https://ani.iloader.app` + one-time migration of the old default.
- M2: 2FA binary-contract limitations (documented in `sidekick.udl` + `apple_auth/mod.rs`):
  `NeedsUnknown2FA` + `SubmitCode` bails; `NeedsExtraStep` bails unless the private `get_pet()`
  succeeds; the contract cannot express SMS/device-number SELECTION (only a code string).
- M2: session restore requires connectivity (AppleAccount::new does network I/O) — honest, but
  a cold start without network leaves the user signed out until retry/re-login.
- M2: `ListAppIdsResponse.max_quantity` semantics unverified → `weeklyAppIdsMax` pinned to 10.
- M2: anisette state + session-adjacent files are plaintext 0600 (Keystore encryption = M6);
  pairing records likewise (M1 open item, unchanged).
- M3: no asset-catalog writer → an icon replacement on an `Assets.car`-only app is refused with
  `IpaIconUnsupported` (by design, but it is a functional gap for modern IPAs).
- M3: `get-task-allow` / extra entitlements are validated but not applied yet (M4 signing).
- M3: only synthetic IPAs exercised on device; a real App Store IPA (FairPlay-encrypted binary,
  `Assets.car` icons, large size) is untested until the user's manual test in M4.
- None blocking for M1. The earlier user-reported bugs (permission persistence; "Associa" with null
  handle) are resolved by the working pairing — the device now associates and stays paired.
- `getFileDescriptor()` public-in-stubs verified statically; runtime confirmation happened
  implicitly (the capture shows fd/claim/config=3 succeeding on the real device).
- `git push` to origin: previously blocked (no credentials); **works as of 2026-12-07** — verified
  with a probe branch (created + deleted). Local commits are pushed at each milestone end.
- `resetPairingFiles` deletes records on disk but open sessions keep their in-memory pairing until
  the next attach (accepted for M1; documented in the report).
- idevice certificate-chain bug (RootCertificate == HostCertificate) + the `canonical_pair.rs`
  fix: documented in the "Pairing root cause" section above; upstream issue DRAFTED (not opened)
  in `docs/upstream-issue-idevice.md`, awaiting the user's go-ahead.
