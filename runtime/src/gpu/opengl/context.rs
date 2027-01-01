//! Platform current-context OpenGL / OpenGL ES symbol auto-loaders.

use super::OpenGlBackend;
use std::ffi::{c_char, c_void};
#[cfg(all(unix, not(any(target_os = "macos", target_os = "ios"))))]
use std::ffi::CStr;
#[cfg(any(
    target_os = "windows",
    all(unix, not(any(target_os = "macos", target_os = "ios")))
))]
use std::ptr;

impl OpenGlBackend {
    /// Creates an OpenGL 3.3 Core (`is_gles == false`) or OpenGL ES 3.0 (`is_gles == true`)
    /// backend using the currently bound GL context and the host platform's already-loaded GL symbol
    /// resolver (WGL on Windows, GLX/EGL/RTLD_DEFAULT on Linux/Unix — never loading libraries from CWD).
    pub fn new_current(is_gles: bool) -> Result<Self, String> {
        #[cfg(target_os = "windows")]
        {
            type HMODULE = *mut c_void;
            type WglGetProcAddressFn = unsafe extern "system" fn(*const c_char) -> *const c_void;
            #[link(name = "kernel32")]
            extern "system" {
                fn GetModuleHandleA(module_name: *const c_char) -> HMODULE;
                fn GetProcAddress(module: HMODULE, proc_name: *const c_char) -> *mut c_void;
            }
            struct WinCurrentLoader {
                primary_mod: HMODULE,
                secondary_mod: HMODULE,
                get_proc: Option<WglGetProcAddressFn>,
            }
            unsafe extern "C" fn win_loader(sym: *const c_char, user: *mut c_void) -> *const c_void {
                let ctx = &*(user as *const WinCurrentLoader);
                if let Some(gp) = ctx.get_proc {
                    let p = gp(sym);
                    let addr = p as usize;
                    if addr != 0 && addr != 1 && addr != 2 && addr != 3 && addr != usize::MAX {
                        return p;
                    }
                }
                if !ctx.primary_mod.is_null() {
                    let p = GetProcAddress(ctx.primary_mod, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                if !ctx.secondary_mod.is_null() {
                    let p = GetProcAddress(ctx.secondary_mod, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                ptr::null()
            }
            let (primary_mod, secondary_mod, get_proc) = unsafe {
                if is_gles {
                    let egl = GetModuleHandleA(c"libEGL.dll".as_ptr());
                    let gles = GetModuleHandleA(c"libGLESv2.dll".as_ptr());
                    if !egl.is_null() || !gles.is_null() {
                        let gp_raw = if !egl.is_null() {
                            GetProcAddress(egl, c"eglGetProcAddress".as_ptr())
                        } else {
                            ptr::null_mut()
                        };
                        let gp = if gp_raw.is_null() {
                            None
                        } else {
                            Some(std::mem::transmute::<*mut c_void, WglGetProcAddressFn>(gp_raw))
                        };
                        (gles, egl, gp)
                    } else {
                        let opengl32 = GetModuleHandleA(c"opengl32.dll".as_ptr());
                        if opengl32.is_null() {
                            return Err("Neither libEGL.dll/libGLESv2.dll nor opengl32.dll is loaded in the current process".to_string());
                        }
                        let wgl_raw = GetProcAddress(opengl32, c"wglGetProcAddress".as_ptr());
                        let gp = (!wgl_raw.is_null())
                            .then(|| std::mem::transmute::<*mut c_void, WglGetProcAddressFn>(wgl_raw));
                        (opengl32, ptr::null_mut(), gp)
                    }
                } else {
                    let opengl32 = GetModuleHandleA(c"opengl32.dll".as_ptr());
                    if opengl32.is_null() {
                        return Err("opengl32.dll is not loaded in the current process".to_string());
                    }
                    let wgl_raw = GetProcAddress(opengl32, c"wglGetProcAddress".as_ptr());
                    let gp = (!wgl_raw.is_null())
                        .then(|| std::mem::transmute::<*mut c_void, WglGetProcAddressFn>(wgl_raw));
                    (opengl32, ptr::null_mut(), gp)
                }
            };
            let mut state = WinCurrentLoader {
                primary_mod,
                secondary_mod,
                get_proc,
            };
            Self::new(Some(win_loader), (&mut state as *mut WinCurrentLoader).cast(), is_gles)
        }
        #[cfg(target_os = "macos")]
        {
            const RTLD_LAZY: i32 = 1;
            const RTLD_NOLOAD: i32 = 16;
            extern "C" {
                fn dlopen(filename: *const c_char, flags: i32) -> *mut c_void;
                fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
                fn dlclose(handle: *mut c_void) -> i32;
            }
            unsafe extern "C" fn macos_loader(sym: *const c_char, user: *mut c_void) -> *const c_void {
                let handle = user;
                if !handle.is_null() {
                    let p = dlsym(handle, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                dlsym((-2isize) as *mut c_void, sym) as *const c_void
            }
            unsafe {
                let h = dlopen(
                    c"/System/Library/Frameworks/OpenGL.framework/OpenGL".as_ptr(),
                    RTLD_LAZY | RTLD_NOLOAD,
                );
                let result = Self::new(Some(macos_loader), h, is_gles);
                if !h.is_null() {
                    dlclose(h);
                }
                result
            }
        }
        #[cfg(all(unix, not(any(target_os = "macos", target_os = "ios"))))]
        {
            type GlxOrEglGetProcFn = unsafe extern "C" fn(*const c_char) -> *const c_void;
            type CurrentCtxFn = unsafe extern "C" fn() -> *mut c_void;
            const RTLD_LAZY: i32 = 1;
            #[cfg(all(
                any(target_os = "linux", target_os = "android", target_env = "ohos"),
                not(target_env = "musl")
            ))]
            const RTLD_NOLOAD: i32 = 4;
            #[cfg(not(all(
                any(target_os = "linux", target_os = "android", target_env = "ohos"),
                not(target_env = "musl")
            )))]
            const RTLD_NOLOAD: i32 = 0;
            #[cfg(all(target_os = "android", target_pointer_width = "32"))]
            const RTLD_DEFAULT: *mut c_void = (-1isize) as *mut c_void;
            #[cfg(not(all(target_os = "android", target_pointer_width = "32")))]
            const RTLD_DEFAULT: *mut c_void = ptr::null_mut();
            #[cfg_attr(
                all(
                    any(target_os = "linux", target_os = "android", target_env = "ohos"),
                    not(target_env = "musl")
                ),
                link(name = "dl")
            )]
            extern "C" {
                fn dlopen(filename: *const c_char, flags: i32) -> *mut c_void;
                fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
                fn dlclose(handle: *mut c_void) -> i32;
            }
            struct UnixCurrentLoader {
                get_proc: Option<GlxOrEglGetProcFn>,
                core_handle: *mut c_void,
                loader_handle: *mut c_void,
            }
            unsafe extern "C" fn unix_loader(sym: *const c_char, user: *mut c_void) -> *const c_void {
                let ctx = &*(user as *const UnixCurrentLoader);
                if let Some(gp) = ctx.get_proc {
                    let p = gp(sym);
                    if !p.is_null() {
                        return p;
                    }
                }
                if !ctx.core_handle.is_null() {
                    let p = dlsym(ctx.core_handle, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                if !ctx.loader_handle.is_null() {
                    let p = dlsym(ctx.loader_handle, sym);
                    if !p.is_null() {
                        return p as *const c_void;
                    }
                }
                dlsym(RTLD_DEFAULT, sym) as *const c_void
            }
            unsafe {
                let mut loader_handle: *mut c_void = ptr::null_mut();
                let mut core_handle: *mut c_void = ptr::null_mut();

                // Detect whether the calling thread currently holds an active EGL or GLX context so
                // Wayland desktop-GL (EGL) contexts do not mistakenly resolve via GLX.
                let prefer_egl = if is_gles {
                    true
                } else {
                    let egl_cur = dlsym(RTLD_DEFAULT, c"eglGetCurrentContext".as_ptr());
                    let glx_cur = dlsym(RTLD_DEFAULT, c"glXGetCurrentContext".as_ptr());
                    let has_egl = !egl_cur.is_null()
                        && !std::mem::transmute::<*mut c_void, CurrentCtxFn>(egl_cur)().is_null();
                    let has_glx = !glx_cur.is_null()
                        && !std::mem::transmute::<*mut c_void, CurrentCtxFn>(glx_cur)().is_null();
                    has_egl && !has_glx
                };

                let resolve_in = |handle: *mut c_void| -> Option<GlxOrEglGetProcFn> {
                    let names: &[&CStr] = if prefer_egl {
                        &[c"eglGetProcAddress", c"glXGetProcAddressARB", c"glXGetProcAddress"]
                    } else {
                        &[c"glXGetProcAddressARB", c"glXGetProcAddress", c"eglGetProcAddress"]
                    };
                    for name in names {
                        let p = dlsym(handle, name.as_ptr());
                        if !p.is_null() {
                            return Some(std::mem::transmute::<*mut c_void, GlxOrEglGetProcFn>(p));
                        }
                    }
                    None
                };
                let mut get_proc = resolve_in(RTLD_DEFAULT);
                if get_proc.is_none() && RTLD_NOLOAD != 0 {
                    let candidates: &[&CStr] = if prefer_egl {
                        &[c"libEGL.so.1", c"libEGL.so", c"libGLESv3.so", c"libGLESv2.so.2", c"libGLESv2.so", c"libGL.so.1"]
                    } else {
                        &[c"libGL.so.1", c"libGLX.so.0", c"libEGL.so.1", c"libEGL.so"]
                    };
                    for lib in candidates {
                        let h = dlopen(lib.as_ptr(), RTLD_LAZY | RTLD_NOLOAD);
                        if !h.is_null() {
                            if let Some(gp) = resolve_in(h) {
                                get_proc = Some(gp);
                                loader_handle = h;
                                break;
                            }
                            dlclose(h);
                        }
                    }
                }
                // Open already-loaded core GL/GLES library so core functions resolve even when
                // eglGetProcAddress lacks EGL_KHR_get_all_proc_addresses.
                if RTLD_NOLOAD != 0 {
                    let core_candidates: &[&CStr] = if is_gles {
                        &[c"libGLESv3.so", c"libGLESv2.so.2", c"libGLESv2.so", c"libGL.so.1"]
                    } else {
                        &[c"libOpenGL.so.0", c"libGL.so.1", c"libGL.so"]
                    };
                    for lib in core_candidates {
                        let h = dlopen(lib.as_ptr(), RTLD_LAZY | RTLD_NOLOAD);
                        if !h.is_null() {
                            core_handle = h;
                            break;
                        }
                    }
                }
                let mut state = UnixCurrentLoader {
                    get_proc,
                    core_handle,
                    loader_handle,
                };
                let result = Self::new(
                    Some(unix_loader),
                    (&mut state as *mut UnixCurrentLoader).cast(),
                    is_gles,
                );
                if !core_handle.is_null() {
                    dlclose(core_handle);
                }
                if !loader_handle.is_null() {
                    dlclose(loader_handle);
                }
                result
            }
        }
        #[cfg(not(any(
            target_os = "windows",
            target_os = "macos",
            all(unix, not(any(target_os = "macos", target_os = "ios")))
        )))]
        {
            let _ = is_gles;
            Err("Current-context OpenGL auto-loader is not supported on this target".to_string())
        }
    }
}
