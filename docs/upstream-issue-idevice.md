# Draft upstream issue — `idevice` crate (NOT opened, kept for reference)

Target repo: the `idevice` Rust crate (crates.io `idevice`, version 0.1.68, MIT).
Drafted by SideKick after the on-device pairing failure of 2026-12-07. Do not open
without the user's explicit go-ahead.

---

## Title

`pair()` fails against real devices with `InvalidPairRecord`: `generate_certificates`
builds both certificates as `Profile::Root` with a single key (RootCertificate == HostCertificate)

## Environment

- crate `idevice` 0.1.68, features `ring`, `pair`, `amfi` (no default `aws-lc`).
- Consumer: SideKick (Android, arm64-v8a), custom usbmux transport over a raw
  `USBDEVFS` fd (no usbmuxd).
- Observed against a real iPad (10th generation, `iPad13,18`, ProductVersion per
  lockdown `27.0.1`), USB-C OTG, device unlocked.

## Description

Pairing a real device always ends with the device error type `InvalidPairRecord`
(after the usual `PairingDialogResponsePending` exchanges, i.e. after the user
taps Trust). The request framing itself is fine — the same code path reaches the
Trust dialog and the device accepts the envelope — so the failure happens while
the device validates the certificate material inside the sent `PairRecord`.

Source reading of `src/ca.rs` (`generate_certificates`) shows why:

- BOTH certificates are built with `Profile::Root`.
- `host_cert = dump_cert(&ca_cert)` — the host certificate **is** the CA
  certificate (byte-identical), and there is only ONE RSA key pair for the whole
  exchange.

A reference client (pmcd / libimobiledevice) instead sends:

- a self-signed **root CA** certificate (`Profile::Root`-like), and
- a **host certificate as a leaf** signed by the root CA key (distinct key
  pair, `Profile::Leaf`-like),

and the device validates the host certificate as a leaf under the root key. With
`RootCertificate == HostCertificate` there is no leaf to validate, hence
`InvalidPairRecord`.

Extra keys in the sent record (e.g. `RootPrivateKey`, `WiFiMACAddress`, as pmcd
sends) are tolerated by the device; only the broken chain is fatal.

## Expected behaviour

`pair()` (and anything built on `generate_certificates`) should produce a proper
two-tier chain: self-signed root CA + host leaf signed by the root key, with two
distinct RSA-2048 keys, so real devices accept the pairing record.

## Secondary note (API ergonomics, not a correctness bug)

`LockdownClient::start_session` returns `Ok(legacy)`, where `legacy` is the
"ProductVersion major < 5" flag. On modern iPadOS a SUCCESSFUL session returns
`Ok(false)`, which reads like a failure and was the source of a second bug in
our consumer (we initially deleted freshly created pairing records on `Ok(false)`).
Suggestion: document this explicitly on the method, or return a richer result
(e.g. a struct with `legacy: bool` and an explicit success) to avoid the footgun.

## Workaround used in SideKick (no upstream patch required for us)

SideKick implements the pair exchange itself in `rust/sidekick-core/src/canonical_pair.rs`:

- two RSA-2048 keys (root CA + host); root self-signed `Profile::Root`; host and
  device leaves `Profile::Leaf` signed by the **root key**; empty DN, serial 1,
  SHA-256, validity now−60 s..+10 y (mirrors pmcd);
- canonical sent record with ONLY public material (`DeviceCertificate`,
  `HostCertificate`, `RootCertificate` PEMs, `HostID`, `SystemBUID`,
  `WiFiMACAddress` when known) — never private keys;
- envelope `{Label, Request:"Pair", ProtocolVersion:"2", PairRecord, PairingOptions}`
  over raw plist framing (u32 BE length + XML);
- resend-poll semantics: send once, block, resend the SAME request on the SAME
  connection only while `PairingDialogResponsePending` (~1 s cadence), never
  reopen between retries.

Verified on real hardware: Trust tap accepted, record stored, TLS session
established, session survives app restart.
