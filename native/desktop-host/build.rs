//! Build script for `psd2live-desktop-host`.
//!
//! Links native platform graphics libraries (Direct3D 12 / DXGI on Windows, Metal / Foundation /
//! QuartzCore / Objective-C on macOS; OpenGL on Linux is loaded dynamically via `dlopen`/`dlsym`
//! with zero compile-time link dependencies) and precompiles the overlay HLSL / Metal shaders
//! when building on their respective host OSes.

use std::env;
use std::path::PathBuf;

fn main() {
    println!("cargo:rustc-check-cfg=cfg(p2l_precompiled_d3d12_shaders)");
    println!("cargo:rustc-check-cfg=cfg(p2l_precompiled_metal_shaders)");
    println!("cargo:rerun-if-changed=src/overlay_d3d12.hlsl");
    println!("cargo:rerun-if-changed=src/overlay_metal.metal");
    println!("cargo:rerun-if-env-changed=MACOSX_DEPLOYMENT_TARGET");
    println!("cargo:rerun-if-env-changed=IPHONEOS_DEPLOYMENT_TARGET");

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_default();
    let target_abi = env::var("CARGO_CFG_TARGET_ABI").unwrap_or_default();

    match target_os.as_str() {
        "macos" | "ios" => {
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
            #[cfg(not(target_os = "macos"))]
            let _ = (&target_arch, &target_abi);
        }
        "windows" => {
            println!("cargo:rustc-link-lib=dylib=d3d12");
            println!("cargo:rustc-link-lib=dylib=dxgi");
            println!("cargo:rustc-link-lib=dylib=user32");
            println!("cargo:rustc-link-lib=dylib=kernel32");
            #[cfg(target_os = "windows")]
            if precompile_d3d12_shaders() {
                println!("cargo:rustc-cfg=p2l_precompiled_d3d12_shaders");
            }
        }
        _ => {}
    }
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
    let hlsl_path = PathBuf::from(&manifest_dir).join("src/overlay_d3d12.hlsl");
    let Ok(src) = fs::read(&hlsl_path) else { return false };

    let entries: &[(&CStr, &CStr, &str)] = &[
        (c"p2l_ov_solid_vs", c"vs_5_0", "p2l_ov_solid_vs.dxbc"),
        (c"p2l_ov_solid_fs", c"ps_5_0", "p2l_ov_solid_fs.dxbc"),
        (c"p2l_ov_line_vs", c"vs_5_0", "p2l_ov_line_vs.dxbc"),
        (c"p2l_ov_line_fs", c"ps_5_0", "p2l_ov_line_fs.dxbc"),
        (c"p2l_ov_point_vs", c"vs_5_0", "p2l_ov_point_vs.dxbc"),
        (c"p2l_ov_point_fs", c"ps_5_0", "p2l_ov_point_fs.dxbc"),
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
                c"overlay_d3d12.hlsl".as_ptr(),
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
                let release: unsafe extern "system" fn(*mut c_void) -> u32 =
                    std::mem::transmute(*vt.add(2));
                release(err_blob);
            }
            if hr < 0 || code_blob.is_null() {
                return false;
            }
            let vt = *(code_blob as *const *const *const c_void);
            let get_ptr: unsafe extern "system" fn(*mut c_void) -> *const c_void =
                std::mem::transmute(*vt.add(3));
            let get_size: unsafe extern "system" fn(*mut c_void) -> usize =
                std::mem::transmute(*vt.add(4));
            let release: unsafe extern "system" fn(*mut c_void) -> u32 =
                std::mem::transmute(*vt.add(2));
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
    let metal_src = PathBuf::from(&manifest_dir).join("src/overlay_metal.metal");
    let air_path = PathBuf::from(&out_dir).join("overlay_metal.air");
    let lib_path = PathBuf::from(&out_dir).join("overlay_metal.metallib");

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
