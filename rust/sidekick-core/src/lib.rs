uniffi::include_scaffolding!("sidekick");

/// Smoke-test function: proves the Rust -> Kotlin FFI pipeline end to end.
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}
