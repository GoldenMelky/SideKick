//! Vendored `uniffi-bindgen` wrapper: generates Kotlin bindings for
//! `sidekick-core`'s UDL without requiring a global `cargo install`.
//!
//! Usage: `sidekick-bindgen --udl <path/to/sidekick.udl> --out-dir <dir>`
//!
//! Calls `uniffi_bindgen::bindings::generate` directly (the same code path the
//! official CLI uses); configuration comes from `[crate-root]/uniffi.toml`
//! (package name, cdylib name) resolved via cargo metadata.

use camino::Utf8PathBuf;
use uniffi_bindgen::bindings::{generate, GenerateOptions, TargetLanguage};

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();

    let mut udl: Option<String> = None;
    let mut out_dir: Option<String> = None;
    let mut format = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--udl" => {
                udl = args.get(i + 1).cloned();
                i += 2;
            }
            "--out-dir" => {
                out_dir = args.get(i + 1).cloned();
                i += 2;
            }
            "--format" => {
                format = true;
                i += 1;
            }
            other => {
                eprintln!("sidekick-bindgen: unknown argument `{other}`");
                std::process::exit(2);
            }
        }
    }

    let Some(udl) = udl else {
        eprintln!("sidekick-bindgen: missing --udl <path>");
        std::process::exit(2);
    };
    let Some(out_dir) = out_dir else {
        eprintln!("sidekick-bindgen: missing --out-dir <path>");
        std::process::exit(2);
    };

    let options = GenerateOptions {
        languages: vec![TargetLanguage::Kotlin],
        // String is valid UTF-8 by construction, so these conversions
        // are infallible.
        source: Utf8PathBuf::from(udl),
        out_dir: Utf8PathBuf::from(out_dir),
        format,
        ..Default::default()
    };

    if let Err(e) = generate(options) {
        eprintln!("sidekick-bindgen: {e:?}");
        std::process::exit(1);
    }
}