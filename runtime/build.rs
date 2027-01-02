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
    println!("cargo:rustc-check-cfg=cfg(p2l_precompiled_d3d12_shaders)");
    println!("cargo:rustc-check-cfg=cfg(p2l_precompiled_metal_shaders)");
    println!("cargo:rustc-check-cfg=cfg(p2l_has_gpu_backend)");
    println!("cargo:rerun-if-changed=src/gpu/p2l_d3d12.hlsl");
    println!("cargo:rerun-if-changed=src/gpu/p2l_metal.metal");
    println!("cargo:rerun-if-env-changed=CUBISM_SDK_ROOT");
    println!("cargo:rerun-if-env-changed=CUBISM_SDK_PATH");
    println!("cargo:rerun-if-env-changed=CUBISM_CORE_LIBRARY");
    println!("cargo:rerun-if-env-changed=CUBISM_SDK_LINK");
    println!("cargo:rerun-if-env-changed=MACOSX_DEPLOYMENT_TARGET");
    println!("cargo:rerun-if-env-changed=IPHONEOS_DEPLOYMENT_TARGET");

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_default();
    let target_env = env::var("CARGO_CFG_TARGET_ENV").unwrap_or_default();
    let target_abi = env::var("CARGO_CFG_TARGET_ABI").unwrap_or_default();

    let has_gpu_backend = env::var_os("CARGO_FEATURE_GPU_SOFTWARE").is_some()
        || (env::var_os("CARGO_FEATURE_GPU_METAL").is_some()
            && matches!(target_os.as_str(), "macos" | "ios"))
        || (env::var_os("CARGO_FEATURE_GPU_D3D12").is_some() && target_os == "windows")
        || (env::var_os("CARGO_FEATURE_GPU_D3D11").is_some() && target_os == "windows")
        || (env::var_os("CARGO_FEATURE_GPU_OPENGL").is_some() && target_arch != "wasm32")
        || (env::var_os("CARGO_FEATURE_GPU_VULKAN").is_some() && target_arch != "wasm32");
    if has_gpu_backend {
        println!("cargo:rustc-cfg=p2l_has_gpu_backend");
    }

    // Native OS graphics libraries for `runtime/src/gpu/` (Metal on macOS/iOS when `gpu-metal` is
    // enabled, Direct3D 12 on Windows when `gpu-d3d12` is enabled; Direct3D 11, OpenGL/GLES, and
    // Vulkan are loaded dynamically via their OS loaders).
    match target_os.as_str() {
        "macos" | "ios" => {
            if env::var_os("CARGO_FEATURE_GPU_METAL").is_some() {
                println!("cargo:rustc-link-lib=framework=Metal");
                println!("cargo:rustc-link-lib=framework=Foundation");
                println!("cargo:rustc-link-lib=framework=QuartzCore");
                println!("cargo:rustc-link-lib=dylib=objc");
                #[cfg(target_os = "macos")]
                {
                    let sdk = if target_os == "ios" {
                        if target_abi == "sim" || target_arch == "x86_64" {
                            "iphonesimulator"
                        } else {
                            "iphoneos"
                        }
                    } else {
                        "macosx"
                    };
                    if precompile_metal_shaders(sdk) {
                        println!("cargo:rustc-cfg=p2l_precompiled_metal_shaders");
                    }
                }
            }
        }
        "windows" => {
            println!("cargo:rustc-link-lib=dylib=kernel32");
            let d3d12 = env::var_os("CARGO_FEATURE_GPU_D3D12").is_some();
            if d3d12 {
                println!("cargo:rustc-link-lib=dylib=d3d12");
                println!("cargo:rustc-link-lib=dylib=dxgi");
            }
            // Direct3D 11 draws with the same shaders, so they are compiled for either.
            #[cfg(target_os = "windows")]
            if (d3d12 || env::var_os("CARGO_FEATURE_GPU_D3D11").is_some()) && precompile_d3d12_shaders() {
                println!("cargo:rustc-cfg=p2l_precompiled_d3d12_shaders");
            }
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

    let Some(found) = find_core_in_sdk(&root, &target_os, &target_arch, &target_env, &target_abi, &link_pref) else {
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

fn find_core_in_sdk(
    root: &Path,
    target_os: &str,
    target_arch: &str,
    target_env: &str,
    target_abi: &str,
    link_pref: &str,
) -> Option<PathBuf> {
    let core_lib = if root.join("Core").join("lib").is_dir() {
        root.join("Core").join("lib")
    } else if root.join("lib").is_dir() {
        root.join("lib")
    } else {
        root.to_path_buf()
    };

    let prefer_static = link_pref == "static";
    let mut candidates: Vec<PathBuf> = Vec::new();
    let effective_os = if target_env == "ohos" { "ohos" } else { target_os };
    match effective_os {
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
        "android" => {
            let abi = match target_arch {
                "aarch64" => "arm64-v8a",
                "arm" => "armeabi-v7a",
                "x86_64" => "x86_64",
                "x86" => "x86",
                other => other,
            };
            if prefer_static {
                candidates.push(core_lib.join("android").join(abi).join("libLive2DCubismCore.a"));
            }
            candidates.push(core_lib.join("android").join(abi).join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("android").join(abi).join("libLive2DCubismCore.a"));
            candidates.push(core_lib.join(abi).join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("libLive2DCubismCore.a"));
        }
        "ohos" => {
            let abi = match target_arch {
                "aarch64" => "arm64-v8a",
                "x86_64" => "x86_64",
                "arm" => "armeabi-v7a",
                other => other,
            };
            if prefer_static {
                candidates.push(core_lib.join("ohos").join(abi).join("libLive2DCubismCore.a"));
            }
            candidates.push(core_lib.join("ohos").join(abi).join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("ohos").join(abi).join("libLive2DCubismCore.a"));
            candidates.push(core_lib.join(abi).join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("libLive2DCubismCore.so"));
            candidates.push(core_lib.join("libLive2DCubismCore.a"));
        }
        "ios" => {
            let arch = match target_arch {
                "aarch64" => "arm64",
                "x86_64" => "x86_64",
                other => other,
            };
            let release_dirs = if target_abi == "sim" || target_arch == "x86_64" {
                ["Release-iphonesimulator", "Release-iphoneos"]
            } else {
                ["Release-iphoneos", "Release-iphonesimulator"]
            };
            candidates.push(core_lib.join("ios").join(arch).join("libLive2DCubismCore.a"));
            for rel in release_dirs {
                candidates.push(core_lib.join("ios").join(rel).join("libLive2DCubismCore.a"));
            }
            candidates.push(core_lib.join("ios").join("universal").join("libLive2DCubismCore.a"));
            candidates.push(core_lib.join("ios").join("libLive2DCubismCore.a"));
            if !prefer_static {
                candidates.push(core_lib.join("ios").join(arch).join("libLive2DCubismCore.dylib"));
                candidates.push(core_lib.join("ios").join("libLive2DCubismCore.dylib"));
            }
            candidates.push(core_lib.join("libLive2DCubismCore.a"));
            candidates.push(core_lib.join("libLive2DCubismCore.dylib"));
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
            let arch = match target_arch {
                "x86" => "x86",
                "aarch64" => "arm64",
                _ => "x86_64",
            };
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

#[cfg(target_os = "windows")]
fn precompile_d3d12_shaders() -> bool {
    use std::ffi::{c_char, c_void, CStr};
    use std::fs;
    use std::ptr;

    const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

    #[link(name = "kernel32")]
    extern "system" {
        fn LoadLibraryExA(name: *const c_char, file: *mut c_void, flags: u32) -> *mut c_void;
        fn GetProcAddress(module: *mut c_void, proc_name: *const c_char) -> *mut c_void;
    }

    type D3DCompileFn = unsafe extern "system" fn(
        *const c_void,
        usize,
        *const c_char,
        *const c_void,
        *const c_void,
        *const c_char,
        *const c_char,
        u32,
        u32,
        *mut *mut c_void,
        *mut *mut c_void,
    ) -> i32;

    let Ok(out_dir) = env::var("OUT_DIR") else { return false };
    let Ok(manifest_dir) = env::var("CARGO_MANIFEST_DIR") else { return false };
    let hlsl_path = PathBuf::from(&manifest_dir).join("src/gpu/p2l_d3d12.hlsl");
    let Ok(src) = fs::read(&hlsl_path) else { return false };

    let entries: &[(&CStr, &CStr, &str)] = &[
        (c"p2l_mesh_vs", c"vs_5_0", "p2l_mesh_vs.dxbc"),
        (c"p2l_mesh_fs", c"ps_5_0", "p2l_mesh_fs.dxbc"),
        (c"p2l_fullscreen_vs", c"vs_5_0", "p2l_fullscreen_vs.dxbc"),
        (c"p2l_composite_fs", c"ps_5_0", "p2l_composite_fs.dxbc"),
        (c"p2l_downsample_fs", c"ps_5_0", "p2l_downsample_fs.dxbc"),
    ];

    unsafe {
        let d3dc = LoadLibraryExA(
            c"d3dcompiler_47.dll".as_ptr(),
            ptr::null_mut(),
            LOAD_LIBRARY_SEARCH_SYSTEM32,
        );
        if d3dc.is_null() {
            return false;
        }
        let proc = GetProcAddress(d3dc, c"D3DCompile".as_ptr());
        if proc.is_null() {
            return false;
        }
        let compile: D3DCompileFn = std::mem::transmute(proc);

        for &(entry, profile, filename) in entries {
            let mut code_blob: *mut c_void = ptr::null_mut();
            let mut err_blob: *mut c_void = ptr::null_mut();
            let hr = compile(
                src.as_ptr() as *const c_void,
                src.len(),
                c"p2l_d3d12.hlsl".as_ptr(),
                ptr::null(),
                ptr::null(),
                entry.as_ptr(),
                profile.as_ptr(),
                1 << 15, // D3DCOMPILE_OPTIMIZATION_LEVEL3
                0,
                &mut code_blob,
                &mut err_blob,
            );
            if !err_blob.is_null() {
                let vt = *(err_blob as *const *const *const c_void);
                let release: unsafe extern "system" fn(*mut c_void) -> u32 = std::mem::transmute(*vt.add(2));
                release(err_blob);
            }
            if hr < 0 || code_blob.is_null() {
                return false;
            }
            let vt = *(code_blob as *const *const *const c_void);
            let get_ptr: unsafe extern "system" fn(*mut c_void) -> *const c_void = std::mem::transmute(*vt.add(3));
            let get_size: unsafe extern "system" fn(*mut c_void) -> usize = std::mem::transmute(*vt.add(4));
            let release: unsafe extern "system" fn(*mut c_void) -> u32 = std::mem::transmute(*vt.add(2));
            let p = get_ptr(code_blob) as *const u8;
            let n = get_size(code_blob);
            let bytes = std::slice::from_raw_parts(p, n);
            let out_path = PathBuf::from(&out_dir).join(filename);
            if fs::write(&out_path, bytes).is_err() {
                release(code_blob);
                return false;
            }
            release(code_blob);
        }
    }
    true
}

#[cfg(target_os = "macos")]
fn precompile_metal_shaders(sdk: &str) -> bool {
    use std::process::Command;

    let Ok(out_dir) = env::var("OUT_DIR") else { return false };
    let Ok(manifest_dir) = env::var("CARGO_MANIFEST_DIR") else { return false };
    let metal_src = PathBuf::from(&manifest_dir).join("src/gpu/p2l_metal.metal");
    let air_path = PathBuf::from(&out_dir).join("p2l_metal.air");
    let lib_path = PathBuf::from(&out_dir).join("p2l_metal.metallib");

    let min_ver_flag = match sdk {
        "iphoneos" => {
            let ver = env::var("IPHONEOS_DEPLOYMENT_TARGET").unwrap_or_else(|_| "14.0".to_string());
            format!("-mios-version-min={ver}")
        }
        "iphonesimulator" => {
            let ver = env::var("IPHONEOS_DEPLOYMENT_TARGET").unwrap_or_else(|_| "14.0".to_string());
            format!("-mios-simulator-version-min={ver}")
        }
        _ => {
            let ver = env::var("MACOSX_DEPLOYMENT_TARGET").unwrap_or_else(|_| "13.0".to_string());
            format!("-mmacosx-version-min={ver}")
        }
    };

    let ok_air = Command::new("xcrun")
        .args(["-sdk", sdk, "metal", "-O2", &min_ver_flag, "-c"])
        .arg(&metal_src)
        .arg("-o")
        .arg(&air_path)
        .status()
        .map(|s| s.success())
        .unwrap_or(false);
    if !ok_air {
        return false;
    }

    Command::new("xcrun")
        .args(["-sdk", sdk, "metallib"])
        .arg(&air_path)
        .arg("-o")
        .arg(&lib_path)
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}
