//! File-based state storage for isideload (anisette state, ...).
//!
//! isideload's `keyring-storage` feature is DBus-only (desktop Linux), so
//! SideKick provides its own [`SideloadingStorage`] impl: one plaintext file
//! per key under the app-private storage dir, mode 0600. M6 will encrypt
//! these files at rest; the session blob itself is already Keystore-encrypted
//! on the Kotlin side and never touches this storage.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use isideload::util::storage::SideloadingStorage;
use rootcause::prelude::*;

/// Persists isideload state as `<dir>/<key>` files (plaintext, 0600).
pub struct FileStorage {
    dir: PathBuf,
}

impl FileStorage {
    /// Creates the storage rooted at `dir` (created if missing).
    pub fn new(dir: &str) -> Result<Self, Report> {
        let dir = PathBuf::from(dir);
        if !dir.is_absolute() {
            bail!("Storage dir must be absolute: {dir:?}");
        }
        fs::create_dir_all(&dir).context("Failed to create apple state directory")?;
        Ok(Self { dir })
    }

    /// Maps a key to its file path, rejecting anything that could escape the
    /// directory (keys are isideload-internal, e.g. "anisette_state", but
    /// the guard is cheap and absolute).
    fn path_for(&self, key: &str) -> Result<PathBuf, Report> {
        if key.is_empty()
            || key.contains('/')
            || key.contains('\\')
            || key.contains("..")
            || key.contains('\0')
        {
            bail!("Invalid storage key");
        }
        Ok(self.dir.join(key))
    }
}

impl SideloadingStorage for FileStorage {
    fn store(&self, key: &str, value: &str) -> Result<(), Report> {
        let path = self.path_for(key)?;
        let mut opts = fs::OpenOptions::new();
        opts.write(true).create(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let mut file = opts
            .open(&path)
            .context("Failed to open state file for writing")?;
        file.write_all(value.as_bytes())
            .context("Failed to write state file")?;
        file.flush().context("Failed to flush state file")?;
        Ok(())
    }

    fn retrieve(&self, key: &str) -> Result<Option<String>, Report> {
        let path = self.path_for(key)?;
        match fs::read_to_string(&path) {
            Ok(value) => Ok(Some(value)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(report!("Failed to read state file: {e}")),
        }
    }

    /// Removes the file entirely (isideload's default `delete` only stores
    /// an empty value; logout wants the state actually gone).
    fn delete(&self, key: &str) -> Result<(), Report> {
        let path = self.path_for(key)?;
        match fs::remove_file(&path) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(report!("Failed to remove state file: {e}")),
        }
    }
}

/// Best-effort removal of every file in the apple state dir (logout).
/// Never fails: missing dir / unreadable entries are logged and ignored.
pub fn clear_state_dir(dir: &str) {
    let path = Path::new(dir);
    match fs::remove_dir_all(path) {
        Ok(()) => log::info!("apple state dir removed"),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(e) => log::warn!("failed to remove apple state dir: {e}"),
    }
}
