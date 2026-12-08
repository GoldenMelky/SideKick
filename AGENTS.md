# Agent instructions

Report to the user in Italian. Code and comments in English. User-visible error strings in Italian.

## Start of a task (max 2 reads, then work)

1. Read `docs/STATUS.md` (short: state, open issues, current sub-task).
2. Read ONLY the section of `docs/SPEC.md` for the current milestone (`grep -n '^### M' docs/SPEC.md`, then read that range).

Then start. Do NOT read `docs/PROGRESS.md` (frozen 70 KB history, only `grep -n` it for a specific keyword) and do NOT read the whole `docs/SPEC.md`. Do not re-read these files later in the session, not even after a context summary.

## Reading code (hard limits)

- `grep -n` first, then read only the needed line range (offset/limit). Never read a whole file longer than 200 lines.
- Never read the same file or range twice in a session. After you edit a file, re-read only the lines you are about to change again.
- Max 5 reads before your first edit. If something is still unknown, make the best assumption, state it in one line and proceed; the compiler is the verification.
- Checking an external API (crate, vendored isideload, Android class): ONE targeted `grep -n -A 20` for the signature, then write the code. No exploratory reading of whole modules.
- Do not spawn exploration subagents.

## Reasoning

Think briefly: at most ~10 lines per step, then act. Do not re-derive decisions already listed in `docs/STATUS.md`; do not restate the rules.

## Working rules (always)

- One sub-task from `docs/STATUS.md` per session. When it is done: commit, update `docs/STATUS.md` (max 5 lines), report to the user in at most 10 lines, STOP.
- One commit per change, on `feat/real-core`, conventional messages (`feat:`, `fix:`, `build:`, `test:`, `docs:`).
- Label work VERIFIED (ran and observed) / COMPILES-ONLY / STUB; never claim what you did not run.
- Never log or commit credentials, tokens, keys or pairing records.
- No automatic retries against Apple endpoints.
- Do not change `SideloadCore` signatures or the Compose UI. Do not start the next milestone without the user's confirmation.

## Code map (so you do not have to explore)

- Kotlin `app/src/main/java/com/example/`: `core/SideloadCore.kt` (contract, DO NOT change), `core/real/RealSideloadCore.kt` (real impl: StateFlows, persistence, delegates to Rust), `core/real/UsbBridge.kt` (USB fd), `core/real/SessionVault.kt` (Keystore AES-GCM), `core/FakeSideloadCore.kt`, `viewmodel/`, `ui/`.
- Rust `rust/sidekick-core/src/`: `lib.rs` (FFI entry), `sidekick.udl` (UniFFI contract), `device.rs` (DeviceHandle: mux + lockdown + pairing), `canonical_pair.rs`, `apple_auth/` (login, 2FA, session blob, storage), `ipa.rs` (IPA parse/edit), `errors.rs`.
- Rust `rust/sidekick-usbmux/src/`: userspace usbmux (`device.rs` MuxDevice/MuxHandle, `framing.rs`, `conn.rs`, `io.rs`).
- `rust/vendor/isideload/src/`: vendored signing/provisioning/install (`sideload/sideloader.rs`, `sign.rs`, `install.rs`, `cert_identity.rs`, `dev/*`).
