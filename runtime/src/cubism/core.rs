//! Clean-room `Live2DCubismCore` C ABI loader (dynamic shared library or compile-time linked SDK)
//! and 64-byte / 16-byte aligned memory buffers required by `csmReviveMocInPlace` and
//! `csmInitializeModelInPlace`. MIT License.

use std::alloc::{self, Layout};
use std::env;
use std::ffi::{c_char, c_void, CString};
use std::path::{Path, PathBuf};
use std::ptr::{self, NonNull};
use std::sync::{Arc, OnceLock, RwLock};

pub const ALIGN_OF_MOC: usize = 64;
pub const ALIGN_OF_MODEL: usize = 16;

// Constant drawable / offscreen flags from the public Core specification.
pub const CSM_BLEND_ADDITIVE: u8 = 1 << 0;
pub const CSM_BLEND_MULTIPLICATIVE: u8 = 1 << 1;
pub const CSM_IS_DOUBLE_SIDED: u8 = 1 << 2;
pub const CSM_IS_INVERTED_MASK: u8 = 1 << 3;

// Dynamic drawable flags from the public Core specification.
pub const CSM_IS_VISIBLE: u8 = 1 << 0;

/// Owned byte buffer allocated with an exact power-of-two alignment (64B for moc, 16B for model).
pub struct AlignedBuffer {
    ptr: NonNull<u8>,
    len: usize,
    layout: Layout,
}

unsafe impl Send for AlignedBuffer {}
unsafe impl Sync for AlignedBuffer {}

impl AlignedBuffer {
    pub fn zeroed(size: usize, align: usize) -> Result<Self, String> {
        let alloc_size = size.max(align);
        let layout = Layout::from_size_align(alloc_size, align)
            .map_err(|e| format!("Invalid aligned allocation ({size} bytes @ {align}): {e}"))?;
        let raw = unsafe { alloc::alloc_zeroed(layout) };
        let ptr = NonNull::new(raw).ok_or_else(|| format!("Out of memory allocating {alloc_size} bytes"))?;
        Ok(AlignedBuffer { ptr, len: size, layout })
    }

    pub fn from_bytes(bytes: &[u8], align: usize) -> Result<Self, String> {
        let buf = Self::zeroed(bytes.len(), align)?;
        if !bytes.is_empty() {
            unsafe {
                ptr::copy_nonoverlapping(bytes.as_ptr(), buf.as_mut_ptr(), bytes.len());
            }
        }
        Ok(buf)
    }

    pub fn len(&self) -> usize {
        self.len
    }

    pub fn as_ptr(&self) -> *const u8 {
        self.ptr.as_ptr()
    }

    pub fn as_mut_ptr(&self) -> *mut u8 {
        self.ptr.as_ptr()
    }

    pub fn as_slice(&self) -> &[u8] {
        unsafe { std::slice::from_raw_parts(self.ptr.as_ptr(), self.len) }
    }
}

impl Drop for AlignedBuffer {
    fn drop(&mut self) {
        unsafe {
            alloc::dealloc(self.ptr.as_ptr(), self.layout);
        }
    }
}

/// Function pointer table for `Live2DCubismCore` (Cubism 3.0 through 5.3+).
/// Uses `extern "system"` to match `__stdcall` on 32-bit Windows and the C ABI on 64-bit Windows / Unix.
#[allow(non_snake_case)]
pub struct CubismCoreApi {
    _library: Option<DynamicLibrary>,
    pub get_version: unsafe extern "system" fn() -> u32,
    pub get_latest_moc_version: Option<unsafe extern "system" fn() -> u32>,
    pub get_moc_version: Option<unsafe extern "system" fn(*const c_void, u32) -> u32>,
    pub has_moc_consistency: Option<unsafe extern "system" fn(*mut c_void, u32) -> i32>,
    pub revive_moc_in_place: unsafe extern "system" fn(*mut c_void, u32) -> *mut c_void,
    pub get_sizeof_model: unsafe extern "system" fn(*const c_void) -> u32,
    pub initialize_model_in_place: unsafe extern "system" fn(*const c_void, *mut c_void, u32) -> *mut c_void,
    pub update_model: unsafe extern "system" fn(*mut c_void),
    pub read_canvas_info: unsafe extern "system" fn(*const c_void, *mut [f32; 2], *mut [f32; 2], *mut f32),

    // Parameters
    pub get_parameter_count: unsafe extern "system" fn(*const c_void) -> i32,
    pub get_parameter_ids: unsafe extern "system" fn(*const c_void) -> *const *const c_char,
    pub get_parameter_types: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_parameter_minimum_values: unsafe extern "system" fn(*const c_void) -> *const f32,
    pub get_parameter_maximum_values: unsafe extern "system" fn(*const c_void) -> *const f32,
    pub get_parameter_default_values: unsafe extern "system" fn(*const c_void) -> *const f32,
    pub get_parameter_values: unsafe extern "system" fn(*mut c_void) -> *mut f32,
    pub get_parameter_repeats: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_parameter_key_counts: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_parameter_key_values: Option<unsafe extern "system" fn(*const c_void) -> *const *const f32>,

    // Parts
    pub get_part_count: unsafe extern "system" fn(*const c_void) -> i32,
    pub get_part_ids: unsafe extern "system" fn(*const c_void) -> *const *const c_char,
    pub get_part_opacities: unsafe extern "system" fn(*mut c_void) -> *mut f32,
    pub get_part_parent_part_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_part_offscreen_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,

    // Drawables
    pub get_drawable_count: unsafe extern "system" fn(*const c_void) -> i32,
    pub get_drawable_ids: unsafe extern "system" fn(*const c_void) -> *const *const c_char,
    pub get_drawable_constant_flags: unsafe extern "system" fn(*const c_void) -> *const u8,
    pub get_drawable_dynamic_flags: unsafe extern "system" fn(*const c_void) -> *const u8,
    pub get_drawable_texture_indices: unsafe extern "system" fn(*const c_void) -> *const i32,
    pub get_drawable_draw_orders: unsafe extern "system" fn(*const c_void) -> *const i32,
    /// Core <= 5.2 exports `csmGetDrawableRenderOrders`; Core >= 5.3 exports `csmGetRenderOrders`.
    pub get_drawable_render_orders: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_render_orders: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_drawable_opacities: unsafe extern "system" fn(*const c_void) -> *const f32,
    pub get_drawable_mask_counts: unsafe extern "system" fn(*const c_void) -> *const i32,
    pub get_drawable_masks: unsafe extern "system" fn(*const c_void) -> *const *const i32,
    pub get_drawable_vertex_counts: unsafe extern "system" fn(*const c_void) -> *const i32,
    pub get_drawable_vertex_positions: unsafe extern "system" fn(*const c_void) -> *const *const [f32; 2],
    pub get_drawable_vertex_uvs: unsafe extern "system" fn(*const c_void) -> *const *const [f32; 2],
    pub get_drawable_index_counts: unsafe extern "system" fn(*const c_void) -> *const i32,
    pub get_drawable_indices: unsafe extern "system" fn(*const c_void) -> *const *const u16,
    pub get_drawable_multiply_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
    pub get_drawable_screen_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
    pub get_drawable_parent_part_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_drawable_blend_modes: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub reset_drawable_dynamic_flags: unsafe extern "system" fn(*mut c_void),

    // Core 5.3+ Offscreens (isolated part groups)
    pub get_offscreen_count: Option<unsafe extern "system" fn(*const c_void) -> i32>,
    pub get_offscreen_owner_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_offscreen_constant_flags: Option<unsafe extern "system" fn(*const c_void) -> *const u8>,
    pub get_offscreen_blend_modes: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_offscreen_mask_counts: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
    pub get_offscreen_masks: Option<unsafe extern "system" fn(*const c_void) -> *const *const i32>,
    pub get_offscreen_opacities: Option<unsafe extern "system" fn(*const c_void) -> *const f32>,
    pub get_offscreen_multiply_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
    pub get_offscreen_screen_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
}

unsafe impl Send for CubismCoreApi {}
unsafe impl Sync for CubismCoreApi {}

struct DynamicLibrary {
    #[cfg(any(unix, windows))]
    handle: *mut c_void,
}

unsafe impl Send for DynamicLibrary {}
unsafe impl Sync for DynamicLibrary {}

#[cfg(unix)]
mod sys_dl {
    use std::ffi::{c_char, c_int, c_void, CStr, CString};
    use std::path::Path;

    #[cfg(all(target_os = "android", target_pointer_width = "32"))]
    const DLOPEN_FLAGS: c_int = 0; // RTLD_NOW on 32-bit Android Bionic
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const DLOPEN_FLAGS: c_int = 2 | 4; // RTLD_NOW | RTLD_LOCAL (macOS defaults to RTLD_GLOBAL!)
    #[cfg(not(any(
        all(target_os = "android", target_pointer_width = "32"),
        target_os = "macos",
        target_os = "ios"
    )))]
    const DLOPEN_FLAGS: c_int = 2; // RTLD_NOW | RTLD_LOCAL

    #[cfg(all(p2l_linked_cubism_core, target_os = "android", target_pointer_width = "32"))]
    pub const RTLD_DEFAULT_HANDLE: *mut c_void = (-1isize) as *mut c_void;
    #[cfg(all(p2l_linked_cubism_core, any(target_os = "macos", target_os = "ios")))]
    pub const RTLD_DEFAULT_HANDLE: *mut c_void = (-2isize) as *mut c_void;
    #[cfg(all(
        p2l_linked_cubism_core,
        not(any(
            all(target_os = "android", target_pointer_width = "32"),
            target_os = "macos",
            target_os = "ios"
        ))
    ))]
    pub const RTLD_DEFAULT_HANDLE: *mut c_void = std::ptr::null_mut();

    #[cfg_attr(
        all(
            any(target_os = "linux", target_os = "android", target_env = "ohos"),
            not(target_env = "musl")
        ),
        link(name = "dl")
    )]
    extern "C" {
        fn dlopen(filename: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
        fn dlerror() -> *const c_char;
    }

    pub fn open(path: &Path) -> Result<*mut c_void, String> {
        let s = path.to_str().ok_or_else(|| format!("Invalid UTF-8 path: {}", path.display()))?;
        let c = CString::new(s).map_err(|_| "Path contains interior NUL byte".to_string())?;
        unsafe {
            let _ = dlerror();
            let h = dlopen(c.as_ptr(), DLOPEN_FLAGS);
            if h.is_null() {
                let err = dlerror();
                let msg = if err.is_null() {
                    "dlopen returned null".to_string()
                } else {
                    CStr::from_ptr(err).to_string_lossy().into_owned()
                };
                Err(format!("Failed to load `{}`: {msg}", path.display()))
            } else {
                Ok(h)
            }
        }
    }

    pub unsafe fn sym(handle: *mut c_void, name: &str) -> Option<*mut c_void> {
        let c = CString::new(name).ok()?;
        let p = dlsym(handle, c.as_ptr());
        (!p.is_null()).then_some(p)
    }
}

#[cfg(windows)]
mod sys_dl {
    use std::ffi::{c_char, c_void, CString};
    use std::os::windows::ffi::OsStrExt;
    use std::path::Path;

    const LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR: u32 = 0x0000_0100;
    const LOAD_LIBRARY_SEARCH_DEFAULT_DIRS: u32 = 0x0000_1000;

    #[link(name = "kernel32")]
    extern "system" {
        fn LoadLibraryExW(lpLibFileName: *const u16, hFile: *mut c_void, dwFlags: u32) -> *mut c_void;
        fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
        fn GetLastError() -> u32;
    }

    pub fn open(path: &Path) -> Result<*mut c_void, String> {
        let mut wide: Vec<u16> = path.as_os_str().encode_wide().collect();
        wide.push(0);
        let flags = if path.is_absolute() {
            LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS
        } else {
            LOAD_LIBRARY_SEARCH_DEFAULT_DIRS
        };
        unsafe {
            let h = LoadLibraryExW(wide.as_ptr(), std::ptr::null_mut(), flags);
            if h.is_null() {
                Err(format!("Failed to load `{}` (Win32 error {})", path.display(), GetLastError()))
            } else {
                Ok(h)
            }
        }
    }

    pub unsafe fn sym(handle: *mut c_void, name: &str) -> Option<*mut c_void> {
        let c = CString::new(name).ok()?;
        let p = GetProcAddress(handle, c.as_ptr());
        (!p.is_null()).then_some(p)
    }
}

#[cfg(not(any(unix, windows)))]
#[allow(dead_code)]
mod sys_dl {
    use std::ffi::c_void;
    use std::path::Path;

    pub fn open(path: &Path) -> Result<*mut c_void, String> {
        Err(format!("Dynamic loading of `{}` is not supported on this target", path.display()))
    }

    pub unsafe fn sym(_handle: *mut c_void, _name: &str) -> Option<*mut c_void> {
        None
    }
}

impl DynamicLibrary {
    // Kept loaded for process lifetime so models sharing Arc<CubismCoreApi> or background threads never
    // race against dlclose/FreeLibrary.
    fn open(path: &Path) -> Result<Self, String> {
        let handle = sys_dl::open(path)?;
        #[cfg(any(unix, windows))]
        {
            Ok(DynamicLibrary { handle })
        }
        #[cfg(not(any(unix, windows)))]
        {
            let _ = handle;
            Ok(DynamicLibrary {})
        }
    }

    unsafe fn symbol<T: Copy>(&self, name: &str) -> Option<T> {
        #[cfg(any(unix, windows))]
        {
            let ptr = sys_dl::sym(self.handle, name)?;
            Some(ptr::read(&ptr as *const *mut c_void as *const T))
        }
        #[cfg(not(any(unix, windows)))]
        {
            let _ = name;
            None
        }
    }

    unsafe fn required<T: Copy>(&self, name: &str) -> Result<T, String> {
        self.symbol(name)
            .ok_or_else(|| format!("Live2DCubismCore library is missing required C ABI symbol `{name}`"))
    }
}

#[cfg(p2l_linked_cubism_core)]
mod linked {
    use std::ffi::{c_char, c_void};

    extern "system" {
        pub fn csmGetVersion() -> u32;
        pub fn csmReviveMocInPlace(address: *mut c_void, size: u32) -> *mut c_void;
        pub fn csmGetSizeofModel(moc: *const c_void) -> u32;
        pub fn csmInitializeModelInPlace(moc: *const c_void, address: *mut c_void, size: u32) -> *mut c_void;
        pub fn csmUpdateModel(model: *mut c_void);
        pub fn csmReadCanvasInfo(
            model: *const c_void,
            outSizeInPixels: *mut [f32; 2],
            outOriginInPixels: *mut [f32; 2],
            outPixelsPerUnit: *mut f32,
        );
        pub fn csmGetParameterCount(model: *const c_void) -> i32;
        pub fn csmGetParameterIds(model: *const c_void) -> *const *const c_char;
        pub fn csmGetParameterMinimumValues(model: *const c_void) -> *const f32;
        pub fn csmGetParameterMaximumValues(model: *const c_void) -> *const f32;
        pub fn csmGetParameterDefaultValues(model: *const c_void) -> *const f32;
        pub fn csmGetParameterValues(model: *mut c_void) -> *mut f32;
        pub fn csmGetPartCount(model: *const c_void) -> i32;
        pub fn csmGetPartIds(model: *const c_void) -> *const *const c_char;
        pub fn csmGetPartOpacities(model: *mut c_void) -> *mut f32;
        pub fn csmGetDrawableCount(model: *const c_void) -> i32;
        pub fn csmGetDrawableIds(model: *const c_void) -> *const *const c_char;
        pub fn csmGetDrawableConstantFlags(model: *const c_void) -> *const u8;
        pub fn csmGetDrawableDynamicFlags(model: *const c_void) -> *const u8;
        pub fn csmGetDrawableTextureIndices(model: *const c_void) -> *const i32;
        pub fn csmGetDrawableDrawOrders(model: *const c_void) -> *const i32;
        pub fn csmGetDrawableOpacities(model: *const c_void) -> *const f32;
        pub fn csmGetDrawableMaskCounts(model: *const c_void) -> *const i32;
        pub fn csmGetDrawableMasks(model: *const c_void) -> *const *const i32;
        pub fn csmGetDrawableVertexCounts(model: *const c_void) -> *const i32;
        pub fn csmGetDrawableVertexPositions(model: *const c_void) -> *const *const [f32; 2];
        pub fn csmGetDrawableVertexUvs(model: *const c_void) -> *const *const [f32; 2];
        pub fn csmGetDrawableIndexCounts(model: *const c_void) -> *const i32;
        pub fn csmGetDrawableIndices(model: *const c_void) -> *const *const u16;
        pub fn csmResetDrawableDynamicFlags(model: *mut c_void);
    }
}

impl CubismCoreApi {
    pub fn load_dynamic(path: &Path) -> Result<Arc<Self>, String> {
        let lib = DynamicLibrary::open(path)?;
        unsafe {
            let get_drawable_render_orders = lib.symbol("csmGetDrawableRenderOrders");
            let get_render_orders = lib.symbol("csmGetRenderOrders");
            if get_drawable_render_orders.is_none() && get_render_orders.is_none() {
                return Err(format!(
                    "`{}` exports neither `csmGetRenderOrders` nor `csmGetDrawableRenderOrders`",
                    path.display()
                ));
            }
            let api = CubismCoreApi {
                get_version: lib.required("csmGetVersion")?,
                get_latest_moc_version: lib.symbol("csmGetLatestMocVersion"),
                get_moc_version: lib.symbol("csmGetMocVersion"),
                has_moc_consistency: lib.symbol("csmHasMocConsistency"),
                revive_moc_in_place: lib.required("csmReviveMocInPlace")?,
                get_sizeof_model: lib.required("csmGetSizeofModel")?,
                initialize_model_in_place: lib.required("csmInitializeModelInPlace")?,
                update_model: lib.required("csmUpdateModel")?,
                read_canvas_info: lib.required("csmReadCanvasInfo")?,
                get_parameter_count: lib.required("csmGetParameterCount")?,
                get_parameter_ids: lib.required("csmGetParameterIds")?,
                get_parameter_types: lib.symbol("csmGetParameterTypes"),
                get_parameter_minimum_values: lib.required("csmGetParameterMinimumValues")?,
                get_parameter_maximum_values: lib.required("csmGetParameterMaximumValues")?,
                get_parameter_default_values: lib.required("csmGetParameterDefaultValues")?,
                get_parameter_values: lib.required("csmGetParameterValues")?,
                get_parameter_repeats: lib.symbol("csmGetParameterRepeats"),
                get_parameter_key_counts: lib.symbol("csmGetParameterKeyCounts"),
                get_parameter_key_values: lib.symbol("csmGetParameterKeyValues"),
                get_part_count: lib.required("csmGetPartCount")?,
                get_part_ids: lib.required("csmGetPartIds")?,
                get_part_opacities: lib.required("csmGetPartOpacities")?,
                get_part_parent_part_indices: lib.symbol("csmGetPartParentPartIndices"),
                get_part_offscreen_indices: lib.symbol("csmGetPartOffscreenIndices"),
                get_drawable_count: lib.required("csmGetDrawableCount")?,
                get_drawable_ids: lib.required("csmGetDrawableIds")?,
                get_drawable_constant_flags: lib.required("csmGetDrawableConstantFlags")?,
                get_drawable_dynamic_flags: lib.required("csmGetDrawableDynamicFlags")?,
                get_drawable_texture_indices: lib.required("csmGetDrawableTextureIndices")?,
                get_drawable_draw_orders: lib.required("csmGetDrawableDrawOrders")?,
                get_drawable_render_orders,
                get_render_orders,
                get_drawable_opacities: lib.required("csmGetDrawableOpacities")?,
                get_drawable_mask_counts: lib.required("csmGetDrawableMaskCounts")?,
                get_drawable_masks: lib.required("csmGetDrawableMasks")?,
                get_drawable_vertex_counts: lib.required("csmGetDrawableVertexCounts")?,
                get_drawable_vertex_positions: lib.required("csmGetDrawableVertexPositions")?,
                get_drawable_vertex_uvs: lib.required("csmGetDrawableVertexUvs")?,
                get_drawable_index_counts: lib.required("csmGetDrawableIndexCounts")?,
                get_drawable_indices: lib.required("csmGetDrawableIndices")?,
                get_drawable_multiply_colors: lib.symbol("csmGetDrawableMultiplyColors"),
                get_drawable_screen_colors: lib.symbol("csmGetDrawableScreenColors"),
                get_drawable_parent_part_indices: lib.symbol("csmGetDrawableParentPartIndices"),
                get_drawable_blend_modes: lib.symbol("csmGetDrawableBlendModes"),
                reset_drawable_dynamic_flags: lib.required("csmResetDrawableDynamicFlags")?,
                get_offscreen_count: lib.symbol("csmGetOffscreenCount"),
                get_offscreen_owner_indices: lib.symbol("csmGetOffscreenOwnerIndices"),
                get_offscreen_constant_flags: lib.symbol("csmGetOffscreenConstantFlags"),
                get_offscreen_blend_modes: lib.symbol("csmGetOffscreenBlendModes"),
                get_offscreen_mask_counts: lib.symbol("csmGetOffscreenMaskCounts"),
                get_offscreen_masks: lib.symbol("csmGetOffscreenMasks"),
                get_offscreen_opacities: lib.symbol("csmGetOffscreenOpacities"),
                get_offscreen_multiply_colors: lib.symbol("csmGetOffscreenMultiplyColors"),
                get_offscreen_screen_colors: lib.symbol("csmGetOffscreenScreenColors"),
                _library: Some(lib),
            };
            if (api.get_version)() == 0 {
                return Err(format!("`{}` returned csmGetVersion() == 0", path.display()));
            }
            Ok(Arc::new(api))
        }
    }

    pub fn version(&self) -> u32 {
        unsafe { (self.get_version)() }
    }

    #[cfg(any(target_arch = "wasm32", test))]
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn custom(
        get_version: unsafe extern "system" fn() -> u32,
        revive_moc_in_place: unsafe extern "system" fn(*mut c_void, u32) -> *mut c_void,
        get_sizeof_model: unsafe extern "system" fn(*const c_void) -> u32,
        initialize_model_in_place: unsafe extern "system" fn(*const c_void, *mut c_void, u32) -> *mut c_void,
        update_model: unsafe extern "system" fn(*mut c_void),
        read_canvas_info: unsafe extern "system" fn(*const c_void, *mut [f32; 2], *mut [f32; 2], *mut f32),
        get_parameter_count: unsafe extern "system" fn(*const c_void) -> i32,
        get_parameter_ids: unsafe extern "system" fn(*const c_void) -> *const *const c_char,
        get_parameter_types: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_parameter_minimum_values: unsafe extern "system" fn(*const c_void) -> *const f32,
        get_parameter_maximum_values: unsafe extern "system" fn(*const c_void) -> *const f32,
        get_parameter_default_values: unsafe extern "system" fn(*const c_void) -> *const f32,
        get_parameter_values: unsafe extern "system" fn(*mut c_void) -> *mut f32,
        get_parameter_repeats: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_part_count: unsafe extern "system" fn(*const c_void) -> i32,
        get_part_ids: unsafe extern "system" fn(*const c_void) -> *const *const c_char,
        get_part_opacities: unsafe extern "system" fn(*mut c_void) -> *mut f32,
        get_part_parent_part_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_part_offscreen_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_drawable_count: unsafe extern "system" fn(*const c_void) -> i32,
        get_drawable_ids: unsafe extern "system" fn(*const c_void) -> *const *const c_char,
        get_drawable_constant_flags: unsafe extern "system" fn(*const c_void) -> *const u8,
        get_drawable_dynamic_flags: unsafe extern "system" fn(*const c_void) -> *const u8,
        get_drawable_texture_indices: unsafe extern "system" fn(*const c_void) -> *const i32,
        get_drawable_draw_orders: unsafe extern "system" fn(*const c_void) -> *const i32,
        get_render_orders: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_drawable_opacities: unsafe extern "system" fn(*const c_void) -> *const f32,
        get_drawable_mask_counts: unsafe extern "system" fn(*const c_void) -> *const i32,
        get_drawable_masks: unsafe extern "system" fn(*const c_void) -> *const *const i32,
        get_drawable_vertex_counts: unsafe extern "system" fn(*const c_void) -> *const i32,
        get_drawable_vertex_positions: unsafe extern "system" fn(*const c_void) -> *const *const [f32; 2],
        get_drawable_vertex_uvs: unsafe extern "system" fn(*const c_void) -> *const *const [f32; 2],
        get_drawable_index_counts: unsafe extern "system" fn(*const c_void) -> *const i32,
        get_drawable_indices: unsafe extern "system" fn(*const c_void) -> *const *const u16,
        get_drawable_multiply_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
        get_drawable_screen_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
        get_drawable_parent_part_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_drawable_blend_modes: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        reset_drawable_dynamic_flags: unsafe extern "system" fn(*mut c_void),
        get_offscreen_count: Option<unsafe extern "system" fn(*const c_void) -> i32>,
        get_offscreen_owner_indices: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_offscreen_constant_flags: Option<unsafe extern "system" fn(*const c_void) -> *const u8>,
        get_offscreen_blend_modes: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_offscreen_mask_counts: Option<unsafe extern "system" fn(*const c_void) -> *const i32>,
        get_offscreen_masks: Option<unsafe extern "system" fn(*const c_void) -> *const *const i32>,
        get_offscreen_opacities: Option<unsafe extern "system" fn(*const c_void) -> *const f32>,
        get_offscreen_multiply_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
        get_offscreen_screen_colors: Option<unsafe extern "system" fn(*const c_void) -> *const [f32; 4]>,
    ) -> Self {
        Self {
            _library: None,
            get_version,
            get_latest_moc_version: None,
            get_moc_version: None,
            has_moc_consistency: None,
            revive_moc_in_place,
            get_sizeof_model,
            initialize_model_in_place,
            update_model,
            read_canvas_info,
            get_parameter_count,
            get_parameter_ids,
            get_parameter_types,
            get_parameter_minimum_values,
            get_parameter_maximum_values,
            get_parameter_default_values,
            get_parameter_values,
            get_parameter_repeats,
            get_parameter_key_counts: None,
            get_parameter_key_values: None,
            get_part_count,
            get_part_ids,
            get_part_opacities,
            get_part_parent_part_indices,
            get_part_offscreen_indices,
            get_drawable_count,
            get_drawable_ids,
            get_drawable_constant_flags,
            get_drawable_dynamic_flags,
            get_drawable_texture_indices,
            get_drawable_draw_orders,
            get_drawable_render_orders: None,
            get_render_orders,
            get_drawable_opacities,
            get_drawable_mask_counts,
            get_drawable_masks,
            get_drawable_vertex_counts,
            get_drawable_vertex_positions,
            get_drawable_vertex_uvs,
            get_drawable_index_counts,
            get_drawable_indices,
            get_drawable_multiply_colors,
            get_drawable_screen_colors,
            get_drawable_parent_part_indices,
            get_drawable_blend_modes,
            reset_drawable_dynamic_flags,
            get_offscreen_count,
            get_offscreen_owner_indices,
            get_offscreen_constant_flags,
            get_offscreen_blend_modes,
            get_offscreen_mask_counts,
            get_offscreen_masks,
            get_offscreen_opacities,
            get_offscreen_multiply_colors,
            get_offscreen_screen_colors,
        }
    }
}

fn core_slot() -> &'static RwLock<Option<Arc<CubismCoreApi>>> {
    static SLOT: OnceLock<RwLock<Option<Arc<CubismCoreApi>>>> = OnceLock::new();
    SLOT.get_or_init(|| RwLock::new(None))
}

#[cfg(any(target_arch = "wasm32", test))]
pub(crate) fn install_core_api(api: Arc<CubismCoreApi>) {
    if let Ok(mut guard) = core_slot().write() {
        *guard = Some(api);
    }
}

/// Configures or reloads `Live2DCubismCore` from [path] (a shared library file, an extracted SDK directory,
/// or `None` / empty to auto-discover from standard user locations).
pub fn set_core_library(path: Option<&Path>) -> Result<u32, String> {
    let resolved = match path {
        Some(p) if !p.as_os_str().is_empty() => resolve_library_candidate(p)
            .ok_or_else(|| format!("No Live2DCubismCore shared library found at `{}`", p.display()))?,
        _ => discover_library_path().ok_or_else(not_installed_message)?,
    };
    let api = CubismCoreApi::load_dynamic(&resolved)?;
    let version = api.version();
    if let Ok(mut guard) = core_slot().write() {
        *guard = Some(api);
    }
    let _ = CString::new(""); // keep std::ffi used cleanly across cfg combinations
    Ok(version)
}

/// Returns the active `Live2DCubismCore` API table, auto-discovering a user-installed library if needed.
pub fn ensure_core() -> Result<Arc<CubismCoreApi>, String> {
    if let Ok(guard) = core_slot().read() {
        if let Some(api) = guard.as_ref() {
            return Ok(Arc::clone(api));
        }
    }
    let mut guard = core_slot()
        .write()
        .unwrap_or_else(|e| e.into_inner());
    if let Some(api) = guard.as_ref() {
        return Ok(Arc::clone(api));
    }
    #[cfg(p2l_linked_cubism_core)]
    {
        if let Some(api) = linked_core_api() {
            *guard = Some(Arc::clone(&api));
            return Ok(api);
        }
    }
    let api = if let Some(path) = discover_library_path() {
        CubismCoreApi::load_dynamic(&path)?
    } else {
        #[cfg(any(target_os = "android", target_env = "ohos"))]
        {
            CubismCoreApi::load_dynamic(Path::new(platform_lib_name()))
                .map_err(|_| not_installed_message())?
        }
        #[cfg(not(any(target_os = "android", target_env = "ohos")))]
        {
            return Err(not_installed_message());
        }
    };
    *guard = Some(Arc::clone(&api));
    Ok(api)
}

/// The loaded `csmVersion` (`major << 24 | minor << 16 | patch`), or `0` when no Cubism Core is installed/loaded.
pub fn core_version() -> u32 {
    ensure_core().map_or(0, |api| api.version())
}

#[cfg(p2l_linked_cubism_core)]
fn linked_core_api() -> Option<Arc<CubismCoreApi>> {
    // Resolve optional Cubism 4.x/5.x symbols dynamically from the linked process image so
    // render orders, multiply/screen colors, blend modes, and offscreen groups remain intact
    // under `--features cubism-sdk`.
    unsafe fn opt_linked<T>(name: &str) -> Option<T> {
        #[cfg(unix)]
        {
            let p = sys_dl::sym(sys_dl::RTLD_DEFAULT_HANDLE, name)?;
            Some(std::mem::transmute_copy(&p))
        }
        #[cfg(not(unix))]
        {
            let _ = name;
            None
        }
    }
    unsafe {
        Some(Arc::new(CubismCoreApi {
            _library: None,
            get_version: linked::csmGetVersion,
            get_latest_moc_version: opt_linked("csmGetLatestMocVersion"),
            get_moc_version: opt_linked("csmGetMocVersion"),
            has_moc_consistency: opt_linked("csmHasMocConsistency"),
            revive_moc_in_place: linked::csmReviveMocInPlace,
            get_sizeof_model: linked::csmGetSizeofModel,
            initialize_model_in_place: linked::csmInitializeModelInPlace,
            update_model: linked::csmUpdateModel,
            read_canvas_info: linked::csmReadCanvasInfo,
            get_parameter_count: linked::csmGetParameterCount,
            get_parameter_ids: linked::csmGetParameterIds,
            get_parameter_types: opt_linked("csmGetParameterTypes"),
            get_parameter_minimum_values: linked::csmGetParameterMinimumValues,
            get_parameter_maximum_values: linked::csmGetParameterMaximumValues,
            get_parameter_default_values: linked::csmGetParameterDefaultValues,
            get_parameter_values: linked::csmGetParameterValues,
            get_parameter_repeats: opt_linked("csmGetParameterRepeats"),
            get_parameter_key_counts: opt_linked("csmGetParameterKeyCounts"),
            get_parameter_key_values: opt_linked("csmGetParameterKeyValues"),
            get_part_count: linked::csmGetPartCount,
            get_part_ids: linked::csmGetPartIds,
            get_part_opacities: linked::csmGetPartOpacities,
            get_part_parent_part_indices: opt_linked("csmGetPartParentPartIndices"),
            get_part_offscreen_indices: opt_linked("csmGetPartOffscreenIndices"),
            get_drawable_count: linked::csmGetDrawableCount,
            get_drawable_ids: linked::csmGetDrawableIds,
            get_drawable_constant_flags: linked::csmGetDrawableConstantFlags,
            get_drawable_dynamic_flags: linked::csmGetDrawableDynamicFlags,
            get_drawable_texture_indices: linked::csmGetDrawableTextureIndices,
            get_drawable_draw_orders: linked::csmGetDrawableDrawOrders,
            get_drawable_render_orders: opt_linked("csmGetDrawableRenderOrders"),
            get_render_orders: opt_linked("csmGetRenderOrders"),
            get_drawable_opacities: linked::csmGetDrawableOpacities,
            get_drawable_mask_counts: linked::csmGetDrawableMaskCounts,
            get_drawable_masks: linked::csmGetDrawableMasks,
            get_drawable_vertex_counts: linked::csmGetDrawableVertexCounts,
            get_drawable_vertex_positions: linked::csmGetDrawableVertexPositions,
            get_drawable_vertex_uvs: linked::csmGetDrawableVertexUvs,
            get_drawable_index_counts: linked::csmGetDrawableIndexCounts,
            get_drawable_indices: linked::csmGetDrawableIndices,
            get_drawable_multiply_colors: opt_linked("csmGetDrawableMultiplyColors"),
            get_drawable_screen_colors: opt_linked("csmGetDrawableScreenColors"),
            get_drawable_parent_part_indices: opt_linked("csmGetDrawableParentPartIndices"),
            get_drawable_blend_modes: opt_linked("csmGetDrawableBlendModes"),
            reset_drawable_dynamic_flags: linked::csmResetDrawableDynamicFlags,
            get_offscreen_count: opt_linked("csmGetOffscreenCount"),
            get_offscreen_owner_indices: opt_linked("csmGetOffscreenOwnerIndices"),
            get_offscreen_constant_flags: opt_linked("csmGetOffscreenConstantFlags"),
            get_offscreen_blend_modes: opt_linked("csmGetOffscreenBlendModes"),
            get_offscreen_mask_counts: opt_linked("csmGetOffscreenMaskCounts"),
            get_offscreen_masks: opt_linked("csmGetOffscreenMasks"),
            get_offscreen_opacities: opt_linked("csmGetOffscreenOpacities"),
            get_offscreen_multiply_colors: opt_linked("csmGetOffscreenMultiplyColors"),
            get_offscreen_screen_colors: opt_linked("csmGetOffscreenScreenColors"),
        }))
    }
}

fn not_installed_message() -> String {
    "Live2DCubismCore is not installed. Download the official Live2D Cubism SDK for Native from \
     https://www.live2d.com/download/cubism-sdk/download-native/ and install it in PSD2Live Settings, \
     pass its path to p2l_set_cubism_core, or set CUBISM_SDK_ROOT / CUBISM_CORE_LIBRARY."
        .to_string()
}

fn platform_lib_name() -> &'static str {
    if cfg!(target_os = "windows") {
        "Live2DCubismCore.dll"
    } else if cfg!(any(target_os = "macos", target_os = "ios")) {
        "libLive2DCubismCore.dylib"
    } else {
        "libLive2DCubismCore.so"
    }
}

fn platform_dir_tag() -> &'static str {
    if cfg!(target_os = "windows") {
        if cfg!(target_arch = "aarch64") {
            "windows-arm64"
        } else if cfg!(target_arch = "x86") {
            "windows-x86"
        } else {
            "windows-x64"
        }
    } else if cfg!(target_os = "macos") {
        if cfg!(target_arch = "aarch64") { "macos-arm64" } else { "macos-x64" }
    } else if cfg!(target_os = "ios") {
        if cfg!(target_arch = "aarch64") { "ios-arm64" } else { "ios-x64" }
    } else if cfg!(target_os = "android") {
        if cfg!(target_arch = "aarch64") {
            "android-arm64-v8a"
        } else if cfg!(target_arch = "arm") {
            "android-armeabi-v7a"
        } else if cfg!(target_arch = "x86") {
            "android-x86"
        } else {
            "android-x86_64"
        }
    } else if cfg!(target_env = "ohos") {
        if cfg!(target_arch = "aarch64") {
            "ohos-arm64-v8a"
        } else if cfg!(target_arch = "arm") {
            "ohos-armeabi-v7a"
        } else {
            "ohos-x86_64"
        }
    } else if cfg!(target_arch = "aarch64") {
        "linux-arm64"
    } else {
        "linux-x64"
    }
}

/// Searches the explicit settings, the user's installation and the host application's own directory. The working
/// directory is left out: it is often the folder of the model being opened, and loading a library runs its code.
fn discover_library_path() -> Option<PathBuf> {
    for var in ["CUBISM_CORE_LIBRARY", "PSD2LIVE_CUBISM_CORE", "CUBISM_SDK_ROOT", "CUBISM_SDK_PATH"] {
        if let Some(val) = env::var_os(var) {
            if !val.is_empty() {
                if let Some(found) = resolve_library_candidate(&PathBuf::from(val)) {
                    return Some(found);
                }
            }
        }
    }

    // Standard user installation location used by PSD2Live's one-click installer: ~/.psd2live/cubism/<platform>/
    if let Some(home) = env::var_os("HOME").or_else(|| env::var_os("USERPROFILE")).map(PathBuf::from) {
        let base = home.join(".psd2live").join("cubism");
        for sub in [base.join(platform_dir_tag()), base] {
            if let Some(found) = resolve_library_candidate(&sub) {
                return Some(found);
            }
        }
    }

    if let Ok(exe) = env::current_exe() {
        if let Some(dir) = exe.parent() {
            for sub in [dir.to_path_buf(), dir.join("cubism"), dir.join(".cubism-sdk")] {
                if let Some(found) = resolve_library_candidate(&sub) {
                    return Some(found);
                }
            }
        }
    }

    None
}

fn resolve_library_candidate(path: &Path) -> Option<PathBuf> {
    if path.is_file() {
        return Some(path.to_path_buf());
    }
    if !path.is_dir() {
        return None;
    }
    let name = platform_lib_name();
    let direct = path.join(name);
    if direct.is_file() {
        return Some(direct);
    }
    let in_lib = path.join("lib").join(name);
    if in_lib.is_file() {
        return Some(in_lib);
    }
    let core_lib = if path.join("Core").join("lib").is_dir() {
        path.join("Core").join("lib")
    } else if path.join("lib").is_dir() {
        path.join("lib")
    } else {
        path.to_path_buf()
    };

    let mut candidates: Vec<PathBuf> = Vec::new();
    if cfg!(target_os = "windows") {
        let arch = if cfg!(target_arch = "x86") {
            "x86"
        } else if cfg!(target_arch = "aarch64") {
            "arm64"
        } else {
            "x86_64"
        };
        let dll_dir = arch;
        if let Some(parent) = core_lib.parent() {
            candidates.push(parent.join("dll").join("windows").join(dll_dir).join(name));
        }
        for msvc in ["143", "142", "141"] {
            candidates.push(core_lib.join("windows").join(arch).join(msvc).join("dll").join(name));
        }
    } else if cfg!(target_os = "macos") {
        let arch = if cfg!(target_arch = "aarch64") { "arm64" } else { "x86_64" };
        if let Some(parent) = core_lib.parent() {
            candidates.push(parent.join("dll").join("macos").join(name));
            candidates.push(parent.join("dll").join("macos").join(arch).join(name));
        }
        candidates.push(core_lib.join("macos").join(arch).join(name));
        candidates.push(core_lib.join("macos").join("universal").join(name));
        candidates.push(core_lib.join("macos").join(name));
    } else if cfg!(target_os = "ios") {
        let arch = if cfg!(target_arch = "aarch64") { "arm64" } else { "x86_64" };
        if let Some(parent) = core_lib.parent() {
            candidates.push(parent.join("dll").join("ios").join(arch).join(name));
            candidates.push(parent.join("dll").join("ios").join(name));
        }
        candidates.push(core_lib.join("ios").join(arch).join(name));
        candidates.push(core_lib.join("ios").join("universal").join(name));
        candidates.push(core_lib.join("ios").join(name));
        candidates.push(path.join("Live2DCubismCore.framework").join("Live2DCubismCore"));
        candidates.push(
            core_lib
                .join("ios")
                .join(arch)
                .join("Live2DCubismCore.framework")
                .join("Live2DCubismCore"),
        );
    } else if cfg!(target_os = "android") {
        let abi = if cfg!(target_arch = "aarch64") {
            "arm64-v8a"
        } else if cfg!(target_arch = "arm") {
            "armeabi-v7a"
        } else if cfg!(target_arch = "x86") {
            "x86"
        } else {
            "x86_64"
        };
        if let Some(parent) = core_lib.parent() {
            candidates.push(parent.join("dll").join("android").join(abi).join(name));
        }
        candidates.push(core_lib.join("android").join(abi).join(name));
        candidates.push(path.join("android").join(abi).join(name));
        candidates.push(path.join(abi).join(name));
    } else if cfg!(target_env = "ohos") {
        let abi = if cfg!(target_arch = "aarch64") {
            "arm64-v8a"
        } else if cfg!(target_arch = "arm") {
            "armeabi-v7a"
        } else {
            "x86_64"
        };
        if let Some(parent) = core_lib.parent() {
            candidates.push(parent.join("dll").join("ohos").join(abi).join(name));
        }
        candidates.push(core_lib.join("ohos").join(abi).join(name));
        candidates.push(path.join("ohos").join(abi).join(name));
        candidates.push(path.join(abi).join(name));
    } else {
        let arch = if cfg!(target_arch = "aarch64") { "arm64" } else { "x86_64" };
        if let Some(parent) = core_lib.parent() {
            candidates.push(parent.join("dll").join("linux").join(arch).join(name));
            candidates.push(parent.join("dll").join("experimental").join("linux").join(arch).join(name));
        }
        candidates.push(core_lib.join("linux").join(arch).join(name));
        candidates.push(core_lib.join("experimental").join("linux").join(arch).join(name));
    }
    candidates.into_iter().find(|p| p.is_file())
}
