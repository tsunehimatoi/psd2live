//! Build script for `p2l-runtime`.
//!
//! By default, `p2l-runtime` compiles as a pure `.p2lrt` runtime omitting the `.moc3` host layer completely.
//! When `--features cubism-host` is enabled, the clean-room host layer is compiled and dynamically loads a
//! user-installed `Live2DCubismCore` shared library at runtime when a `.moc3` / `.model3.json` model is opened.
//! When `--features cubism-sdk` is enabled, this script links directly against a user-downloaded
//! `CubismSdkForNative` specified via `CUBISM_SDK_ROOT` (or `CUBISM_CORE_LIBRARY`).

use std::env;
use std::path::{Path, PathBuf};

fn main() {
    println!("cargo:rustc-check-cfg=cfg(p2l_linked_cubism_core)");
    println!("cargo:rerun-if-env-changed=CUBISM_SDK_ROOT");
    println!("cargo:rerun-if-env-changed=CUBISM_SDK_PATH");
    println!("cargo:rerun-if-env-changed=CUBISM_CORE_LIBRARY");
    println!("cargo:rerun-if-env-changed=CUBISM_SDK_LINK");

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_default();

    // Native OS graphics libraries for `runtime/src/gpu/` (Metal on macOS, Direct3D 12 on Windows).
    match target_os.as_str() {
        "macos" => {
            println!("cargo:rustc-link-lib=framework=Metal");
            println!("cargo:rustc-link-lib=framework=Foundation");
            println!("cargo:rustc-link-lib=framework=QuartzCore");
            println!("cargo:rustc-link-lib=dylib=objc");
        }
        "windows" => {
            println!("cargo:rustc-link-lib=dylib=d3d12");
            println!("cargo:rustc-link-lib=dylib=dxgi");
            println!("cargo:rustc-link-lib=dylib=user32");
            println!("cargo:rustc-link-lib=dylib=kernel32");
        }
        _ => {}
    }

    if env::var_os("CARGO_FEATURE_CUBISM_SDK").is_none() {
        return;
    }

    let link_pref = env::var("CUBISM_SDK_LINK").unwrap_or_else(|_| "auto".to_string());

    if let Some(explicit) = env::var_os("CUBISM_CORE_LIBRARY").map(PathBuf::from) {
        if explicit.is_file() {
            emit_library_file(&explicit, &target_os, &link_pref);
            println!("cargo:rustc-cfg=p2l_linked_cubism_core");
            return;
        }
    }

    let sdk_root = env::var_os("CUBISM_SDK_ROOT")
        .or_else(|| env::var_os("CUBISM_SDK_PATH"))
        .map(PathBuf::from)
        .or_else(|| {
            let local = PathBuf::from(env::var_os("CARGO_MANIFEST_DIR")?).join(".cubism-sdk");
            local.exists().then_some(local)
        });

    let Some(root) = sdk_root else {
        panic!(
            "Feature `cubism-sdk` requires a user-downloaded Live2D Cubism SDK for Native.\n\
             1. Download the official SDK from https://www.live2d.com/download/cubism-sdk/download-native/\n\
             2. Run `./install_external_sdk.sh /path/to/sdk.zip` (or set `CUBISM_SDK_ROOT=/path/to/extracted-sdk`)\n\
             (Tip: use `--features cubism-host` for runtime dynamic loading without compile-time SDK linking, or build with default features for a pure .p2lrt runtime.)"
        );
    };

    let Some(found) = find_core_in_sdk(&root, &target_os, &target_arch, &link_pref) else {
        panic!(
            "Could not locate a matching Live2DCubismCore library for {target_os}/{target_arch} under `{}`.\n\
             Set `CUBISM_CORE_LIBRARY` directly to the library file or verify your `CUBISM_SDK_ROOT`.",
            root.display()
        );
    };

    emit_library_file(&found, &target_os, &link_pref);
    println!("cargo:rustc-cfg=p2l_linked_cubism_core");
}

fn emit_library_file(file: &Path, target_os: &str, link_pref: &str) {
    let dir = file.parent().expect("library file has a parent directory");
    println!("cargo:rustc-link-search=native={}", dir.display());
    let ext = file.extension().and_then(|e| e.to_str()).unwrap_or("");
    let is_static = match link_pref {
        "static" => true,
        "dylib" | "shared" => false,
        _ => ext == "a" || (target_os == "windows" && !dir.to_string_lossy().contains("/dll/") && !dir.to_string_lossy().contains("\\dll\\") && !dir.join("Live2DCubismCore.dll").exists()),
    };
    let stem = file
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Live2DCubismCore");
    let link_name = if target_os != "windows" {
        stem.strip_prefix("lib").unwrap_or(stem)
    } else {
        stem
    };
    println!("cargo:rustc-link-lib={}={}", if is_static { "static" } else { "dylib" }, link_name);
}

fn find_core_in_sdk(root: &Path, target_os: &str, target_arch: &str, link_pref: &str) -> Option<PathBuf> {
    let core_lib = if root.join("Core").join("lib").is_dir() {
        root.join("Core").join("lib")
    } else if root.join("lib").is_dir() {
        root.join("lib")
    } else {
        root.to_path_buf()
    };

    let prefer_static = link_pref == "static";
    let mut candidates: Vec<PathBuf> = Vec::new();
    match target_os {
        "linux" => {
            let arch = match target_arch {
                "x86_64" => "x86_64",
                "aarch64" => "arm64",
                other => other,
            };
            if prefer_static {
                candidates.push(core_lib.join("linux").join(arch).join("libLive2DCubismCore.a"));
                candidates.push(core_lib.join("experimental").join("linux").join(arch).join("libLive2DCubismCore.a"));
            }
            candidates.push(core_lib.join("linux").join(arch).join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("experimental").join("linux").join(arch).join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("linux").join(arch).join("libLive2DCubismCore.a"));
            candidates.push(core_lib.join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("libLive2DCubismCore.a"));
        }
        "macos" => {
            let arch = match target_arch {
                "aarch64" => "arm64",
                "x86_64" => "x86_64",
                other => other,
            };
            if prefer_static {
                candidates.push(core_lib.join("macos").join(arch).join("libLive2DCubismCore.a"));
                candidates.push(core_lib.join("macos").join("universal").join("libLive2DCubismCore.a"));
                candidates.push(core_lib.join("macos").join("libLive2DCubismCore.a"));
            }
            candidates.push(core_lib.join("macos").join(arch).join("libLive2DCubismCore.dylib"));
            candidates.push(core_lib.join("macos").join("universal").join("libLive2DCubismCore.dylib"));
            candidates.push(core_lib.join("macos").join("libLive2DCubismCore.dylib"));
            candidates.push(core_lib.join("macos").join(arch).join("libLive2DCubismCore.a"));
            candidates.push(core_lib.join("macos").join("universal").join("libLive2DCubismCore.a"));
            candidates.push(core_lib.join("libLive2DCubismCore.dylib"));
            candidates.push(core_lib.join("libLive2DCubismCore.a"));
        }
        "windows" => {
            let arch = if target_arch == "x86" { "x86" } else { "x86_64" };
            for msvc in ["143", "142", "141"] {
                if !prefer_static {
                    candidates.push(core_lib.join("windows").join(arch).join(msvc).join("dll").join("Live2DCubismCore_MD.lib"));
                    candidates.push(core_lib.join("windows").join(arch).join(msvc).join("dll").join("Live2DCubismCore.lib"));
                }
                candidates.push(core_lib.join("windows").join(arch).join(msvc).join("Live2DCubismCore_MD.lib"));
                candidates.push(core_lib.join("windows").join(arch).join(msvc).join("Live2DCubismCore_MT.lib"));
            }
            candidates.push(core_lib.join("Live2DCubismCore.lib"));
        }
        _ => {}
    }
    candidates.into_iter().find(|p| p.is_file())
}
