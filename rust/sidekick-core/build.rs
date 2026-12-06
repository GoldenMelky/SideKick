fn main() {
    // Generates <namespace>.uniffi.rs scaffolding under target/ from the UDL file.
    uniffi::generate_scaffolding("src/sidekick.udl").unwrap();
}
