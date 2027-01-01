//! Objective-C runtime FFI helpers, Metal constants, uniform ABI structs, and GPU resource wrappers.

use std::ffi::{c_char, c_void, CStr};
use std::mem::transmute;
use std::ptr;

pub(super) type Id = *mut c_void;
pub(super) type Sel = *mut c_void;
pub(super) type Class = *mut c_void;
pub(super) type NSUInteger = usize;
pub(super) type NSInteger = isize;
// On macOS x86_64 (OBJC_BOOL_IS_BOOL = 0), Objective-C BOOL is `signed char` (`i8`) and methods may
// return any non-zero byte; transmuting that as Rust `bool` is UB. On ARM64/iOS, BOOL is C `_Bool`.
#[cfg(all(target_os = "macos", target_arch = "x86_64"))]
pub(super) type ObjcBool = i8;
#[cfg(not(all(target_os = "macos", target_arch = "x86_64")))]
pub(super) type ObjcBool = bool;

#[inline]
pub(super) fn objc_bool_is_true(v: ObjcBool) -> bool {
    #[cfg(all(target_os = "macos", target_arch = "x86_64"))]
    {
        v != 0
    }
    #[cfg(not(all(target_os = "macos", target_arch = "x86_64")))]
    {
        v
    }
}

#[inline]
pub(super) fn to_objc_bool(v: bool) -> ObjcBool {
    #[cfg(all(target_os = "macos", target_arch = "x86_64"))]
    {
        if v { 1 } else { 0 }
    }
    #[cfg(not(all(target_os = "macos", target_arch = "x86_64")))]
    {
        v
    }
}

#[link(name = "objc", kind = "dylib")]
extern "C" {
    pub(super) fn objc_getClass(name: *const c_char) -> Class;
    pub(super) fn object_getClass(obj: Id) -> Class;
    pub(super) fn class_respondsToSelector(cls: Class, sel: Sel) -> ObjcBool;
    pub(super) fn sel_registerName(name: *const c_char) -> Sel;
    pub(super) fn objc_msgSend();
    fn objc_autoreleasePoolPush() -> *mut c_void;
    fn objc_autoreleasePoolPop(pool: *mut c_void);
}

#[cfg(p2l_precompiled_metal_shaders)]
extern "C" {
    pub(super) fn dispatch_data_create(
        buffer: *const c_void,
        size: usize,
        queue: *mut c_void,
        destructor: *const c_void,
    ) -> *mut c_void;
    pub(super) fn dispatch_release(object: *mut c_void);
}

pub(super) struct AutoreleasePool(*mut c_void);
impl AutoreleasePool {
    #[inline]
    pub(super) fn new() -> Self {
        unsafe { Self(objc_autoreleasePoolPush()) }
    }
}
impl Drop for AutoreleasePool {
    #[inline]
    fn drop(&mut self) {
        unsafe { objc_autoreleasePoolPop(self.0) }
    }
}

#[inline]
pub(super) fn sel(name: &CStr) -> Sel {
    unsafe { sel_registerName(name.as_ptr()) }
}

#[inline]
pub(super) fn cls(name: &CStr) -> Class {
    unsafe { objc_getClass(name.as_ptr()) }
}

#[inline]
pub(super) unsafe fn retain_obj(obj: Id) -> Id {
    if obj.is_null() {
        return ptr::null_mut();
    }
    let f: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
    f(obj, sel(c"retain"))
}

#[inline]
pub(super) unsafe fn release_obj(obj: Id) {
    if !obj.is_null() {
        let f: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
        f(obj, sel(c"release"));
    }
}

pub(super) unsafe fn nsstring(s: &str) -> Id {
    let f: unsafe extern "C" fn(Class, Sel, *const c_void, NSUInteger, NSUInteger) -> Id =
        transmute(objc_msgSend as *const ());
    // NSUTF8StringEncoding = 4
    let alloc_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
    let obj = alloc_f(cls(c"NSString"), sel(c"alloc"));
    f(
        obj,
        sel(c"initWithBytes:length:encoding:"),
        s.as_ptr() as *const c_void,
        s.len(),
        4,
    )
}

pub(super) unsafe fn nsstring_to_rust(ns: Id) -> String {
    if ns.is_null() {
        return String::new();
    }
    let f: unsafe extern "C" fn(Id, Sel) -> *const c_char = transmute(objc_msgSend as *const ());
    let ptr = f(ns, sel(c"UTF8String"));
    if ptr.is_null() {
        String::new()
    } else {
        CStr::from_ptr(ptr).to_string_lossy().into_owned()
    }
}

// Metal constants
pub(super) const MTL_PIXEL_FORMAT_BGRA8_UNORM: NSUInteger = 80;
pub(super) const MTL_PIXEL_FORMAT_STENCIL8: NSUInteger = 253;

pub(super) const MTL_LOAD_ACTION_LOAD: NSUInteger = 1;
pub(super) const MTL_LOAD_ACTION_CLEAR: NSUInteger = 2;

pub(super) const MTL_STORE_ACTION_DONT_CARE: NSUInteger = 0;
pub(super) const MTL_STORE_ACTION_STORE: NSUInteger = 1;
pub(super) const MTL_STORE_ACTION_MULTISAMPLE_RESOLVE: NSUInteger = 2;
pub(super) const MTL_STORE_ACTION_STORE_AND_MULTISAMPLE_RESOLVE: NSUInteger = 3;

pub(super) const MTL_TEXTURE_TYPE_2D: NSUInteger = 2;
pub(super) const MTL_TEXTURE_TYPE_2D_MULTISAMPLE: NSUInteger = 4;

pub(super) const MTL_TEXTURE_USAGE_SHADER_READ: NSUInteger = 1;
pub(super) const MTL_TEXTURE_USAGE_RENDER_TARGET: NSUInteger = 4;

pub(super) const MTL_STORAGE_MODE_SHARED: NSUInteger = 0;
#[cfg(target_os = "macos")]
pub(super) const MTL_STORAGE_MODE_MANAGED: NSUInteger = 1;
pub(super) const MTL_STORAGE_MODE_PRIVATE: NSUInteger = 2;
pub(super) const MTL_RESOURCE_STORAGE_MODE_SHARED: NSUInteger = MTL_STORAGE_MODE_SHARED << 4;

pub(super) const MTL_PRIMITIVE_TYPE_TRIANGLE: NSUInteger = 3;

pub(super) const MTL_INDEX_TYPE_UINT32: NSUInteger = 1;

pub(super) const MTL_WINDING_COUNTER_CLOCKWISE: NSUInteger = 1;
pub(super) const MTL_CULL_MODE_NONE: NSUInteger = 0;
pub(super) const MTL_CULL_MODE_FRONT: NSUInteger = 1;
pub(super) const MTL_CULL_MODE_BACK: NSUInteger = 2;

pub(super) const MTL_BLEND_FACTOR_ZERO: NSUInteger = 0;
pub(super) const MTL_BLEND_FACTOR_ONE: NSUInteger = 1;
pub(super) const MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA: NSUInteger = 5;
pub(super) const MTL_BLEND_FACTOR_DST_COLOR: NSUInteger = 6;

pub(super) const MTL_COLOR_WRITE_MASK_NONE: NSUInteger = 0;
pub(super) const MTL_COLOR_WRITE_MASK_ALL: NSUInteger = 0xf;

pub(super) const MTL_COMPARE_FUNCTION_EQUAL: NSUInteger = 2;
pub(super) const MTL_COMPARE_FUNCTION_ALWAYS: NSUInteger = 7;

pub(super) const MTL_STENCIL_OP_KEEP: NSUInteger = 0;
pub(super) const MTL_STENCIL_OP_REPLACE: NSUInteger = 2;

pub(super) const MTL_SAMPLER_MIN_MAG_NEAREST: NSUInteger = 0;
pub(super) const MTL_SAMPLER_MIN_MAG_LINEAR: NSUInteger = 1;
pub(super) const MTL_SAMPLER_MIP_NOT_MIPMAPPED: NSUInteger = 0;
pub(super) const MTL_SAMPLER_MIP_LINEAR: NSUInteger = 2;
pub(super) const MTL_SAMPLER_ADDR_CLAMP_TO_EDGE: NSUInteger = 0;

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MTLOrigin {
    pub x: NSUInteger,
    pub y: NSUInteger,
    pub z: NSUInteger,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MTLSize {
    pub width: NSUInteger,
    pub height: NSUInteger,
    pub depth: NSUInteger,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MTLRegion {
    pub origin: MTLOrigin,
    pub size: MTLSize,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MTLViewport {
    pub origin_x: f64,
    pub origin_y: f64,
    pub width: f64,
    pub height: f64,
    pub znear: f64,
    pub zfar: f64,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MTLScissorRect {
    pub x: NSUInteger,
    pub y: NSUInteger,
    pub width: NSUInteger,
    pub height: NSUInteger,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MTLClearColor {
    pub red: f64,
    pub green: f64,
    pub blue: f64,
    pub alpha: f64,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct MeshUniforms {
    pub transform: [f32; 4],
    pub target_size: [f32; 2],
    pub _pad0: [f32; 2],
    pub solid_rgba: [f32; 4],
    pub mult_opacity: [f32; 4],
    pub screen_flags: [f32; 4],
    pub shader_kind: i32,
    pub flip_y: i32,
    pub _pad1: i32,
    pub _pad2: i32,
    pub homog_row0: [f32; 4],
    pub homog_row1: [f32; 4],
    pub homog_row2: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct CompositeUniforms {
    pub color_mode: i32,
    pub alpha_mode: i32,
    pub use_mask: i32,
    pub invert_mask: i32,
    pub mult_opacity: [f32; 4],
    pub screen_pad: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct DownsampleUniforms {
    pub inv_src_size: [f32; 2],
    pub _pad: [f32; 2],
}

pub(super) struct MtlTextureEntry {
    pub tex: Id,
    pub width: u32,
    pub height: u32,
    pub mipmapped: bool,
    pub filtering: i32,
}

impl Drop for MtlTextureEntry {
    fn drop(&mut self) {
        unsafe { release_obj(self.tex) };
    }
}

pub(super) struct MtlMesh {
    pub pos_buf: Id,
    pub pos_cap: usize,
    pub uv_buf: Id,
    pub uv_cap: usize,
    pub idx_buf: Id,
    pub idx_cap: usize,
    pub idx_count: u32,
}

impl Default for MtlMesh {
    fn default() -> Self {
        Self {
            pos_buf: ptr::null_mut(),
            pos_cap: 0,
            uv_buf: ptr::null_mut(),
            uv_cap: 0,
            idx_buf: ptr::null_mut(),
            idx_cap: 0,
            idx_count: 0,
        }
    }
}

impl Drop for MtlMesh {
    fn drop(&mut self) {
        unsafe {
            release_obj(self.pos_buf);
            release_obj(self.uv_buf);
            release_obj(self.idx_buf);
        }
    }
}

pub(super) struct MtlOffscreen {
    pub color_tex: Id,
    pub stencil_tex: Id,
    pub width: u32,
    pub height: u32,
}

impl MtlOffscreen {
    pub(super) fn empty() -> Self {
        Self {
            color_tex: ptr::null_mut(),
            stencil_tex: ptr::null_mut(),
            width: 0,
            height: 0,
        }
    }
    pub(super) fn release(&mut self) {
        unsafe {
            release_obj(self.color_tex);
            release_obj(self.stencil_tex);
        }
        self.color_tex = ptr::null_mut();
        self.stencil_tex = ptr::null_mut();
        self.width = 0;
        self.height = 0;
    }
}

impl Drop for MtlOffscreen {
    fn drop(&mut self) {
        self.release();
    }
}

pub struct MetalTarget {
    pub(super) capacity_width: u32,
    pub(super) capacity_height: u32,
    pub(super) effective_samples: u32,
    pub(super) effective_scale: u32,
    pub(super) resolve_tex: Id,
    pub(super) msaa_color_tex: Id,
    pub(super) ssaa_color_tex: Id,
    pub(super) stencil_tex: Id,
    pub(super) last_cmd_buf: Id,
}

impl MetalTarget {
    pub(super) fn release_all(&mut self) {
        unsafe {
            release_obj(self.resolve_tex);
            release_obj(self.msaa_color_tex);
            release_obj(self.ssaa_color_tex);
            release_obj(self.stencil_tex);
            release_obj(self.last_cmd_buf);
        }
        self.resolve_tex = ptr::null_mut();
        self.msaa_color_tex = ptr::null_mut();
        self.ssaa_color_tex = ptr::null_mut();
        self.stencil_tex = ptr::null_mut();
        self.last_cmd_buf = ptr::null_mut();
    }
}

impl Drop for MetalTarget {
    fn drop(&mut self) {
        self.release_all();
    }
}

pub(super) struct SharedPage {
    pub buf: Id,
    pub ptr: *mut u8,
    pub cap: usize,
    pub used: usize,
    pub in_flight_cmd: Id,
}

impl Drop for SharedPage {
    fn drop(&mut self) {
        unsafe {
            release_obj(self.buf);
            release_obj(self.in_flight_cmd);
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(super) struct PipelineKey {
    pub program: u8, // 0=mesh, 1=composite, 4=downsample
    pub samples: u8,
    pub stencil_attached: bool,
    pub blend: u8, // 0=none(replace), 1=source_over, 2=cubism_add, 3=cubism_mult
    pub color_write: bool,
}
