//! Native macOS / iOS Metal `GpuBackend` (`P2L_GPU_BACKEND_METAL`), sharing Skiko/Skia's `id<MTLDevice>`
//! and `id<MTLCommandQueue>` on the same queue with zero readback and zero external crate dependencies.

use super::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_METAL, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CStr, CString};
use std::mem::transmute;
use std::ptr;

type Id = *mut c_void;
type Sel = *mut c_void;
type Class = *mut c_void;
type NSUInteger = usize;
type NSInteger = isize;
// On macOS x86_64 (OBJC_BOOL_IS_BOOL = 0), Objective-C BOOL is `signed char` (`i8`) and methods may
// return any non-zero byte; transmuting that as Rust `bool` is UB. On ARM64/iOS, BOOL is C `_Bool`.
#[cfg(all(target_os = "macos", target_arch = "x86_64"))]
type ObjcBool = i8;
#[cfg(not(all(target_os = "macos", target_arch = "x86_64")))]
type ObjcBool = bool;

#[inline]
fn objc_bool_is_true(v: ObjcBool) -> bool {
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
fn to_objc_bool(v: bool) -> ObjcBool {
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
    fn objc_getClass(name: *const c_char) -> Class;
    fn object_getClass(obj: Id) -> Class;
    fn class_getName(cls: Class) -> *const c_char;
    fn class_respondsToSelector(cls: Class, sel: Sel) -> ObjcBool;
    fn sel_registerName(name: *const c_char) -> Sel;
    fn objc_msgSend();
    fn objc_autoreleasePoolPush() -> *mut c_void;
    fn objc_autoreleasePoolPop(pool: *mut c_void);
}

struct AutoreleasePool(*mut c_void);
impl AutoreleasePool {
    #[inline]
    fn new() -> Self {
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
fn sel(name: &CStr) -> Sel {
    unsafe { sel_registerName(name.as_ptr()) }
}

#[inline]
fn cls(name: &CStr) -> Class {
    unsafe { objc_getClass(name.as_ptr()) }
}

#[inline]
unsafe fn retain_obj(obj: Id) -> Id {
    if obj.is_null() {
        return ptr::null_mut();
    }
    let f: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
    f(obj, sel(c"retain"))
}

#[inline]
unsafe fn release_obj(obj: Id) {
    if !obj.is_null() {
        let f: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
        f(obj, sel(c"release"));
    }
}

unsafe fn nsstring(s: &str) -> Id {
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

unsafe fn nsstring_to_rust(ns: Id) -> String {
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

/// Safely probes Skiko's `MetalDevice` Objective-C wrapper (`MetalRedrawer._device` / `MetalContextHandler.device`)
/// via the Objective-C runtime and extracts its `id<MTLDevice>` (`adapter`) and `id<MTLCommandQueue>` (`queue`).
pub fn probe_skiko_metal(
    metal_device_obj: u64,
    out_device: &mut u64,
    out_queue: &mut u64,
) -> bool {
    // Reject null, misaligned pointers, and ARM64 ObjC tagged pointers (MSB set).
    if metal_device_obj == 0 || (metal_device_obj & 0x7) != 0 || (metal_device_obj >> 63) != 0 {
        return false;
    }
    let _pool = AutoreleasePool::new();
    unsafe {
        let obj = metal_device_obj as Id;
        let obj_cls = object_getClass(obj);
        if obj_cls.is_null() {
            return false;
        }
        let name_ptr = class_getName(obj_cls);
        if name_ptr.is_null() {
            return false;
        }
        let cls_name = CStr::from_ptr(name_ptr);
        if cls_name != c"MetalDevice" {
            return false;
        }
        let sel_adapter = sel(c"adapter");
        let sel_queue = sel(c"queue");
        if !objc_bool_is_true(class_respondsToSelector(obj_cls, sel_adapter))
            || !objc_bool_is_true(class_respondsToSelector(obj_cls, sel_queue))
        {
            return false;
        }
        let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
        let dev = get_id(obj, sel_adapter);
        let queue = get_id(obj, sel_queue);
        if dev.is_null() || queue.is_null() {
            return false;
        }
        *out_device = dev as u64;
        *out_queue = queue as u64;
        true
    }
}

// Metal constants
const MTL_PIXEL_FORMAT_BGRA8_UNORM: NSUInteger = 80;
const MTL_PIXEL_FORMAT_STENCIL8: NSUInteger = 253;

const MTL_LOAD_ACTION_LOAD: NSUInteger = 1;
const MTL_LOAD_ACTION_CLEAR: NSUInteger = 2;

const MTL_STORE_ACTION_DONT_CARE: NSUInteger = 0;
const MTL_STORE_ACTION_STORE: NSUInteger = 1;
const MTL_STORE_ACTION_MULTISAMPLE_RESOLVE: NSUInteger = 2;
const MTL_STORE_ACTION_STORE_AND_MULTISAMPLE_RESOLVE: NSUInteger = 3;

const MTL_TEXTURE_TYPE_2D: NSUInteger = 2;
const MTL_TEXTURE_TYPE_2D_MULTISAMPLE: NSUInteger = 4;

const MTL_TEXTURE_USAGE_SHADER_READ: NSUInteger = 1;
const MTL_TEXTURE_USAGE_RENDER_TARGET: NSUInteger = 4;

const MTL_STORAGE_MODE_SHARED: NSUInteger = 0;
#[cfg(target_os = "macos")]
const MTL_STORAGE_MODE_MANAGED: NSUInteger = 1;
const MTL_STORAGE_MODE_PRIVATE: NSUInteger = 2;
const MTL_RESOURCE_STORAGE_MODE_SHARED: NSUInteger = MTL_STORAGE_MODE_SHARED << 4;

const MTL_PRIMITIVE_TYPE_TRIANGLE: NSUInteger = 3;
const MTL_PRIMITIVE_TYPE_TRIANGLE_STRIP: NSUInteger = 4;

const MTL_INDEX_TYPE_UINT32: NSUInteger = 1;

const MTL_WINDING_COUNTER_CLOCKWISE: NSUInteger = 1;
const MTL_CULL_MODE_NONE: NSUInteger = 0;
const MTL_CULL_MODE_FRONT: NSUInteger = 1;
const MTL_CULL_MODE_BACK: NSUInteger = 2;

const MTL_BLEND_FACTOR_ZERO: NSUInteger = 0;
const MTL_BLEND_FACTOR_ONE: NSUInteger = 1;
const MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA: NSUInteger = 5;
const MTL_BLEND_FACTOR_DST_COLOR: NSUInteger = 6;

const MTL_COLOR_WRITE_MASK_NONE: NSUInteger = 0;
const MTL_COLOR_WRITE_MASK_ALL: NSUInteger = 0xf;

const MTL_COMPARE_FUNCTION_EQUAL: NSUInteger = 2;
const MTL_COMPARE_FUNCTION_NOT_EQUAL: NSUInteger = 5;
const MTL_COMPARE_FUNCTION_ALWAYS: NSUInteger = 7;

const MTL_STENCIL_OP_KEEP: NSUInteger = 0;
const MTL_STENCIL_OP_ZERO: NSUInteger = 1;
const MTL_STENCIL_OP_REPLACE: NSUInteger = 2;
const MTL_STENCIL_OP_INCREMENT_CLAMP: NSUInteger = 3;
const MTL_STENCIL_OP_INVERT: NSUInteger = 5;

const MTL_SAMPLER_MIN_MAG_NEAREST: NSUInteger = 0;
const MTL_SAMPLER_MIN_MAG_LINEAR: NSUInteger = 1;
const MTL_SAMPLER_MIP_NOT_MIPMAPPED: NSUInteger = 0;
const MTL_SAMPLER_MIP_LINEAR: NSUInteger = 2;
const MTL_SAMPLER_ADDR_CLAMP_TO_EDGE: NSUInteger = 0;

#[repr(C)]
#[derive(Clone, Copy)]
struct MTLOrigin {
    x: NSUInteger,
    y: NSUInteger,
    z: NSUInteger,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct MTLSize {
    width: NSUInteger,
    height: NSUInteger,
    depth: NSUInteger,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct MTLRegion {
    origin: MTLOrigin,
    size: MTLSize,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct MTLViewport {
    origin_x: f64,
    origin_y: f64,
    width: f64,
    height: f64,
    znear: f64,
    zfar: f64,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct MTLScissorRect {
    x: NSUInteger,
    y: NSUInteger,
    width: NSUInteger,
    height: NSUInteger,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct MTLClearColor {
    red: f64,
    green: f64,
    blue: f64,
    alpha: f64,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct MeshUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    _pad0: [f32; 2],
    solid_rgba: [f32; 4],
    mult_opacity: [f32; 4],
    screen_flags: [f32; 4],
    shader_kind: i32,
    flip_y: i32,
    _pad1: i32,
    _pad2: i32,
    homog_row0: [f32; 4],
    homog_row1: [f32; 4],
    homog_row2: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct CompositeUniforms {
    color_mode: i32,
    alpha_mode: i32,
    use_mask: i32,
    invert_mask: i32,
    mult_opacity: [f32; 4],
    screen_pad: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct LineUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    width_px: f32,
    once_flag: f32,
    color_premul: [f32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct PointUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    radius_px: f32,
    ring_px: f32,
    fill_premul: [f32; 4],
    stroke_premul: [f32; 4],
    once_flag: f32,
    _pad: [f32; 3],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct DownsampleUniforms {
    inv_src_size: [f32; 2],
    _pad: [f32; 2],
}

#[cfg(p2l_precompiled_metal_shaders)]
extern "C" {
    fn dispatch_data_create(
        buffer: *const c_void,
        size: usize,
        queue: *mut c_void,
        destructor: *const c_void,
    ) -> *mut c_void;
    fn dispatch_release(object: *mut c_void);
}

const MSL_SOURCE: &str = include_str!("p2l_metal.metal");

struct MtlTextureEntry {
    tex: Id,
    width: u32,
    height: u32,
    mipmapped: bool,
    filtering: i32,
}

impl Drop for MtlTextureEntry {
    fn drop(&mut self) {
        unsafe { release_obj(self.tex) };
    }
}

struct MtlMesh {
    pos_buf: Id,
    pos_cap: usize,
    uv_buf: Id,
    uv_cap: usize,
    idx_buf: Id,
    idx_cap: usize,
    idx_count: u32,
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

struct MtlOffscreen {
    color_tex: Id,
    stencil_tex: Id,
    width: u32,
    height: u32,
}

impl MtlOffscreen {
    fn empty() -> Self {
        Self {
            color_tex: ptr::null_mut(),
            stencil_tex: ptr::null_mut(),
            width: 0,
            height: 0,
        }
    }
    fn release(&mut self) {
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
    capacity_width: u32,
    capacity_height: u32,
    effective_samples: u32,
    effective_scale: u32,
    resolve_tex: Id,
    msaa_color_tex: Id,
    ssaa_color_tex: Id,
    stencil_tex: Id,
    last_cmd_buf: Id,
}

impl MetalTarget {
    fn release_all(&mut self) {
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

struct SharedPage {
    buf: Id,
    ptr: *mut u8,
    cap: usize,
    used: usize,
    in_flight_cmd: Id,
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
struct PipelineKey {
    program: u8, // 0=mesh, 1=composite, 2=line, 3=point, 4=downsample
    samples: u8,
    stencil_attached: bool,
    blend: u8, // 0=none(replace), 1=source_over, 2=cubism_add, 3=cubism_mult
    color_write: bool,
}

pub struct MetalBackend {
    device: Id,
    queue: Id,
    has_unified_memory: bool,
    adapter_name: CString,
    library: Id,
    fn_mesh_vs: Id,
    fn_mesh_fs: Id,
    fn_full_vs: Id,
    fn_comp_fs: Id,
    fn_line_vs: Id,
    fn_line_fs: Id,
    fn_point_vs: Id,
    fn_point_fs: Id,
    fn_down_fs: Id,
    pipelines: HashMap<PipelineKey, Id>,
    stencil_disabled: Id,
    stencil_write_one: Id,
    stencil_test_one: Id,
    stencil_invert_eo: Id,
    stencil_cover_eo: Id,
    stencil_once: Id,
    sampler_nearest: Id,
    sampler_bilinear: Id,
    sampler_trilinear: Id,
    sampler_aniso4: Id,
    sampler_aniso8: Id,
    sampler_aniso16: Id,
    dummy_tex: Id,
    next_tex_id: u32,
    textures: HashMap<u32, MtlTextureEntry>,
    meshes: HashMap<u32, MtlMesh>,
    layers: Vec<MtlOffscreen>,
    mask_offscreen: MtlOffscreen,
    snapshot_tex: Id,
    snapshot_w: u32,
    snapshot_h: u32,
    pages: Vec<SharedPage>,
    active_page: Option<usize>,
}

impl Drop for MetalBackend {
    fn drop(&mut self) {
        let _pool = AutoreleasePool::new();
        self.textures.clear();
        self.meshes.clear();
        self.layers.clear();
        self.mask_offscreen.release();
        self.pages.clear();
        unsafe {
            release_obj(self.snapshot_tex);
            for (_, pso) in self.pipelines.drain() {
                release_obj(pso);
            }
            release_obj(self.stencil_disabled);
            release_obj(self.stencil_write_one);
            release_obj(self.stencil_test_one);
            release_obj(self.stencil_invert_eo);
            release_obj(self.stencil_cover_eo);
            release_obj(self.stencil_once);
            release_obj(self.sampler_nearest);
            release_obj(self.sampler_bilinear);
            release_obj(self.sampler_trilinear);
            release_obj(self.sampler_aniso4);
            release_obj(self.sampler_aniso8);
            release_obj(self.sampler_aniso16);
            release_obj(self.dummy_tex);
            release_obj(self.fn_mesh_vs);
            release_obj(self.fn_mesh_fs);
            release_obj(self.fn_full_vs);
            release_obj(self.fn_comp_fs);
            release_obj(self.fn_line_vs);
            release_obj(self.fn_line_fs);
            release_obj(self.fn_point_vs);
            release_obj(self.fn_point_fs);
            release_obj(self.fn_down_fs);
            release_obj(self.library);
            release_obj(self.queue);
            release_obj(self.device);
        }
    }
}

impl MetalBackend {
    pub fn new(mtl_device: u64, mtl_queue: u64) -> Result<Self, String> {
        if mtl_device == 0 || mtl_queue == 0 {
            return Err("Metal device or command queue pointer is null".to_string());
        }
        let _pool = AutoreleasePool::new();
        unsafe {
            let device = retain_obj(mtl_device as Id);
            let queue = retain_obj(mtl_queue as Id);

            let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
            let get_bool: unsafe extern "C" fn(Id, Sel) -> ObjcBool =
                transmute(objc_msgSend as *const ());
            let name_ns = get_id(device, sel(c"name"));
            let name_str = nsstring_to_rust(name_ns);
            let adapter_name = CString::new(if name_str.is_empty() {
                "Apple Metal GPU".to_string()
            } else {
                name_str.replace('\0', "")
            })
            .unwrap();
            let has_unified_memory = if cfg!(target_os = "ios") {
                true
            } else if objc_bool_is_true(class_respondsToSelector(
                object_getClass(device),
                sel(c"hasUnifiedMemory"),
            )) {
                objc_bool_is_true(get_bool(device, sel(c"hasUnifiedMemory")))
            } else {
                cfg!(target_arch = "aarch64")
            };

            // Load precompiled metallib when built on macOS/iOS, falling back to runtime MSL compilation.
            let mut err_ns: Id = ptr::null_mut();
            let mut library: Id = ptr::null_mut();
            #[cfg(p2l_precompiled_metal_shaders)]
            {
                const METALLIB: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/p2l_metal.metallib"));
                let data = dispatch_data_create(
                    METALLIB.as_ptr() as *const c_void,
                    METALLIB.len(),
                    ptr::null_mut(),
                    ptr::null(),
                );
                if !data.is_null() {
                    let new_lib_data: unsafe extern "C" fn(Id, Sel, *mut c_void, *mut Id) -> Id =
                        transmute(objc_msgSend as *const ());
                    library = new_lib_data(device, sel(c"newLibraryWithData:error:"), data, &mut err_ns);
                    dispatch_release(data);
                }
            }
            if library.is_null() {
                err_ns = ptr::null_mut();
                let src_ns = nsstring(MSL_SOURCE);
                let new_lib: unsafe extern "C" fn(Id, Sel, Id, Id, *mut Id) -> Id =
                    transmute(objc_msgSend as *const ());
                library = new_lib(
                    device,
                    sel(c"newLibraryWithSource:options:error:"),
                    src_ns,
                    ptr::null_mut(),
                    &mut err_ns,
                );
                release_obj(src_ns);
            }
            if library.is_null() {
                let desc = if !err_ns.is_null() {
                    nsstring_to_rust(get_id(err_ns, sel(c"localizedDescription")))
                } else {
                    "unknown MSL compile error".to_string()
                };
                release_obj(queue);
                release_obj(device);
                return Err(format!("Metal shader compilation failed: {desc}"));
            }

            // RAII guard so any `?` below releases previously acquired Objective-C objects cleanly.
            struct ObjCleanup(Vec<Id>);
            impl ObjCleanup {
                fn track(&mut self, obj: Id) -> Id {
                    if !obj.is_null() {
                        self.0.push(obj);
                    }
                    obj
                }
                fn disarm(&mut self) {
                    self.0.clear();
                }
            }
            impl Drop for ObjCleanup {
                fn drop(&mut self) {
                    for obj in self.0.drain(..).rev() {
                        unsafe { release_obj(obj) };
                    }
                }
            }
            let mut cleanup = ObjCleanup(vec![device, queue, library]);

            let mut load_fn = |fn_name: &str| -> Result<Id, String> {
                let ns = nsstring(fn_name);
                let f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
                    transmute(objc_msgSend as *const ());
                let func = f(library, sel(c"newFunctionWithName:"), ns);
                release_obj(ns);
                if func.is_null() {
                    Err(format!("Missing Metal shader function `{fn_name}`"))
                } else {
                    Ok(cleanup.track(func))
                }
            };

            let fn_mesh_vs = load_fn("p2l_mesh_vs")?;
            let fn_mesh_fs = load_fn("p2l_mesh_fs")?;
            let fn_full_vs = load_fn("p2l_fullscreen_vs")?;
            let fn_comp_fs = load_fn("p2l_composite_fs")?;
            let fn_line_vs = load_fn("p2l_line_vs")?;
            let fn_line_fs = load_fn("p2l_line_fs")?;
            let fn_point_vs = load_fn("p2l_point_vs")?;
            let fn_point_fs = load_fn("p2l_point_fs")?;
            let fn_down_fs = load_fn("p2l_downsample_fs")?;

            let stencil_disabled = cleanup.track(Self::make_stencil_state(device, None)?);
            let stencil_write_one = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_ALWAYS,
                    MTL_STENCIL_OP_KEEP,
                    MTL_STENCIL_OP_REPLACE,
                    0xff,
                    0xff,
                )),
            )?);
            let stencil_test_one = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_EQUAL,
                    MTL_STENCIL_OP_KEEP,
                    MTL_STENCIL_OP_KEEP,
                    0xff,
                    0x00,
                )),
            )?);
            let stencil_invert_eo = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_ALWAYS,
                    MTL_STENCIL_OP_KEEP,
                    MTL_STENCIL_OP_INVERT,
                    0xff,
                    0xff,
                )),
            )?);
            let stencil_cover_eo = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_NOT_EQUAL,
                    MTL_STENCIL_OP_ZERO,
                    MTL_STENCIL_OP_ZERO,
                    0xff,
                    0xff,
                )),
            )?);
            let stencil_once = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_EQUAL,
                    MTL_STENCIL_OP_KEEP,
                    MTL_STENCIL_OP_INCREMENT_CLAMP,
                    0xff,
                    0xff,
                )),
            )?);

            let sampler_nearest = cleanup.track(Self::make_sampler(
                device,
                MTL_SAMPLER_MIN_MAG_NEAREST,
                MTL_SAMPLER_MIN_MAG_NEAREST,
                MTL_SAMPLER_MIP_NOT_MIPMAPPED,
                1,
            )?);
            let sampler_bilinear = cleanup.track(Self::make_sampler(
                device,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIP_NOT_MIPMAPPED,
                1,
            )?);
            let sampler_trilinear = cleanup.track(Self::make_sampler(
                device,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIP_LINEAR,
                1,
            )?);
            let sampler_aniso4 = cleanup.track(Self::make_sampler(
                device,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIP_LINEAR,
                4,
            )?);
            let sampler_aniso8 = cleanup.track(Self::make_sampler(
                device,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIP_LINEAR,
                8,
            )?);
            let sampler_aniso16 = cleanup.track(Self::make_sampler(
                device,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIN_MAG_LINEAR,
                MTL_SAMPLER_MIP_LINEAR,
                16,
            )?);

            let dummy_tex = Self::create_texture_2d(
                device,
                has_unified_memory,
                1,
                1,
                1,
                1,
                MTL_PIXEL_FORMAT_BGRA8_UNORM,
                MTL_TEXTURE_USAGE_SHADER_READ,
                false,
            );
            if dummy_tex.is_null() {
                return Err("Failed to allocate Metal 1x1 dummy texture".to_string());
            }
            let zero_px = [0u8; 4];
            let replace_f: unsafe extern "C" fn(
                Id,
                Sel,
                MTLRegion,
                NSUInteger,
                *const c_void,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            replace_f(
                dummy_tex,
                sel(c"replaceRegion:mipmapLevel:withBytes:bytesPerRow:"),
                MTLRegion {
                    origin: MTLOrigin { x: 0, y: 0, z: 0 },
                    size: MTLSize {
                        width: 1,
                        height: 1,
                        depth: 1,
                    },
                },
                0,
                zero_px.as_ptr() as *const c_void,
                4,
            );
            cleanup.disarm();

            Ok(Self {
                device,
                queue,
                has_unified_memory,
                adapter_name,
                library,
                fn_mesh_vs,
                fn_mesh_fs,
                fn_full_vs,
                fn_comp_fs,
                fn_line_vs,
                fn_line_fs,
                fn_point_vs,
                fn_point_fs,
                fn_down_fs,
                pipelines: HashMap::new(),
                stencil_disabled,
                stencil_write_one,
                stencil_test_one,
                stencil_invert_eo,
                stencil_cover_eo,
                stencil_once,
                sampler_nearest,
                sampler_bilinear,
                sampler_trilinear,
                sampler_aniso4,
                sampler_aniso8,
                sampler_aniso16,
                dummy_tex,
                next_tex_id: 1,
                textures: HashMap::new(),
                meshes: HashMap::new(),
                layers: Vec::new(),
                mask_offscreen: MtlOffscreen::empty(),
                snapshot_tex: ptr::null_mut(),
                snapshot_w: 0,
                snapshot_h: 0,
                pages: Vec::new(),
                active_page: None,
            })
        }
    }

    unsafe fn make_stencil_state(
        device: Id,
        cfg: Option<(NSUInteger, NSUInteger, NSUInteger, u32, u32)>,
    ) -> Result<Id, String> {
        let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
        let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let set_u32: unsafe extern "C" fn(Id, Sel, u32) = transmute(objc_msgSend as *const ());
        let set_id: unsafe extern "C" fn(Id, Sel, Id) = transmute(objc_msgSend as *const ());
        let create_f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
            transmute(objc_msgSend as *const ());

        let ds_desc = new_f(cls(c"MTLDepthStencilDescriptor"), sel(c"new"));
        if let Some((cmp, sfail, pass_op, read_mask, write_mask)) = cfg {
            let st = new_f(cls(c"MTLStencilDescriptor"), sel(c"new"));
            set_uint(st, sel(c"setStencilCompareFunction:"), cmp);
            set_uint(st, sel(c"setStencilFailureOperation:"), sfail);
            set_uint(st, sel(c"setDepthFailureOperation:"), sfail);
            set_uint(st, sel(c"setDepthStencilPassOperation:"), pass_op);
            set_u32(st, sel(c"setReadMask:"), read_mask);
            set_u32(st, sel(c"setWriteMask:"), write_mask);
            set_id(ds_desc, sel(c"setFrontFaceStencil:"), st);
            set_id(ds_desc, sel(c"setBackFaceStencil:"), st);
            release_obj(st);
        }
        let state = create_f(device, sel(c"newDepthStencilStateWithDescriptor:"), ds_desc);
        release_obj(ds_desc);
        if state.is_null() {
            Err("Failed to create MTLDepthStencilState".to_string())
        } else {
            Ok(state)
        }
    }

    unsafe fn make_sampler(
        device: Id,
        min_f: NSUInteger,
        mag_f: NSUInteger,
        mip_f: NSUInteger,
        aniso: NSUInteger,
    ) -> Result<Id, String> {
        let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
        let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let create_f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
            transmute(objc_msgSend as *const ());

        let desc = new_f(cls(c"MTLSamplerDescriptor"), sel(c"new"));
        set_uint(desc, sel(c"setMinFilter:"), min_f);
        set_uint(desc, sel(c"setMagFilter:"), mag_f);
        set_uint(desc, sel(c"setMipFilter:"), mip_f);
        set_uint(desc, sel(c"setSAddressMode:"), MTL_SAMPLER_ADDR_CLAMP_TO_EDGE);
        set_uint(desc, sel(c"setTAddressMode:"), MTL_SAMPLER_ADDR_CLAMP_TO_EDGE);
        set_uint(desc, sel(c"setMaxAnisotropy:"), aniso);
        let state = create_f(device, sel(c"newSamplerStateWithDescriptor:"), desc);
        release_obj(desc);
        if state.is_null() {
            Err("Failed to create MTLSamplerState".to_string())
        } else {
            Ok(state)
        }
    }

    #[allow(clippy::too_many_arguments)]
    unsafe fn create_texture_2d(
        device: Id,
        unified_mem: bool,
        width: u32,
        height: u32,
        mip_levels: u32,
        samples: u32,
        format: NSUInteger,
        usage: NSUInteger,
        gpu_only_private: bool,
    ) -> Id {
        let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
        let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let create_f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
            transmute(objc_msgSend as *const ());

        let desc = new_f(cls(c"MTLTextureDescriptor"), sel(c"new"));
        set_uint(
            desc,
            sel(c"setTextureType:"),
            if samples > 1 {
                MTL_TEXTURE_TYPE_2D_MULTISAMPLE
            } else {
                MTL_TEXTURE_TYPE_2D
            },
        );
        set_uint(desc, sel(c"setPixelFormat:"), format);
        set_uint(desc, sel(c"setWidth:"), width.max(1) as NSUInteger);
        set_uint(desc, sel(c"setHeight:"), height.max(1) as NSUInteger);
        set_uint(desc, sel(c"setMipmapLevelCount:"), mip_levels.max(1) as NSUInteger);
        set_uint(desc, sel(c"setSampleCount:"), samples.max(1) as NSUInteger);
        set_uint(desc, sel(c"setUsage:"), usage);
        #[cfg(target_os = "macos")]
        let storage = if gpu_only_private || samples > 1 || format == MTL_PIXEL_FORMAT_STENCIL8 {
            MTL_STORAGE_MODE_PRIVATE
        } else if unified_mem {
            MTL_STORAGE_MODE_SHARED
        } else {
            MTL_STORAGE_MODE_MANAGED
        };
        #[cfg(target_os = "ios")]
        let storage = {
            let _ = unified_mem;
            if gpu_only_private || samples > 1 || format == MTL_PIXEL_FORMAT_STENCIL8 {
                MTL_STORAGE_MODE_PRIVATE
            } else {
                MTL_STORAGE_MODE_SHARED
            }
        };
        set_uint(desc, sel(c"setStorageMode:"), storage);
        let tex = create_f(device, sel(c"newTextureWithDescriptor:"), desc);
        release_obj(desc);
        tex
    }

    unsafe fn supports_sample_count(&self, count: u32) -> bool {
        let f: unsafe extern "C" fn(Id, Sel, NSUInteger) -> ObjcBool =
            transmute(objc_msgSend as *const ());
        objc_bool_is_true(f(
            self.device,
            sel(c"supportsTextureSampleCount:"),
            count as NSUInteger,
        ))
    }

    unsafe fn pipeline_for(&mut self, key: PipelineKey) -> Option<Id> {
        if let Some(&pso) = self.pipelines.get(&key) {
            return Some(pso);
        }
        let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
        let set_id: unsafe extern "C" fn(Id, Sel, Id) = transmute(objc_msgSend as *const ());
        let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let set_bool: unsafe extern "C" fn(Id, Sel, ObjcBool) =
            transmute(objc_msgSend as *const ());
        let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
        let get_at: unsafe extern "C" fn(Id, Sel, NSUInteger) -> Id =
            transmute(objc_msgSend as *const ());
        let make_pso: unsafe extern "C" fn(Id, Sel, Id, *mut Id) -> Id =
            transmute(objc_msgSend as *const ());

        let (vs, fs) = match key.program {
            0 => (self.fn_mesh_vs, self.fn_mesh_fs),
            1 => (self.fn_full_vs, self.fn_comp_fs),
            2 => (self.fn_line_vs, self.fn_line_fs),
            3 => (self.fn_point_vs, self.fn_point_fs),
            _ => (self.fn_full_vs, self.fn_down_fs),
        };
        let desc = new_f(cls(c"MTLRenderPipelineDescriptor"), sel(c"new"));
        set_id(desc, sel(c"setVertexFunction:"), vs);
        set_id(desc, sel(c"setFragmentFunction:"), fs);
        set_uint(
            desc,
            sel(c"setRasterSampleCount:"),
            key.samples.max(1) as NSUInteger,
        );
        if key.stencil_attached {
            set_uint(
                desc,
                sel(c"setStencilAttachmentPixelFormat:"),
                MTL_PIXEL_FORMAT_STENCIL8,
            );
        }
        let attachments = get_id(desc, sel(c"colorAttachments"));
        let att0 = get_at(attachments, sel(c"objectAtIndexedSubscript:"), 0);
        set_uint(att0, sel(c"setPixelFormat:"), MTL_PIXEL_FORMAT_BGRA8_UNORM);
        set_uint(
            att0,
            sel(c"setWriteMask:"),
            if key.color_write {
                MTL_COLOR_WRITE_MASK_ALL
            } else {
                MTL_COLOR_WRITE_MASK_NONE
            },
        );
        match key.blend {
            0 => set_bool(att0, sel(c"setBlendingEnabled:"), to_objc_bool(false)),
            1 => {
                set_bool(att0, sel(c"setBlendingEnabled:"), to_objc_bool(true));
                set_uint(att0, sel(c"setSourceRGBBlendFactor:"), MTL_BLEND_FACTOR_ONE);
                set_uint(
                    att0,
                    sel(c"setDestinationRGBBlendFactor:"),
                    MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                );
                set_uint(att0, sel(c"setSourceAlphaBlendFactor:"), MTL_BLEND_FACTOR_ONE);
                set_uint(
                    att0,
                    sel(c"setDestinationAlphaBlendFactor:"),
                    MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                );
            }
            2 => {
                set_bool(att0, sel(c"setBlendingEnabled:"), to_objc_bool(true));
                set_uint(att0, sel(c"setSourceRGBBlendFactor:"), MTL_BLEND_FACTOR_ONE);
                set_uint(
                    att0,
                    sel(c"setDestinationRGBBlendFactor:"),
                    MTL_BLEND_FACTOR_ONE,
                );
                set_uint(
                    att0,
                    sel(c"setSourceAlphaBlendFactor:"),
                    MTL_BLEND_FACTOR_ZERO,
                );
                set_uint(
                    att0,
                    sel(c"setDestinationAlphaBlendFactor:"),
                    MTL_BLEND_FACTOR_ONE,
                );
            }
            _ => {
                set_bool(att0, sel(c"setBlendingEnabled:"), to_objc_bool(true));
                set_uint(
                    att0,
                    sel(c"setSourceRGBBlendFactor:"),
                    MTL_BLEND_FACTOR_DST_COLOR,
                );
                set_uint(
                    att0,
                    sel(c"setDestinationRGBBlendFactor:"),
                    MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                );
                set_uint(
                    att0,
                    sel(c"setSourceAlphaBlendFactor:"),
                    MTL_BLEND_FACTOR_ZERO,
                );
                set_uint(
                    att0,
                    sel(c"setDestinationAlphaBlendFactor:"),
                    MTL_BLEND_FACTOR_ONE,
                );
            }
        }
        let mut err: Id = ptr::null_mut();
        let pso = make_pso(
            self.device,
            sel(c"newRenderPipelineStateWithDescriptor:error:"),
            desc,
            &mut err,
        );
        release_obj(desc);
        if pso.is_null() {
            None
        } else {
            self.pipelines.insert(key, pso);
            Some(pso)
        }
    }

    unsafe fn reclaim_pages(&mut self) {
        let get_status: unsafe extern "C" fn(Id, Sel) -> NSUInteger =
            transmute(objc_msgSend as *const ());
        for page in &mut self.pages {
            if !page.in_flight_cmd.is_null() {
                let status = get_status(page.in_flight_cmd, sel(c"status"));
                if status >= 4 {
                    release_obj(page.in_flight_cmd);
                    page.in_flight_cmd = ptr::null_mut();
                    page.used = 0;
                }
            } else {
                page.used = 0;
            }
        }
        self.active_page = None;
    }

    unsafe fn alloc_upload_bytes(&mut self, data: &[u8]) -> Option<(Id, NSUInteger)> {
        let len = data.len().max(16);
        let aligned = (len + 255) & !255;
        if let Some(idx) = self.active_page {
            let p = &mut self.pages[idx];
            if p.used + aligned <= p.cap {
                let off = p.used;
                ptr::copy_nonoverlapping(data.as_ptr(), p.ptr.add(off), data.len());
                p.used += aligned;
                return Some((p.buf, off));
            }
        }
        if let Some(idx) = self
            .pages
            .iter()
            .position(|p| p.in_flight_cmd.is_null() && p.used + aligned <= p.cap)
        {
            self.active_page = Some(idx);
            let p = &mut self.pages[idx];
            let off = p.used;
            ptr::copy_nonoverlapping(data.as_ptr(), p.ptr.add(off), data.len());
            p.used += aligned;
            return Some((p.buf, off));
        }
        let cap = aligned.max(1024 * 1024);
        let new_buf: unsafe extern "C" fn(Id, Sel, NSUInteger, NSUInteger) -> Id =
            transmute(objc_msgSend as *const ());
        let get_contents: unsafe extern "C" fn(Id, Sel) -> *mut u8 =
            transmute(objc_msgSend as *const ());
        let buf = new_buf(
            self.device,
            sel(c"newBufferWithLength:options:"),
            cap,
            MTL_RESOURCE_STORAGE_MODE_SHARED,
        );
        if buf.is_null() {
            return None;
        }
        let ptr_mem = get_contents(buf, sel(c"contents"));
        if ptr_mem.is_null() {
            release_obj(buf);
            return None;
        }
        ptr::copy_nonoverlapping(data.as_ptr(), ptr_mem, data.len());
        let idx = self.pages.len();
        self.pages.push(SharedPage {
            buf,
            ptr: ptr_mem,
            cap,
            used: aligned,
            in_flight_cmd: ptr::null_mut(),
        });
        self.active_page = Some(idx);
        Some((buf, 0))
    }

    unsafe fn tag_used_pages(&mut self, cmd_buf: Id) {
        for page in &mut self.pages {
            if page.used > 0 && page.in_flight_cmd.is_null() {
                page.in_flight_cmd = retain_obj(cmd_buf);
            }
        }
        self.active_page = None;
    }

    unsafe fn ensure_offscreen(
        device: Id,
        unified: bool,
        off: &mut MtlOffscreen,
        w: u32,
        h: u32,
        with_stencil: bool,
    ) -> bool {
        if !off.color_tex.is_null() && off.width >= w && off.height >= h {
            return true;
        }
        let nw = w.max(off.width).max(64);
        let nh = h.max(off.height).max(64);
        off.release();
        off.color_tex = Self::create_texture_2d(
            device,
            unified,
            nw,
            nh,
            1,
            1,
            MTL_PIXEL_FORMAT_BGRA8_UNORM,
            MTL_TEXTURE_USAGE_RENDER_TARGET | MTL_TEXTURE_USAGE_SHADER_READ,
            true,
        );
        if off.color_tex.is_null() {
            return false;
        }
        if with_stencil {
            off.stencil_tex = Self::create_texture_2d(
                device,
                unified,
                nw,
                nh,
                1,
                1,
                MTL_PIXEL_FORMAT_STENCIL8,
                MTL_TEXTURE_USAGE_RENDER_TARGET,
                true,
            );
            if off.stencil_tex.is_null() {
                off.release();
                return false;
            }
        }
        off.width = nw;
        off.height = nh;
        true
    }

    unsafe fn ensure_snapshot(&mut self, w: u32, h: u32) -> bool {
        if !self.snapshot_tex.is_null() && self.snapshot_w >= w && self.snapshot_h >= h {
            return true;
        }
        let nw = w.max(self.snapshot_w).max(64);
        let nh = h.max(self.snapshot_h).max(64);
        release_obj(self.snapshot_tex);
        self.snapshot_tex = Self::create_texture_2d(
            self.device,
            self.has_unified_memory,
            nw,
            nh,
            1,
            1,
            MTL_PIXEL_FORMAT_BGRA8_UNORM,
            MTL_TEXTURE_USAGE_SHADER_READ | MTL_TEXTURE_USAGE_RENDER_TARGET,
            true,
        );
        if self.snapshot_tex.is_null() {
            self.snapshot_w = 0;
            self.snapshot_h = 0;
            false
        } else {
            self.snapshot_w = nw;
            self.snapshot_h = nh;
            true
        }
    }

    #[inline]
    fn sampler_for(&self, tex: &MtlTextureEntry, nearest_mag: bool) -> Id {
        if nearest_mag || tex.filtering == FILTER_NEAREST {
            return self.sampler_nearest;
        }
        if !tex.mipmapped || tex.filtering < FILTER_TRILINEAR {
            return self.sampler_bilinear;
        }
        match tex.filtering {
            f if f >= FILTER_ANISO_16X => self.sampler_aniso16,
            f if f >= FILTER_ANISO_8X => self.sampler_aniso8,
            f if f >= FILTER_ANISO_4X => self.sampler_aniso4,
            _ => self.sampler_trilinear,
        }
    }
}

impl GpuBackend for MetalBackend {
    type Target = MetalTarget;

    fn backend_kind(&self) -> i32 {
        BACKEND_METAL
    }

    fn adapter_name_cstr(&self) -> &CStr {
        &self.adapter_name
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        let first = mips.first()?;
        if first.width == 0 || first.height == 0 {
            return None;
        }
        let _pool = AutoreleasePool::new();
        unsafe {
            let tex = Self::create_texture_2d(
                self.device,
                self.has_unified_memory,
                first.width,
                first.height,
                mips.len() as u32,
                1,
                MTL_PIXEL_FORMAT_BGRA8_UNORM,
                MTL_TEXTURE_USAGE_SHADER_READ,
                false,
            );
            if tex.is_null() {
                return None;
            }
            let replace_f: unsafe extern "C" fn(
                Id,
                Sel,
                MTLRegion,
                NSUInteger,
                *const c_void,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());

            for (level, mip) in mips.iter().enumerate() {
                let row_bytes = (mip.width as usize) * 4;
                let total = row_bytes * (mip.height as usize);
                if mip.bgra_premul.len() >= total {
                    let region = MTLRegion {
                        origin: MTLOrigin { x: 0, y: 0, z: 0 },
                        size: MTLSize {
                            width: mip.width as NSUInteger,
                            height: mip.height as NSUInteger,
                            depth: 1,
                        },
                    };
                    replace_f(
                        tex,
                        sel(c"replaceRegion:mipmapLevel:withBytes:bytesPerRow:"),
                        region,
                        level,
                        mip.bgra_premul.as_ptr() as *const c_void,
                        row_bytes,
                    );
                } else {
                    let zeros = vec![0u8; total];
                    let region = MTLRegion {
                        origin: MTLOrigin { x: 0, y: 0, z: 0 },
                        size: MTLSize {
                            width: mip.width as NSUInteger,
                            height: mip.height as NSUInteger,
                            depth: 1,
                        },
                    };
                    replace_f(
                        tex,
                        sel(c"replaceRegion:mipmapLevel:withBytes:bytesPerRow:"),
                        region,
                        level,
                        zeros.as_ptr() as *const c_void,
                        row_bytes,
                    );
                }
            }
            let id = self.next_tex_id;
            self.next_tex_id = self.next_tex_id.checked_add(1)?;
            self.textures.insert(
                id,
                MtlTextureEntry {
                    tex,
                    width: first.width,
                    height: first.height,
                    mipmapped: mips.len() > 1,
                    filtering,
                },
            );
            Some(id)
        }
    }

    fn update_texture(
        &mut self,
        tex_id: u32,
        x: u32,
        y: u32,
        w: u32,
        h: u32,
        bgra_premul: &[u8],
    ) -> bool {
        let _pool = AutoreleasePool::new();
        let Some(entry) = self.textures.get(&tex_id) else { return false };
        let (Some(x_end), Some(y_end)) = (x.checked_add(w), y.checked_add(h)) else {
            return false;
        };
        if w == 0 || h == 0 || x_end > entry.width || y_end > entry.height {
            return false;
        }
        let Some(row_bytes) = (w as usize).checked_mul(4) else {
            return false;
        };
        let Some(total_bytes) = row_bytes.checked_mul(h as usize) else {
            return false;
        };
        if bgra_premul.len() < total_bytes {
            return false;
        }
        let tex = entry.tex;
        let mipmapped = entry.mipmapped;
        unsafe {
            let replace_f: unsafe extern "C" fn(
                Id,
                Sel,
                MTLRegion,
                NSUInteger,
                *const c_void,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            let region = MTLRegion {
                origin: MTLOrigin {
                    x: x as NSUInteger,
                    y: y as NSUInteger,
                    z: 0,
                },
                size: MTLSize {
                    width: w as NSUInteger,
                    height: h as NSUInteger,
                    depth: 1,
                },
            };
            replace_f(
                tex,
                sel(c"replaceRegion:mipmapLevel:withBytes:bytesPerRow:"),
                region,
                0,
                bgra_premul.as_ptr() as *const c_void,
                row_bytes,
            );
            if mipmapped {
                let get_id: unsafe extern "C" fn(Id, Sel) -> Id =
                    transmute(objc_msgSend as *const ());
                let set_id: unsafe extern "C" fn(Id, Sel, Id) =
                    transmute(objc_msgSend as *const ());
                let call0: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
                let cmd = get_id(self.queue, sel(c"commandBuffer"));
                if !cmd.is_null() {
                    let blit = get_id(cmd, sel(c"blitCommandEncoder"));
                    if !blit.is_null() {
                        set_id(blit, sel(c"generateMipmapsForTexture:"), tex);
                        call0(blit, sel(c"endEncoding"));
                    }
                    call0(cmd, sel(c"commit"));
                }
            }
        }
        true
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(entry) = self.textures.get_mut(&tex_id) else { return false };
        entry.filtering = filtering;
        true
    }

    fn free_texture(&mut self, tex_id: u32) {
        self.textures.remove(&tex_id);
    }

    fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool {
        if mesh_id == 0 {
            return false;
        }
        let _pool = AutoreleasePool::new();
        let device = self.device;
        let entry = self.meshes.entry(mesh_id).or_default();
        unsafe {
            let new_buf: unsafe extern "C" fn(Id, Sel, *const c_void, NSUInteger, NSUInteger) -> Id =
                transmute(objc_msgSend as *const ());
            let get_contents: unsafe extern "C" fn(Id, Sel) -> *mut u8 =
                transmute(objc_msgSend as *const ());

            let sync_buf = |buf: &mut Id, cap: &mut usize, bytes: &[u8]| -> bool {
                let len = bytes.len().max(16);
                if buf.is_null() || len > *cap {
                    release_obj(*buf);
                    let alloc_len = (len + 63) & !63;
                    let empty_alloc: unsafe extern "C" fn(Id, Sel, NSUInteger, NSUInteger) -> Id =
                        transmute(objc_msgSend as *const ());
                    *buf = empty_alloc(
                        device,
                        sel(c"newBufferWithLength:options:"),
                        alloc_len,
                        MTL_RESOURCE_STORAGE_MODE_SHARED,
                    );
                    if buf.is_null() {
                        *cap = 0;
                        return false;
                    }
                    *cap = alloc_len;
                }
                if !bytes.is_empty() {
                    let dst = get_contents(*buf, sel(c"contents"));
                    if dst.is_null() {
                        return false;
                    }
                    ptr::copy_nonoverlapping(bytes.as_ptr(), dst, bytes.len());
                }
                let _ = new_buf;
                true
            };

            if let Some(p) = positions {
                let bytes = std::slice::from_raw_parts(p.as_ptr() as *const u8, p.len() * 4);
                // Always replace the position buffer when resized or while in flight to avoid race on shared UMA.
                release_obj(entry.pos_buf);
                entry.pos_buf = ptr::null_mut();
                entry.pos_cap = 0;
                if !sync_buf(&mut entry.pos_buf, &mut entry.pos_cap, bytes) {
                    return false;
                }
            }
            if let Some(u) = uvs {
                let bytes = std::slice::from_raw_parts(u.as_ptr() as *const u8, u.len() * 4);
                release_obj(entry.uv_buf);
                entry.uv_buf = ptr::null_mut();
                entry.uv_cap = 0;
                if !sync_buf(&mut entry.uv_buf, &mut entry.uv_cap, bytes) {
                    return false;
                }
            }
            if let Some(idx) = indices {
                let bytes = std::slice::from_raw_parts(idx.as_ptr() as *const u8, idx.len() * 4);
                release_obj(entry.idx_buf);
                entry.idx_buf = ptr::null_mut();
                entry.idx_cap = 0;
                if !sync_buf(&mut entry.idx_buf, &mut entry.idx_cap, bytes) {
                    return false;
                }
                entry.idx_count = idx.len() as u32;
            }
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        self.meshes.remove(&mesh_id);
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(MetalTarget {
            capacity_width: 0,
            capacity_height: 0,
            effective_samples: 1,
            effective_scale: 1,
            resolve_tex: ptr::null_mut(),
            msaa_color_tex: ptr::null_mut(),
            ssaa_color_tex: ptr::null_mut(),
            stencil_tex: ptr::null_mut(),
            last_cmd_buf: ptr::null_mut(),
        })
    }

    fn ensure_target(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        samples: u32,
        scale: u32,
    ) -> Option<TargetInfo> {
        let _pool = AutoreleasePool::new();
        let w = width.max(1);
        let h = height.max(1);
        let cap_w = ((w.max(target.capacity_width) + 63) / 64) * 64;
        let cap_h = ((h.max(target.capacity_height) + 63) / 64) * 64;

        let eff_scale = if scale >= 2 && cap_w <= 8192 && cap_h <= 8192 { 2 } else { 1 };
        let eff_samples = unsafe {
            if eff_scale > 1 || samples <= 1 {
                1
            } else if samples >= 8 && self.supports_sample_count(8) {
                8
            } else if samples >= 4 && self.supports_sample_count(4) {
                4
            } else if samples >= 2 && self.supports_sample_count(2) {
                2
            } else {
                1
            }
        };

        let needs_rebuild = target.resolve_tex.is_null()
            || cap_w != target.capacity_width
            || cap_h != target.capacity_height
            || eff_samples != target.effective_samples
            || eff_scale != target.effective_scale;

        if needs_rebuild {
            target.release_all();
            unsafe {
                target.resolve_tex = Self::create_texture_2d(
                    self.device,
                    self.has_unified_memory,
                    cap_w,
                    cap_h,
                    1,
                    1,
                    MTL_PIXEL_FORMAT_BGRA8_UNORM,
                    MTL_TEXTURE_USAGE_RENDER_TARGET | MTL_TEXTURE_USAGE_SHADER_READ,
                    false,
                );
                if target.resolve_tex.is_null() {
                    return None;
                }
                let draw_w = cap_w * eff_scale;
                let draw_h = cap_h * eff_scale;
                if eff_samples > 1 {
                    target.msaa_color_tex = Self::create_texture_2d(
                        self.device,
                        self.has_unified_memory,
                        draw_w,
                        draw_h,
                        1,
                        eff_samples,
                        MTL_PIXEL_FORMAT_BGRA8_UNORM,
                        MTL_TEXTURE_USAGE_RENDER_TARGET,
                        true,
                    );
                    if target.msaa_color_tex.is_null() {
                        target.release_all();
                        return None;
                    }
                } else if eff_scale > 1 {
                    target.ssaa_color_tex = Self::create_texture_2d(
                        self.device,
                        self.has_unified_memory,
                        draw_w,
                        draw_h,
                        1,
                        1,
                        MTL_PIXEL_FORMAT_BGRA8_UNORM,
                        MTL_TEXTURE_USAGE_RENDER_TARGET | MTL_TEXTURE_USAGE_SHADER_READ,
                        true,
                    );
                    if target.ssaa_color_tex.is_null() {
                        target.release_all();
                        return None;
                    }
                }
                target.stencil_tex = Self::create_texture_2d(
                    self.device,
                    self.has_unified_memory,
                    draw_w,
                    draw_h,
                    1,
                    eff_samples,
                    MTL_PIXEL_FORMAT_STENCIL8,
                    MTL_TEXTURE_USAGE_RENDER_TARGET,
                    true,
                );
                if target.stencil_tex.is_null() {
                    target.release_all();
                    return None;
                }
                target.capacity_width = cap_w;
                target.capacity_height = cap_h;
                target.effective_samples = eff_samples;
                target.effective_scale = eff_scale;
            }
        }

        Some(TargetInfo {
            native_texture: target.resolve_tex as u64,
            capacity_width: target.capacity_width,
            capacity_height: target.capacity_height,
            native_format: MTL_PIXEL_FORMAT_BGRA8_UNORM as i32,
            effective_samples: target.effective_samples,
            effective_scale: target.effective_scale,
        })
    }

    fn read_target_pixels(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        out_rgba_premul: &mut [u8],
    ) -> bool {
        let w = width as usize;
        let h = height as usize;
        if target.resolve_tex.is_null()
            || w == 0
            || h == 0
            || width > target.capacity_width
            || height > target.capacity_height
            || out_rgba_premul.len() < w * h * 4
        {
            return false;
        }
        let _pool = AutoreleasePool::new();
        unsafe {
            let call0: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
            let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
            let set_id: unsafe extern "C" fn(Id, Sel, Id) = transmute(objc_msgSend as *const ());

            #[cfg(target_os = "macos")]
            if !self.has_unified_memory {
                let sync_cmd = get_id(self.queue, sel(c"commandBuffer"));
                if sync_cmd.is_null() {
                    return false;
                }
                let blit = get_id(sync_cmd, sel(c"blitCommandEncoder"));
                if blit.is_null() {
                    return false;
                }
                set_id(blit, sel(c"synchronizeResource:"), target.resolve_tex);
                call0(blit, sel(c"endEncoding"));
                call0(sync_cmd, sel(c"commit"));
                call0(sync_cmd, sel(c"waitUntilCompleted"));
            } else if !target.last_cmd_buf.is_null() {
                call0(target.last_cmd_buf, sel(c"waitUntilCompleted"));
            }
            #[cfg(target_os = "ios")]
            {
                let _ = (get_id, set_id);
                if !target.last_cmd_buf.is_null() {
                    call0(target.last_cmd_buf, sel(c"waitUntilCompleted"));
                }
            }

            let get_bytes: unsafe extern "C" fn(
                Id,
                Sel,
                *mut c_void,
                NSUInteger,
                MTLRegion,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            let region = MTLRegion {
                origin: MTLOrigin { x: 0, y: 0, z: 0 },
                size: MTLSize {
                    width: w,
                    height: h,
                    depth: 1,
                },
            };
            get_bytes(
                target.resolve_tex,
                sel(c"getBytes:bytesPerRow:fromRegion:mipmapLevel:"),
                out_rgba_premul.as_mut_ptr() as *mut c_void,
                w * 4,
                region,
                0,
            );
            // Swap BGRA8 -> RGBA8 in place.
            for px in out_rgba_premul[..w * h * 4].chunks_exact_mut(4) {
                px.swap(0, 2);
            }
        }
        true
    }

    fn destroy_target(&mut self, mut target: Self::Target) {
        target.release_all();
    }

    fn execute_frame(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        scratch: &FrameScratch,
        ops: &[LowOp],
    ) -> bool {
        if target.resolve_tex.is_null()
            || width == 0
            || height == 0
            || width > target.capacity_width
            || height > target.capacity_height
        {
            return false;
        }
        if ops.is_empty() {
            return true;
        }
        let _pool = AutoreleasePool::new();
        let scale = target.effective_scale.max(1);
        let (Some(draw_w), Some(draw_h)) = (width.checked_mul(scale), height.checked_mul(scale))
        else {
            return false;
        };
        let clamp_scissor = |rect: [u32; 4], max_w: u32, max_h: u32| -> Option<MTLScissorRect> {
            if rect[2] == 0 || rect[3] == 0 || rect[0] >= max_w || rect[1] >= max_h {
                return None;
            }
            let w = rect[2].min(max_w - rect[0]);
            let h = rect[3].min(max_h - rect[1]);
            if w == 0 || h == 0 {
                return None;
            }
            Some(MTLScissorRect {
                x: rect[0] as NSUInteger,
                y: rect[1] as NSUInteger,
                width: w as NSUInteger,
                height: h as NSUInteger,
            })
        };

        unsafe {
            self.reclaim_pages();
            let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
            let call0: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
            let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
            let set_id: unsafe extern "C" fn(Id, Sel, Id) = transmute(objc_msgSend as *const ());
            let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let set_u32: unsafe extern "C" fn(Id, Sel, u32) = transmute(objc_msgSend as *const ());
            let set_clear_col: unsafe extern "C" fn(Id, Sel, MTLClearColor) =
                transmute(objc_msgSend as *const ());
            let get_at: unsafe extern "C" fn(Id, Sel, NSUInteger) -> Id =
                transmute(objc_msgSend as *const ());
            let enc_with_desc: unsafe extern "C" fn(Id, Sel, Id) -> Id =
                transmute(objc_msgSend as *const ());
            let set_vp: unsafe extern "C" fn(Id, Sel, MTLViewport) =
                transmute(objc_msgSend as *const ());
            let set_sc: unsafe extern "C" fn(Id, Sel, MTLScissorRect) =
                transmute(objc_msgSend as *const ());
            let set_buf: unsafe extern "C" fn(Id, Sel, Id, NSUInteger, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let set_bytes: unsafe extern "C" fn(Id, Sel, *const c_void, NSUInteger, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let set_tex: unsafe extern "C" fn(Id, Sel, Id, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let set_samp: unsafe extern "C" fn(Id, Sel, Id, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let draw_indexed: unsafe extern "C" fn(
                Id,
                Sel,
                NSUInteger,
                NSUInteger,
                NSUInteger,
                Id,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            let draw_prims: unsafe extern "C" fn(Id, Sel, NSUInteger, NSUInteger, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let draw_instanced: unsafe extern "C" fn(
                Id,
                Sel,
                NSUInteger,
                NSUInteger,
                NSUInteger,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            let blit_copy: unsafe extern "C" fn(
                Id,
                Sel,
                Id,
                NSUInteger,
                NSUInteger,
                MTLOrigin,
                MTLSize,
                Id,
                NSUInteger,
                NSUInteger,
                MTLOrigin,
            ) = transmute(objc_msgSend as *const ());

            let cmd_buf = get_id(self.queue, sel(c"commandBuffer"));
            if cmd_buf.is_null() {
                return false;
            }

            let mut encoder: Id = ptr::null_mut();
            let mut active_pass = PassTarget::Root;
            let mut active_samples: u8 = 1;
            let mut active_has_stencil = false;
            let mut root_touched = false;

            let close_encoder = |enc: &mut Id| {
                if !enc.is_null() {
                    call0(*enc, sel(c"endEncoding"));
                    *enc = ptr::null_mut();
                }
            };

            let open_pass = |this: &mut Self,
                             enc: &mut Id,
                             pass: PassTarget,
                             clear_full: bool,
                             clear_stencil: bool,
                             final_pass_hint: bool|
             -> Option<(u8, bool)> {
                close_encoder(enc);
                let (color_tex, resolve_tex, stencil_tex, samples): (Id, Id, Id, u8) = match pass {
                    PassTarget::Root => {
                        if target.effective_samples > 1 {
                            (
                                target.msaa_color_tex,
                                target.resolve_tex,
                                target.stencil_tex,
                                target.effective_samples as u8,
                            )
                        } else if target.effective_scale > 1 {
                            (
                                target.ssaa_color_tex,
                                ptr::null_mut(),
                                target.stencil_tex,
                                1,
                            )
                        } else {
                            (target.resolve_tex, ptr::null_mut(), target.stencil_tex, 1)
                        }
                    }
                    PassTarget::Layer(d) => {
                        while this.layers.len() <= d as usize {
                            this.layers.push(MtlOffscreen::empty());
                        }
                        if !Self::ensure_offscreen(
                            this.device,
                            this.has_unified_memory,
                            &mut this.layers[d as usize],
                            draw_w,
                            draw_h,
                            true,
                        ) {
                            return None;
                        }
                        let l = &this.layers[d as usize];
                        (l.color_tex, ptr::null_mut(), l.stencil_tex, 1)
                    }
                    PassTarget::Mask => {
                        if !Self::ensure_offscreen(
                            this.device,
                            this.has_unified_memory,
                            &mut this.mask_offscreen,
                            draw_w,
                            draw_h,
                            false,
                        ) {
                            return None;
                        }
                        (
                            this.mask_offscreen.color_tex,
                            ptr::null_mut(),
                            ptr::null_mut(),
                            1,
                        )
                    }
                };

                let rp_desc = new_f(cls(c"MTLRenderPassDescriptor"), sel(c"new"));
                let col_arr = get_id(rp_desc, sel(c"colorAttachments"));
                let col0 = get_at(col_arr, sel(c"objectAtIndexedSubscript:"), 0);
                set_id(col0, sel(c"setTexture:"), color_tex);
                set_uint(
                    col0,
                    sel(c"setLoadAction:"),
                    if clear_full {
                        MTL_LOAD_ACTION_CLEAR
                    } else {
                        MTL_LOAD_ACTION_LOAD
                    },
                );
                if clear_full {
                    set_clear_col(
                        col0,
                        sel(c"setClearColor:"),
                        MTLClearColor {
                            red: 0.0,
                            green: 0.0,
                            blue: 0.0,
                            alpha: 0.0,
                        },
                    );
                }
                if !resolve_tex.is_null() {
                    set_id(col0, sel(c"setResolveTexture:"), resolve_tex);
                    set_uint(
                        col0,
                        sel(c"setStoreAction:"),
                        if final_pass_hint {
                            MTL_STORE_ACTION_MULTISAMPLE_RESOLVE
                        } else {
                            MTL_STORE_ACTION_STORE_AND_MULTISAMPLE_RESOLVE
                        },
                    );
                } else {
                    set_uint(col0, sel(c"setStoreAction:"), MTL_STORE_ACTION_STORE);
                }

                let has_stencil = !stencil_tex.is_null();
                if has_stencil {
                    let st_att = get_id(rp_desc, sel(c"stencilAttachment"));
                    set_id(st_att, sel(c"setTexture:"), stencil_tex);
                    set_uint(
                        st_att,
                        sel(c"setLoadAction:"),
                        if clear_stencil {
                            MTL_LOAD_ACTION_CLEAR
                        } else {
                            MTL_LOAD_ACTION_LOAD
                        },
                    );
                    if clear_stencil {
                        set_u32(st_att, sel(c"setClearStencil:"), 0);
                    }
                    set_uint(st_att, sel(c"setStoreAction:"), MTL_STORE_ACTION_STORE);
                }

                let new_enc = enc_with_desc(
                    cmd_buf,
                    sel(c"renderCommandEncoderWithDescriptor:"),
                    rp_desc,
                );
                release_obj(rp_desc);
                if new_enc.is_null() {
                    return None;
                }
                set_vp(
                    new_enc,
                    sel(c"setViewport:"),
                    MTLViewport {
                        origin_x: 0.0,
                        origin_y: 0.0,
                        width: draw_w as f64,
                        height: draw_h as f64,
                        znear: 0.0,
                        zfar: 1.0,
                    },
                );
                set_uint(
                    new_enc,
                    sel(c"setFrontFacingWinding:"),
                    MTL_WINDING_COUNTER_CLOCKWISE,
                );
                *enc = new_enc;
                Some((samples, has_stencil))
            };

            let _ = MTL_STORE_ACTION_DONT_CARE;
            let _ = NSInteger::default();

            for (op_idx, op) in ops.iter().enumerate() {
                let is_last_pass_start = !ops[op_idx + 1..]
                    .iter()
                    .any(|next| matches!(next, LowOp::BeginPass { .. } | LowOp::CompositeLayer { .. } | LowOp::ClearStencil));

                match *op {
                    LowOp::BeginPass {
                        pass,
                        clear_color,
                        clear_stencil,
                    } => {
                        active_pass = pass;
                        if matches!(pass, PassTarget::Root) {
                            root_touched = true;
                        }
                        let is_full_clear = matches!(
                            clear_color,
                            Some([0, 0, cw, ch]) if cw >= draw_w && ch >= draw_h
                        );
                        let Some((s, hs)) = open_pass(
                            self,
                            &mut encoder,
                            pass,
                            is_full_clear,
                            clear_stencil,
                            is_last_pass_start && matches!(pass, PassTarget::Root),
                        ) else {
                            close_encoder(&mut encoder);
                            return false;
                        };
                        active_samples = s;
                        active_has_stencil = hs;

                        // Sub-rect transparent clear via blending-disabled full-screen triangle clipped to scissor.
                        if let Some(rect) = clear_color {
                            if !is_full_clear {
                                if let Some(mtl_sc) = clamp_scissor(rect, draw_w, draw_h) {
                                    let clear_quad_verts: [f32; 12] = [
                                        0.0,
                                        0.0,
                                        draw_w as f32,
                                        0.0,
                                        0.0,
                                        draw_h as f32,
                                        draw_w as f32,
                                        0.0,
                                        draw_w as f32,
                                        draw_h as f32,
                                        0.0,
                                        draw_h as f32,
                                    ];
                                    let clear_idx: [u32; 6] = [0, 1, 2, 3, 4, 5];
                                    if let (Some((vb, v_off)), Some((ib, i_off)), Some(pso)) = (
                                        self.alloc_upload_bytes(std::slice::from_raw_parts(
                                            clear_quad_verts.as_ptr() as *const u8,
                                            48,
                                        )),
                                        self.alloc_upload_bytes(std::slice::from_raw_parts(
                                            clear_idx.as_ptr() as *const u8,
                                            24,
                                        )),
                                        self.pipeline_for(PipelineKey {
                                            program: 0,
                                            samples: active_samples,
                                            stencil_attached: active_has_stencil,
                                            blend: 0,
                                            color_write: true,
                                        }),
                                    ) {
                                        let uni = MeshUniforms {
                                            transform: [1.0, 0.0, 1.0, 0.0],
                                            target_size: [draw_w as f32, draw_h as f32],
                                            _pad0: [0.0; 2],
                                            solid_rgba: [0.0; 4],
                                            mult_opacity: [1.0; 4],
                                            screen_flags: [0.0; 4],
                                            shader_kind: 1,
                                            flip_y: 0,
                                            _pad1: 0,
                                            _pad2: 0,
                                            homog_row0: [0.0; 4],
                                            homog_row1: [0.0; 4],
                                            homog_row2: [0.0; 4],
                                        };
                                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                                        if active_has_stencil {
                                            set_id(
                                                encoder,
                                                sel(c"setDepthStencilState:"),
                                                self.stencil_disabled,
                                            );
                                        }
                                        set_uint(encoder, sel(c"setCullMode:"), MTL_CULL_MODE_NONE);
                                        set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                                        set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), vb, v_off, 0);
                                        set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), vb, v_off, 1);
                                        set_bytes(
                                            encoder,
                                            sel(c"setVertexBytes:length:atIndex:"),
                                            &uni as *const _ as *const c_void,
                                            std::mem::size_of::<MeshUniforms>(),
                                            2,
                                        );
                                        set_bytes(
                                            encoder,
                                            sel(c"setFragmentBytes:length:atIndex:"),
                                            &uni as *const _ as *const c_void,
                                            std::mem::size_of::<MeshUniforms>(),
                                            2,
                                        );
                                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), self.dummy_tex, 0);
                                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), self.dummy_tex, 1);
                                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), self.dummy_tex, 2);
                                        set_samp(encoder, sel(c"setFragmentSamplerState:atIndex:"), self.sampler_nearest, 0);
                                        set_samp(encoder, sel(c"setFragmentSamplerState:atIndex:"), self.sampler_bilinear, 1);
                                        draw_indexed(
                                            encoder,
                                            sel(c"drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:"),
                                            MTL_PRIMITIVE_TYPE_TRIANGLE,
                                            6,
                                            MTL_INDEX_TYPE_UINT32,
                                            ib,
                                            i_off,
                                        );
                                    }
                                }
                            }
                        }
                    }
                    LowOp::ClearStencil => {
                        if matches!(active_pass, PassTarget::Mask) {
                            continue;
                        }
                        let Some((s, hs)) = open_pass(
                            self,
                            &mut encoder,
                            active_pass,
                            false,
                            true,
                            is_last_pass_start && matches!(active_pass, PassTarget::Root),
                        ) else {
                            close_encoder(&mut encoder);
                            return false;
                        };
                        active_samples = s;
                        active_has_stencil = hs;
                    }
                    LowOp::DrawTriangles {
                        source,
                        transform,
                        texture_id,
                        shader,
                        blend,
                        multiply,
                        screen,
                        opacity,
                        mask,
                        cull,
                        nearest_mag,
                        stencil,
                        color_write,
                        scissor,
                    } => {
                        if encoder.is_null() {
                            continue;
                        }
                        let (pos_buf, pos_off, uv_buf, uv_off, idx_buf, idx_off, idx_count) =
                            match source {
                                TriSource::CachedMesh(id) => {
                                    let Some(m) = self.meshes.get(&id) else { continue };
                                    if m.pos_buf.is_null()
                                        || m.uv_buf.is_null()
                                        || m.idx_buf.is_null()
                                        || m.idx_count == 0
                                    {
                                        continue;
                                    }
                                    (m.pos_buf, 0, m.uv_buf, 0, m.idx_buf, 0, m.idx_count as usize)
                                }
                                TriSource::Inline {
                                    pos_offset,
                                    pos_len,
                                    uv_offset,
                                    uv_len,
                                    idx_offset,
                                    idx_len,
                                } => {
                                    if idx_len == 0 || pos_len == 0 {
                                        continue;
                                    }
                                    let pos_bytes = std::slice::from_raw_parts(
                                        scratch.floats[pos_offset..].as_ptr() as *const u8,
                                        pos_len * 4,
                                    );
                                    let uv_slice = if uv_len > 0 {
                                        &scratch.floats[uv_offset..uv_offset + uv_len]
                                    } else {
                                        &scratch.floats[pos_offset..pos_offset + pos_len]
                                    };
                                    let uv_bytes = std::slice::from_raw_parts(
                                        uv_slice.as_ptr() as *const u8,
                                        uv_slice.len() * 4,
                                    );
                                    let idx_bytes = std::slice::from_raw_parts(
                                        scratch.indices[idx_offset..].as_ptr() as *const u8,
                                        idx_len * 4,
                                    );
                                    let (Some((pb, po)), Some((ub, uo)), Some((ib, io))) = (
                                        self.alloc_upload_bytes(pos_bytes),
                                        self.alloc_upload_bytes(uv_bytes),
                                        self.alloc_upload_bytes(idx_bytes),
                                    ) else {
                                        continue;
                                    };
                                    (pb, po, ub, uo, ib, io, idx_len)
                                }
                            };

                        let (tex0, samp0) = if texture_id != 0 {
                            let Some(te) = self.textures.get(&texture_id) else { continue };
                            (te.tex, self.sampler_for(te, nearest_mag))
                        } else {
                            (self.dummy_tex, self.sampler_nearest)
                        };

                        let blend_code = match blend {
                            HwBlend::SourceOver => 1,
                            HwBlend::CubismAdd => 2,
                            HwBlend::CubismMultiply => 3,
                        };
                        let Some(pso) = self.pipeline_for(PipelineKey {
                            program: 0,
                            samples: active_samples,
                            stencil_attached: active_has_stencil,
                            blend: blend_code,
                            color_write,
                        }) else {
                            continue;
                        };

                        let (shader_kind, solid_rgba, surf_tex, flip_y, h0, h1, h2) = match shader {
                            MeshShaderMode::Textured => (
                                0,
                                [0.0; 4],
                                self.dummy_tex,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::SolidColor(rgba) => (
                                1,
                                rgba,
                                self.dummy_tex,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::MaskAlpha => (
                                2,
                                [0.0; 4],
                                self.dummy_tex,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::DynamicSurface {
                                surface_tex,
                                homography_inv,
                                flip_y,
                            } => {
                                let ext = u32::try_from(surface_tex)
                                    .ok()
                                    .and_then(|id| self.textures.get(&id))
                                    .map(|e| e.tex)
                                    .unwrap_or(surface_tex as Id);
                                if ext.is_null() {
                                    continue;
                                }
                                (
                                    3,
                                    [0.0; 4],
                                    ext,
                                    if flip_y { 1 } else { 0 },
                                    [
                                        homography_inv[0],
                                        homography_inv[1],
                                        homography_inv[2],
                                        0.0,
                                    ],
                                    [
                                        homography_inv[3],
                                        homography_inv[4],
                                        homography_inv[5],
                                        0.0,
                                    ],
                                    [
                                        homography_inv[6],
                                        homography_inv[7],
                                        homography_inv[8],
                                        0.0,
                                    ],
                                )
                            }
                        };

                        let mask_flag = match mask {
                            MaskSampling::None => 0.0,
                            MaskSampling::Normal => 1.0,
                            MaskSampling::Inverted => 2.0,
                        };
                        let mask_tex = if !self.mask_offscreen.color_tex.is_null()
                            && !matches!(active_pass, PassTarget::Mask)
                        {
                            self.mask_offscreen.color_tex
                        } else {
                            self.dummy_tex
                        };

                        let uni = MeshUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            _pad0: [0.0; 2],
                            solid_rgba,
                            mult_opacity: [multiply[0], multiply[1], multiply[2], opacity],
                            screen_flags: [screen[0], screen[1], screen[2], mask_flag],
                            shader_kind,
                            flip_y,
                            _pad1: 0,
                            _pad2: 0,
                            homog_row0: h0,
                            homog_row1: h1,
                            homog_row2: h2,
                        };

                        let Some(mtl_sc) = clamp_scissor(scissor, draw_w, draw_h) else {
                            continue;
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                        if active_has_stencil {
                            let (ds_state, st_ref) = match stencil {
                                StencilMode::Disabled => (self.stencil_disabled, 0),
                                StencilMode::WriteOne => (self.stencil_write_one, 1),
                                StencilMode::TestEqualOne => (self.stencil_test_one, 1),
                                StencilMode::InvertEvenOdd => (self.stencil_invert_eo, 0),
                                StencilMode::CoverEvenOddAndZero => (self.stencil_cover_eo, 0),
                            };
                            set_id(encoder, sel(c"setDepthStencilState:"), ds_state);
                            set_u32(encoder, sel(c"setStencilReferenceValue:"), st_ref);
                        }
                        set_uint(
                            encoder,
                            sel(c"setCullMode:"),
                            match cull {
                                CullMode::None => MTL_CULL_MODE_NONE,
                                CullMode::BackCcwFront => MTL_CULL_MODE_BACK,
                                CullMode::FrontCwFront => MTL_CULL_MODE_FRONT,
                            },
                        );
                        set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                        set_buf(
                            encoder,
                            sel(c"setVertexBuffer:offset:atIndex:"),
                            pos_buf,
                            pos_off,
                            0,
                        );
                        set_buf(
                            encoder,
                            sel(c"setVertexBuffer:offset:atIndex:"),
                            uv_buf,
                            uv_off,
                            1,
                        );
                        set_bytes(
                            encoder,
                            sel(c"setVertexBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<MeshUniforms>(),
                            2,
                        );
                        set_bytes(
                            encoder,
                            sel(c"setFragmentBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<MeshUniforms>(),
                            2,
                        );
                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), tex0, 0);
                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), mask_tex, 1);
                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), surf_tex, 2);
                        set_samp(encoder, sel(c"setFragmentSamplerState:atIndex:"), samp0, 0);
                        set_samp(
                            encoder,
                            sel(c"setFragmentSamplerState:atIndex:"),
                            self.sampler_bilinear,
                            1,
                        );
                        draw_indexed(
                            encoder,
                            sel(c"drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:"),
                            MTL_PRIMITIVE_TYPE_TRIANGLE,
                            idx_count,
                            MTL_INDEX_TYPE_UINT32,
                            idx_buf,
                            idx_off,
                        );
                    }
                    LowOp::CompositeLayer {
                        src_depth,
                        dst,
                        scissor,
                        color_mode,
                        alpha_mode,
                        opacity,
                        multiply,
                        screen,
                        mask,
                    } => {
                        if matches!(dst, PassTarget::Layer(d) if d == src_depth) {
                            continue;
                        }
                        close_encoder(&mut encoder);
                        if src_depth as usize >= self.layers.len()
                            || !self.ensure_snapshot(draw_w, draw_h)
                        {
                            continue;
                        }
                        let (dst_single_tex, dst_w, dst_h) = match dst {
                            PassTarget::Root => {
                                root_touched = true;
                                if target.effective_scale > 1 {
                                    (
                                        target.ssaa_color_tex,
                                        target.capacity_width * target.effective_scale,
                                        target.capacity_height * target.effective_scale,
                                    )
                                } else {
                                    // Note: if MSAA is active, earlier Root passes used StoreAndMultisampleResolve into target.resolve_tex!
                                    (target.resolve_tex, target.capacity_width, target.capacity_height)
                                }
                            }
                            PassTarget::Layer(d) => {
                                if d as usize >= self.layers.len() {
                                    continue;
                                }
                                let l = &self.layers[d as usize];
                                (l.color_tex, l.width, l.height)
                            }
                            PassTarget::Mask => continue,
                        };
                        let bound_w = draw_w.min(dst_w).min(self.snapshot_w);
                        let bound_h = draw_h.min(dst_h).min(self.snapshot_h);
                        let Some(mtl_sc) = clamp_scissor(scissor, bound_w, bound_h) else {
                            continue;
                        };
                        let blit = get_id(cmd_buf, sel(c"blitCommandEncoder"));
                        if !blit.is_null() {
                            let origin = MTLOrigin {
                                x: mtl_sc.x,
                                y: mtl_sc.y,
                                z: 0,
                            };
                            let size = MTLSize {
                                width: mtl_sc.width,
                                height: mtl_sc.height,
                                depth: 1,
                            };
                            blit_copy(
                                blit,
                                sel(c"copyFromTexture:sourceSlice:sourceLevel:sourceOrigin:sourceSize:toTexture:destinationSlice:destinationLevel:destinationOrigin:"),
                                dst_single_tex,
                                0,
                                0,
                                origin,
                                size,
                                self.snapshot_tex,
                                0,
                                0,
                                origin,
                            );
                            call0(blit, sel(c"endEncoding"));
                        }

                        active_pass = dst;
                        let Some((s, hs)) = open_pass(
                            self,
                            &mut encoder,
                            dst,
                            false,
                            false,
                            is_last_pass_start && matches!(dst, PassTarget::Root),
                        ) else {
                            return false;
                        };
                        active_samples = s;
                        active_has_stencil = hs;

                        let Some(pso) = self.pipeline_for(PipelineKey {
                            program: 1,
                            samples: active_samples,
                            stencil_attached: active_has_stencil,
                            blend: 0,
                            color_write: true,
                        }) else {
                            continue;
                        };
                        let src_tex = self.layers[src_depth as usize].color_tex;
                        let mask_tex = if !self.mask_offscreen.color_tex.is_null() {
                            self.mask_offscreen.color_tex
                        } else {
                            self.dummy_tex
                        };
                        let uni = CompositeUniforms {
                            color_mode: color_mode as i32,
                            alpha_mode: alpha_mode as i32,
                            use_mask: if matches!(mask, MaskSampling::None) { 0 } else { 1 },
                            invert_mask: if matches!(mask, MaskSampling::Inverted) {
                                1
                            } else {
                                0
                            },
                            mult_opacity: [multiply[0], multiply[1], multiply[2], opacity],
                            screen_pad: [screen[0], screen[1], screen[2], 0.0],
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                        if active_has_stencil {
                            set_id(
                                encoder,
                                sel(c"setDepthStencilState:"),
                                self.stencil_disabled,
                            );
                        }
                        set_uint(encoder, sel(c"setCullMode:"), MTL_CULL_MODE_NONE);
                        set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                        set_bytes(
                            encoder,
                            sel(c"setFragmentBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<CompositeUniforms>(),
                            0,
                        );
                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), src_tex, 0);
                        set_tex(
                            encoder,
                            sel(c"setFragmentTexture:atIndex:"),
                            self.snapshot_tex,
                            1,
                        );
                        set_tex(encoder, sel(c"setFragmentTexture:atIndex:"), mask_tex, 2);
                        draw_prims(
                            encoder,
                            sel(c"drawPrimitives:vertexStart:vertexCount:"),
                            MTL_PRIMITIVE_TYPE_TRIANGLE,
                            0,
                            3,
                        );
                    }
                    LowOp::DrawLines {
                        seg_offset,
                        seg_count,
                        transform,
                        width_px,
                        color_premul,
                        once_stencil,
                        scissor,
                    } => {
                        if encoder.is_null() || seg_count == 0 {
                            continue;
                        }
                        let seg_bytes = std::slice::from_raw_parts(
                            scratch.floats[seg_offset..].as_ptr() as *const u8,
                            seg_count * 16,
                        );
                        let (Some((sb, so)), Some(pso)) = (
                            self.alloc_upload_bytes(seg_bytes),
                            self.pipeline_for(PipelineKey {
                                program: 2,
                                samples: active_samples,
                                stencil_attached: active_has_stencil,
                                blend: 1,
                                color_write: true,
                            }),
                        ) else {
                            continue;
                        };
                        let uni = LineUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            width_px,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            color_premul,
                        };
                        let Some(mtl_sc) = clamp_scissor(scissor, draw_w, draw_h) else {
                            continue;
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                        if active_has_stencil {
                            set_id(
                                encoder,
                                sel(c"setDepthStencilState:"),
                                if once_stencil {
                                    self.stencil_once
                                } else {
                                    self.stencil_disabled
                                },
                            );
                            set_u32(encoder, sel(c"setStencilReferenceValue:"), 0);
                        }
                        set_uint(encoder, sel(c"setCullMode:"), MTL_CULL_MODE_NONE);
                        set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                        set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), sb, so, 0);
                        set_bytes(
                            encoder,
                            sel(c"setVertexBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<LineUniforms>(),
                            1,
                        );
                        set_bytes(
                            encoder,
                            sel(c"setFragmentBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<LineUniforms>(),
                            1,
                        );
                        draw_instanced(
                            encoder,
                            sel(c"drawPrimitives:vertexStart:vertexCount:instanceCount:"),
                            MTL_PRIMITIVE_TYPE_TRIANGLE_STRIP,
                            0,
                            4,
                            seg_count,
                        );
                    }
                    LowOp::DrawPoints {
                        pt_offset,
                        pt_count,
                        transform,
                        radius_px,
                        ring_px,
                        fill_premul,
                        stroke_premul,
                        once_stencil,
                        scissor,
                    } => {
                        if encoder.is_null() || pt_count == 0 {
                            continue;
                        }
                        let pt_bytes = std::slice::from_raw_parts(
                            scratch.floats[pt_offset..].as_ptr() as *const u8,
                            pt_count * 8,
                        );
                        let (Some((pb, po)), Some(pso)) = (
                            self.alloc_upload_bytes(pt_bytes),
                            self.pipeline_for(PipelineKey {
                                program: 3,
                                samples: active_samples,
                                stencil_attached: active_has_stencil,
                                blend: 1,
                                color_write: true,
                            }),
                        ) else {
                            continue;
                        };
                        let uni = PointUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            radius_px,
                            ring_px,
                            fill_premul,
                            stroke_premul,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            _pad: [0.0; 3],
                        };
                        let Some(mtl_sc) = clamp_scissor(scissor, draw_w, draw_h) else {
                            continue;
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                        if active_has_stencil {
                            set_id(
                                encoder,
                                sel(c"setDepthStencilState:"),
                                if once_stencil {
                                    self.stencil_once
                                } else {
                                    self.stencil_disabled
                                },
                            );
                            set_u32(encoder, sel(c"setStencilReferenceValue:"), 0);
                        }
                        set_uint(encoder, sel(c"setCullMode:"), MTL_CULL_MODE_NONE);
                        set_sc(encoder, sel(c"setScissorRect:"), mtl_sc);
                        set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), pb, po, 0);
                        set_bytes(
                            encoder,
                            sel(c"setVertexBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<PointUniforms>(),
                            1,
                        );
                        set_bytes(
                            encoder,
                            sel(c"setFragmentBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<PointUniforms>(),
                            1,
                        );
                        draw_instanced(
                            encoder,
                            sel(c"drawPrimitives:vertexStart:vertexCount:instanceCount:"),
                            MTL_PRIMITIVE_TYPE_TRIANGLE_STRIP,
                            0,
                            4,
                            pt_count,
                        );
                    }
                }
            }

            close_encoder(&mut encoder);

            // 2x SSAA box-filter resolve into `target.resolve_tex` when supersampling is active.
            if root_touched && scale == 2 && !target.ssaa_color_tex.is_null() {
                let rp_desc = new_f(cls(c"MTLRenderPassDescriptor"), sel(c"new"));
                let col_arr = get_id(rp_desc, sel(c"colorAttachments"));
                let col0 = get_at(col_arr, sel(c"objectAtIndexedSubscript:"), 0);
                set_id(col0, sel(c"setTexture:"), target.resolve_tex);
                set_uint(col0, sel(c"setLoadAction:"), MTL_LOAD_ACTION_CLEAR);
                set_clear_col(
                    col0,
                    sel(c"setClearColor:"),
                    MTLClearColor {
                        red: 0.0,
                        green: 0.0,
                        blue: 0.0,
                        alpha: 0.0,
                    },
                );
                set_uint(col0, sel(c"setStoreAction:"), MTL_STORE_ACTION_STORE);
                let ds_enc = enc_with_desc(
                    cmd_buf,
                    sel(c"renderCommandEncoderWithDescriptor:"),
                    rp_desc,
                );
                release_obj(rp_desc);
                if !ds_enc.is_null() {
                    let out_w = width.max(1);
                    let out_h = height.max(1);
                    set_vp(
                        ds_enc,
                        sel(c"setViewport:"),
                        MTLViewport {
                            origin_x: 0.0,
                            origin_y: 0.0,
                            width: out_w as f64,
                            height: out_h as f64,
                            znear: 0.0,
                            zfar: 1.0,
                        },
                    );
                    if let Some(pso) = self.pipeline_for(PipelineKey {
                        program: 4,
                        samples: 1,
                        stencil_attached: false,
                        blend: 0,
                        color_write: true,
                    }) {
                        let ssaa_cap_w = (target.capacity_width * 2) as f32;
                        let ssaa_cap_h = (target.capacity_height * 2) as f32;
                        let uni = DownsampleUniforms {
                            inv_src_size: [1.0 / ssaa_cap_w, 1.0 / ssaa_cap_h],
                            _pad: [0.0; 2],
                        };
                        set_id(ds_enc, sel(c"setRenderPipelineState:"), pso);
                        set_bytes(
                            ds_enc,
                            sel(c"setFragmentBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<DownsampleUniforms>(),
                            0,
                        );
                        set_tex(
                            ds_enc,
                            sel(c"setFragmentTexture:atIndex:"),
                            target.ssaa_color_tex,
                            0,
                        );
                        set_samp(
                            ds_enc,
                            sel(c"setFragmentSamplerState:atIndex:"),
                            self.sampler_bilinear,
                            0,
                        );
                        draw_prims(
                            ds_enc,
                            sel(c"drawPrimitives:vertexStart:vertexCount:"),
                            MTL_PRIMITIVE_TYPE_TRIANGLE,
                            0,
                            3,
                        );
                    }
                    call0(ds_enc, sel(c"endEncoding"));
                }
            }

            self.tag_used_pages(cmd_buf);
            release_obj(target.last_cmd_buf);
            target.last_cmd_buf = retain_obj(cmd_buf);
            call0(cmd_buf, sel(c"commit"));
        }
        true
    }
}

#[cfg(all(test, target_os = "macos"))]
mod tests {
    use super::*;
    use crate::gpu::{
        software::SoftwareBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP,
        CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH, CMD_TEXTURE_QUAD,
        FILTER_NEAREST, FILTER_TRILINEAR, PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT,
        QUAD_FLAG_NEAREST_MAG,
    };

    #[link(name = "Metal", kind = "framework")]
    extern "C" {
        fn MTLCreateSystemDefaultDevice() -> Id;
    }

    fn push_leaf(
        words: &mut Vec<u32>,
        mesh_id: u32,
        texture_id: u32,
        blend_mode: u32,
        opacity: f32,
        masks: &[(u32, u32)],
    ) {
        words.push(CMD_DRAW_LEAF);
        words.push(mesh_id);
        words.push(texture_id);
        words.push(blend_mode);
        words.push(0);
        words.push(0);
        words.push(opacity.to_bits());
        words.extend_from_slice(&[1.0f32.to_bits(); 3]);
        words.extend_from_slice(&[0.0f32.to_bits(); 3]);
        words.push(masks.len() as u32);
        for &(mm, mt) in masks {
            words.push(mm);
            words.push(mt);
        }
    }

    #[test]
    fn metal_uniform_struct_sizes_match_msl_abi() {
        assert_eq!(std::mem::size_of::<MeshUniforms>(), 144);
        assert_eq!(std::mem::size_of::<CompositeUniforms>(), 48);
        assert_eq!(std::mem::size_of::<LineUniforms>(), 48);
        assert_eq!(std::mem::size_of::<PointUniforms>(), 80);
        assert_eq!(std::mem::size_of::<DownsampleUniforms>(), 16);
    }

    #[test]
    fn metal_hardware_masks_groups_lines_points_msaa_ssaa_and_software_parity() {
        let _pool = AutoreleasePool::new();
        unsafe {
            let device = MTLCreateSystemDefaultDevice();
            if device.is_null() {
                return;
            }
            let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
            let queue = get_id(device, sel(c"newCommandQueue"));
            if queue.is_null() {
                release_obj(device);
                return;
            }

            let backend = MetalBackend::new(device as u64, queue as u64)
                .expect("MetalBackend::new must succeed on macOS Metal device");
            assert_eq!(backend.backend_kind(), BACKEND_METAL);
            assert!(!backend.adapter_name_cstr().to_bytes().is_empty());

            let mut mtl = GpuEngine::new(backend);
            let mut sw = GpuEngine::new(SoftwareBackend::new());

            let mut red = vec![0u8; 16 * 16 * 4];
            let mut blue = vec![0u8; 16 * 16 * 4];
            let mut mask = vec![0u8; 16 * 16 * 4];
            for i in 0..(16 * 16) {
                red[i * 4..i * 4 + 4].copy_from_slice(&[220, 40, 60, 255]);
                blue[i * 4..i * 4 + 4].copy_from_slice(&[40, 120, 240, 255]);
                let a = if (i % 16) < 8 { 255 } else { 0 };
                mask[i * 4..i * 4 + 4].copy_from_slice(&[255, 255, 255, a]);
            }

            let m_red = mtl.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let m_blue = mtl.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let m_mask = mtl.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
            let s_red = sw.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let s_blue = sw.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR).unwrap();
            let s_mask = sw.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

            let patch = [220u8, 40, 60, 255].repeat(16);
            assert!(mtl.update_texture(m_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
            assert!(sw.update_texture(s_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));

            let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
            let idx = [0u32, 2, 1, 1, 2, 3];
            let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
            assert!(mtl.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(mtl.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
            assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

            let mut mtl_tgt = mtl.backend.create_target().unwrap();
            let mut sw_tgt = sw.backend.create_target().unwrap();

            for &(w, h, samples, scale) in &[
                (64u32, 64u32, 0u32, 1u32),
                (64, 64, 4, 1),
                (64, 64, 0, 2),
                (113, 97, 4, 1),
            ] {
                let info = mtl.backend.ensure_target(&mut mtl_tgt, w, h, samples, scale).unwrap();
                let _ = sw.backend.ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

                let build_cmds = |t_r: u32, t_b: u32, t_m: u32| {
                    let mut cmds = Vec::new();
                    push_leaf(&mut cmds, 1, t_r, 0, 1.0, &[]);
                    cmds.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, 0]);
                    cmds.push(0.85f32.to_bits());
                    cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
                    cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
                    cmds.extend_from_slice(&[1, 1, t_m]);
                    push_leaf(&mut cmds, 2, t_b, 0, 1.0, &[]);
                    cmds.push(CMD_END_GROUP);
                    cmds.extend_from_slice(&[CMD_LINE_BATCH, 0xFFFF_FFFF, 2.0f32.to_bits(), 1]);
                    for f in [4.0f32, 60.0, 60.0, 60.0] {
                        cmds.push(f.to_bits());
                    }
                    // Exercises PointUniforms (80 bytes in Rust & MSL)
                    cmds.extend_from_slice(&[CMD_POINT_BATCH, 0xFF00_FF00, 0xFFFF_FFFF, 4.0f32.to_bits(), 1.0f32.to_bits(), 1]);
                    for f in [56.0f32, 10.0] {
                        cmds.push(f.to_bits());
                    }
                    // Exercises Polyline once_stencil
                    cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x80FF_FF00, 4.0f32.to_bits(), 1, 4]);
                    for f in [12.0f32, 12.0, 28.0, 12.0, 28.0, 28.0, 12.0, 28.0] {
                        cmds.push(f.to_bits());
                    }
                    cmds
                };

                assert!(mtl.draw_canvas_scene(&mut mtl_tgt, info.effective_scale, w, h, [1.0, 0.0, 1.0, 0.0], &build_cmds(m_red, m_blue, m_mask)));
                assert!(sw.draw_canvas_scene(&mut sw_tgt, info.effective_scale, w, h, [1.0, 0.0, 1.0, 0.0], &build_cmds(s_red, s_blue, s_mask)));

                let mut m_px = vec![0u8; (w * h * 4) as usize];
                let mut s_px = vec![0u8; (w * h * 4) as usize];
                assert!(mtl.backend.read_target_pixels(&mut mtl_tgt, w, h, &mut m_px));
                assert!(sw.backend.read_target_pixels(&mut sw_tgt, w, h, &mut s_px));

                for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2), (32, 60), (56, 10)] {
                    let off = (py * (w as usize) + px) * 4;
                    for c in 0..4 {
                        let diff = (m_px[off + c] as i32 - s_px[off + c] as i32).abs();
                        assert!(
                            diff <= 4,
                            "Metal ({w}x{h} s={samples} sc={scale}) pixel ({px},{py}) ch {c}: mtl={:?} sw={:?}",
                            &m_px[off..off + 4],
                            &s_px[off..off + 4]
                        );
                    }
                }
            }

            // Exercise even-odd FillBatch, clipped TextureQuad, empty ops, and OOB/self-feedback CompositeLayer guards
            let green_patch = [0u8, 255, 0, 255].repeat(4);
            let m_paint = mtl.upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST).unwrap();
            assert!(mtl.update_texture(m_paint, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));
            let _ = mtl.backend.ensure_target(&mut mtl_tgt, 32, 32, 0, 1).unwrap();
            let mut ov = Vec::new();
            ov.extend_from_slice(&[CMD_FILL_BATCH, 0xFFFF_0000, 2, 4]);
            for &v in &[4.0f32, 4.0, 28.0, 4.0, 28.0, 28.0, 4.0, 28.0] { ov.push(v.to_bits()); }
            ov.push(4);
            for &v in &[10.0f32, 10.0, 22.0, 10.0, 22.0, 22.0, 10.0, 22.0] { ov.push(v.to_bits()); }
            ov.extend_from_slice(&[CMD_TEXTURE_QUAD, m_paint, QUAD_FLAG_NEAREST_MAG, 1.0f32.to_bits()]);
            for &v in &[0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0] { ov.push(v.to_bits()); }
            for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] { ov.push(v.to_bits()); }
            ov.push(1);
            for &v in &[12.0f32, 12.0, 15.0, 15.0] { ov.push(v.to_bits()); }
            assert!(mtl.draw_canvas_scene(&mut mtl_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &ov));

            // Empty ops & OOB scissor & self-feedback CompositeLayer must never crash Metal
            let scratch = FrameScratch::default();
            assert!(mtl.backend.execute_frame(&mut mtl_tgt, 32, 32, &scratch, &[]));
            assert!(!mtl.backend.execute_frame(&mut mtl_tgt, 10000, 32, &scratch, &[]));
            let bad_ops = [
                LowOp::CompositeLayer {
                    src_depth: 0,
                    dst: PassTarget::Layer(0),
                    scissor: [0, 0, 32, 32],
                    color_mode: 0,
                    alpha_mode: 0,
                    opacity: 1.0,
                    multiply: [1.0; 3],
                    screen: [0.0; 3],
                    mask: MaskSampling::None,
                },
                LowOp::CompositeLayer {
                    src_depth: 0,
                    dst: PassTarget::Root,
                    scissor: [999, 999, 32, 32],
                    color_mode: 0,
                    alpha_mode: 0,
                    opacity: 1.0,
                    multiply: [1.0; 3],
                    screen: [0.0; 3],
                    mask: MaskSampling::None,
                },
            ];
            assert!(mtl.backend.execute_frame(&mut mtl_tgt, 32, 32, &scratch, &bad_ops));

            mtl.backend.destroy_target(mtl_tgt);
            sw.backend.destroy_target(sw_tgt);
            drop(mtl);
            release_obj(queue);
            release_obj(device);
        }
    }
}
