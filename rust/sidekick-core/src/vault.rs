//! Vault storage (M4.3): isideload's [`SideloadingStorage`] backed by a
//! UniFFI callback into Kotlin, where values are encrypted at rest with an
//! Android Keystore AES-GCM key (see `core/real/VaultStore.kt`).
//!
//! Why not the plain [`FileStorage`](crate::apple_auth) one: isideload keys
//! the code-signing private key as `{sha256(email)}/key` (a path-like key)
//! and the key material must NEVER sit in plaintext on disk. The Kotlin
//! side stores each value as one Keystore-encrypted file.
//!
//! Same wiring pattern as [`TwoFactorBridge`](crate::apple_auth::TwoFactorBridge):
//! the UDL `callback interface VaultBridge` only generates the vtable +
//! handler against the hand-written trait below; the install FFI entry
//! installs a [`VaultBridge`] into the thread-local before running the
//! flow and clears it on exit. Storage calls happen synchronously inside
//! `block_on` on that FFI thread (current-thread runtime), so the
//! thread-local is always visible to [`VaultStorage`].

use isideload::util::storage::SideloadingStorage;
use rootcause::prelude::*;

/// The vault storage bridge, hand-written because uniffi 0.33 UDL mode does
/// NOT generate the trait definition for a `callback interface` (same
/// rationale as [`TwoFactorBridge`](crate::apple_auth::TwoFactorBridge)).
/// Keep the method signatures in sync with `sidekick.udl`.
///
/// Implementations are called synchronously on the FFI thread that invoked
/// the install flow. The Kotlin implementation MUST NEVER throw (JNA callback
/// exceptions do not propagate cleanly): return `null` / `false` on failure.
pub trait VaultBridge {
    /// Returns the value stored under `key` (base64, exactly as produced by
    /// isideload's `store_data`), or `None` when the key is absent.
    fn vault_read(&self, key: String) -> Option<String>;

    /// Stores `value` (base64) under `key`; an empty value means "delete"
    /// (isideload's default `delete()`). Returns `false` on failure.
    fn vault_write(&self, key: String, value: String) -> bool;
}

// Thread-local slot holding the bridge for the duration of one FFI call.
// Set by the install entry point on the FFI thread, cleared on exit.
thread_local! {
    static VAULT: std::cell::RefCell<Option<Box<dyn VaultBridge>>> =
        const { std::cell::RefCell::new(None) };
}

/// Installs the bridge on the current thread (see the module docs). Panics
/// when a bridge is already installed: the install FFI always clears on
/// exit, so a second install means a logic error.
pub(crate) fn set_vault_bridge(bridge: Box<dyn VaultBridge>) {
    VAULT.with(|slot| {
        let mut guard = slot.borrow_mut();
        assert!(guard.is_none(), "vault bridge already installed");
        *guard = Some(bridge);
    });
}

/// Removes the bridge from the current thread (idempotent).
pub(crate) fn clear_vault_bridge() {
    VAULT.with(|slot| {
        *slot.borrow_mut() = None;
    });
}

/// [`SideloadingStorage`] that delegates every call to the thread-local
/// [`VaultBridge`]. A missing bridge is an error, never a silent "absent":
/// failing loudly is the only safe outcome for key material (a silent None
/// would make isideload regenerate the private key and orphan the cert).
pub(crate) struct VaultStorage;

impl SideloadingStorage for VaultStorage {
    fn store(&self, key: &str, value: &str) -> Result<(), Report> {
        let ok = VAULT.with(|slot| {
            let guard = slot.borrow();
            guard.as_ref().is_some_and(|b| {
                b.vault_write(key.to_string(), value.to_string())
            })
        });
        if ok {
            Ok(())
        } else {
            // The key itself is not secret (a sha256 of the email or a
            // fixed constant); never log values.
            bail!("vault storage: write failed (key: {key})");
        }
    }

    fn retrieve(&self, key: &str) -> Result<Option<String>, Report> {
        VAULT.with(|slot| {
            let guard = slot.borrow();
            match guard.as_ref() {
                Some(b) => Ok(b.vault_read(key.to_string())),
                None => bail!("vault storage: bridge not installed (key: {key})"),
            }
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;
    use std::collections::HashMap;

    thread_local! {
        static LOG: RefCell<Vec<(String, String)>> = const { RefCell::new(Vec::new()) };
    }

    /// Fake bridge: in-memory map + call log. Never throws.
    struct FakeBridge {
        map: std::sync::Mutex<HashMap<String, String>>,
    }

    impl FakeBridge {
        fn new() -> Self {
            Self {
                map: std::sync::Mutex::new(HashMap::new()),
            }
        }
    }

    impl VaultBridge for FakeBridge {
        fn vault_read(&self, key: String) -> Option<String> {
            self.map.lock().unwrap().get(&key).cloned()
        }
        fn vault_write(&self, key: String, value: String) -> bool {
            LOG.with(|l| l.borrow_mut().push((key.clone(), value.clone())));
            let mut map = self.map.lock().unwrap();
            if value.is_empty() {
                map.remove(&key);
            } else {
                map.insert(key, value);
            }
            true
        }
    }

    /// Clears the thread-local on drop so parallel tests never leak a bridge.
    struct Guard;
    impl Drop for Guard {
        fn drop(&mut self) {
            clear_vault_bridge();
        }
    }

    fn install(bridge: impl VaultBridge + 'static) -> Guard {
        clear_vault_bridge();
        set_vault_bridge(Box::new(bridge));
        Guard
    }

    #[test]
    fn roundtrip_string_and_binary_values() {
        let _guard = install(FakeBridge::new());
        let storage = VaultStorage;

        storage.store("hash123/key", "LS0y").expect("store");
        assert_eq!(
            storage.retrieve("hash123/key").expect("retrieve").as_deref(),
            Some("LS0y")
        );

        // store_data/retrieve_data go through base64 (isideload default impls).
        let raw: Vec<u8> = vec![0, 1, 254, 255, 42];
        storage.store_data("hash123/key", &raw).expect("store_data");
        assert_eq!(storage.retrieve_data("hash123/key").expect("rd").as_deref(), Some(raw.as_slice()));

        // The bridge saw the exact base64 form, never the raw bytes.
        let log = LOG.with(|l| l.borrow().clone());
        assert!(
            log.contains(&("hash123/key".to_string(), "AAH+/yo=".to_string())),
            "unexpected bridge log: {log:?}"
        );
    }

    #[test]
    fn absent_key_returns_none() {
        let _guard = install(FakeBridge::new());
        assert_eq!(
            VaultStorage.retrieve("nope").expect("retrieve"),
            None
        );
    }

    #[test]
    fn missing_bridge_is_an_error_never_a_silent_none() {
        clear_vault_bridge();
        assert!(VaultStorage.retrieve("k").is_err(), "retrieve must fail loudly");
        assert!(VaultStorage.store("k", "v").is_err(), "store must fail loudly");
    }

    #[test]
    fn bridge_write_failure_surfaces_as_error() {
        struct FailingBridge;
        impl VaultBridge for FailingBridge {
            fn vault_read(&self, _key: String) -> Option<String> {
                None
            }
            fn vault_write(&self, _key: String, _value: String) -> bool {
                false
            }
        }
        let _guard = install(FailingBridge);
        assert!(VaultStorage.store("k", "v").is_err());
    }
}