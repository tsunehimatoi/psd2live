//! Clean-room unified host layer for loading Cubism `.moc3` and `.model3.json` bundles into `p2lrt`
//! when the user supplies an official `Live2DCubismCore` library.
//!
//! No proprietary SDK source, headers or binaries are included here; all Core bindings are resolved
//! against the public C ABI of a user-installed `Live2DCubismCore` library (or `globalThis.Live2DCubismCore`
//! in WebAssembly via `p2l.js`).

pub mod archive;
pub mod core;
pub mod json;
pub mod loader;
#[cfg(any(target_arch = "wasm32", test))]
pub mod wasm_core;

pub use core::{core_version, set_core_library};
pub use loader::{is_cubism_bytes, load_bytes, load_file, CubismInstance, CubismModelData};

#[cfg(test)]
mod tests;
