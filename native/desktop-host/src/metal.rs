//! macOS / iOS Metal Skiko window interop probe and standalone zero-copy GPU editor overlay renderer.

use crate::overlay::{lower_overlay_commands, OverlayOp, OverlayScratch};
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CStr};
use std::mem::transmute;
use std::ptr;

type Id = *mut c_void;
type Sel = *mut c_void;
type Class = *mut c_void;
type NSUInteger = usize;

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
    let alloc_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
    let f: unsafe extern "C" fn(Id, Sel, *const c_void, NSUInteger, NSUInteger) -> Id =
        transmute(objc_msgSend as *const ());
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

// ---------------------------------------------------------------------------
// 1. Skiko Metal Probe
// ---------------------------------------------------------------------------

/// Safely probes Skiko's `MetalDevice` Objective-C wrapper (`MetalRedrawer._device` /
/// `MetalContextHandler.device`) and extracts its `id<MTLDevice>` (`adapter`) and
/// `id<MTLCommandQueue>` (`queue`).
pub fn probe_skiko_metal(
    metal_device_obj: u64,
    out_device: &mut u64,
    out_queue: &mut u64,
) -> bool {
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

// ---------------------------------------------------------------------------
// 2. Native Metal Zero-Copy Overlay Renderer
// ---------------------------------------------------------------------------

const MTL_PIXEL_FORMAT_BGRA8_UNORM: NSUInteger = 80;
const MTL_PIXEL_FORMAT_STENCIL8: NSUInteger = 253;

const MTL_LOAD_ACTION_LOAD: NSUInteger = 1;
const MTL_LOAD_ACTION_CLEAR: NSUInteger = 2;

const MTL_STORE_ACTION_DONT_CARE: NSUInteger = 0;
const MTL_STORE_ACTION_STORE: NSUInteger = 1;

const MTL_TEXTURE_TYPE_2D: NSUInteger = 2;
const MTL_TEXTURE_USAGE_RENDER_TARGET: NSUInteger = 4;
const MTL_STORAGE_MODE_SHARED: NSUInteger = 0;
#[cfg(all(test, target_os = "macos"))]
const MTL_STORAGE_MODE_MANAGED: NSUInteger = 1;
const MTL_STORAGE_MODE_PRIVATE: NSUInteger = 2;
const MTL_RESOURCE_STORAGE_MODE_SHARED: NSUInteger = MTL_STORAGE_MODE_SHARED << 4;
const DEFAULT_UPLOAD_PAGE_CAP: NSUInteger = 512 * 1024;

const MTL_PRIMITIVE_TYPE_TRIANGLE: NSUInteger = 3;
const MTL_PRIMITIVE_TYPE_TRIANGLE_STRIP: NSUInteger = 4;
const MTL_INDEX_TYPE_UINT32: NSUInteger = 1;

const MTL_WINDING_COUNTER_CLOCKWISE: NSUInteger = 1;
const MTL_CULL_MODE_NONE: NSUInteger = 0;

const MTL_BLEND_FACTOR_ONE: NSUInteger = 1;
const MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA: NSUInteger = 5;

const MTL_COLOR_WRITE_MASK_NONE: NSUInteger = 0;
const MTL_COLOR_WRITE_MASK_ALL: NSUInteger = 0xf;

const MTL_COMPARE_FUNCTION_EQUAL: NSUInteger = 2;
const MTL_COMPARE_FUNCTION_NOT_EQUAL: NSUInteger = 5;
const MTL_COMPARE_FUNCTION_ALWAYS: NSUInteger = 7;

const MTL_STENCIL_OP_KEEP: NSUInteger = 0;
const MTL_STENCIL_OP_ZERO: NSUInteger = 1;
const MTL_STENCIL_OP_INCREMENT_CLAMP: NSUInteger = 3;
const MTL_STENCIL_OP_INVERT: NSUInteger = 5;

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
struct SolidUniforms {
    transform: [f32; 4],
    target_size: [f32; 2],
    _pad0: [f32; 2],
    solid_rgba: [f32; 4],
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

const _: () = {
    assert!(std::mem::size_of::<SolidUniforms>() == 48);
    assert!(std::mem::size_of::<LineUniforms>() == 48);
    assert!(std::mem::size_of::<PointUniforms>() == 80);
};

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

const MSL_SOURCE: &str = include_str!("overlay_metal.metal");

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
    program: u8, // 0=solid, 1=line, 2=point
    pixel_format: NSUInteger,
    color_write: bool,
}

const MAX_CACHED_STENCILS: usize = 8;

pub struct MetalOverlay {
    device: Id,
    queue: Id,
    library: Id,
    fn_solid_vs: Id,
    fn_solid_fs: Id,
    fn_line_vs: Id,
    fn_line_fs: Id,
    fn_point_vs: Id,
    fn_point_fs: Id,
    pipelines: HashMap<PipelineKey, Id>,
    stencil_disabled: Id,
    stencil_invert_eo: Id,
    stencil_cover_eo: Id,
    stencil_once: Id,
    stencil_cache: HashMap<(u32, u32), (Id, u64)>,
    stencil_lru_seq: u64,
    pages: Vec<SharedPage>,
    active_page: Option<usize>,
    scratch: OverlayScratch,
    ops: Vec<OverlayOp>,
}

impl Drop for MetalOverlay {
    fn drop(&mut self) {
        let _pool = AutoreleasePool::new();
        self.pages.clear();
        unsafe {
            for (_, (tex, _)) in self.stencil_cache.drain() {
                release_obj(tex);
            }
            for (_, pso) in self.pipelines.drain() {
                release_obj(pso);
            }
            release_obj(self.stencil_disabled);
            release_obj(self.stencil_invert_eo);
            release_obj(self.stencil_cover_eo);
            release_obj(self.stencil_once);
            release_obj(self.fn_solid_vs);
            release_obj(self.fn_solid_fs);
            release_obj(self.fn_line_vs);
            release_obj(self.fn_line_fs);
            release_obj(self.fn_point_vs);
            release_obj(self.fn_point_fs);
            release_obj(self.library);
            release_obj(self.queue);
            release_obj(self.device);
        }
    }
}

impl MetalOverlay {
    pub fn new(mtl_device: u64, mtl_queue: u64) -> Result<Self, String> {
        if mtl_device == 0 || mtl_queue == 0 {
            return Err("Metal device or command queue pointer is null".to_string());
        }
        let _pool = AutoreleasePool::new();
        unsafe {
            let device = retain_obj(mtl_device as Id);
            let queue = retain_obj(mtl_queue as Id);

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
            let mut cleanup = ObjCleanup(vec![device, queue]);

            let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
            let mut err_ns: Id = ptr::null_mut();
            let mut library: Id = ptr::null_mut();
            #[cfg(p2l_precompiled_metal_shaders)]
            {
                const METALLIB: &[u8] =
                    include_bytes!(concat!(env!("OUT_DIR"), "/overlay_metal.metallib"));
                let data = dispatch_data_create(
                    METALLIB.as_ptr() as *const c_void,
                    METALLIB.len(),
                    ptr::null_mut(),
                    ptr::null(),
                );
                if !data.is_null() {
                    let new_lib_data: unsafe extern "C" fn(
                        Id,
                        Sel,
                        *mut c_void,
                        *mut Id,
                    ) -> Id = transmute(objc_msgSend as *const ());
                    library = new_lib_data(
                        device,
                        sel(c"newLibraryWithData:error:"),
                        data,
                        &mut err_ns,
                    );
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
                return Err(format!("Metal overlay shader compilation failed: {desc}"));
            }
            cleanup.track(library);

            let mut load_fn = |fn_name: &str| -> Result<Id, String> {
                let ns = nsstring(fn_name);
                let f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
                    transmute(objc_msgSend as *const ());
                let func = f(library, sel(c"newFunctionWithName:"), ns);
                release_obj(ns);
                if func.is_null() {
                    Err(format!("Missing Metal overlay shader function `{fn_name}`"))
                } else {
                    Ok(cleanup.track(func))
                }
            };

            let fn_solid_vs = load_fn("p2l_ov_solid_vs")?;
            let fn_solid_fs = load_fn("p2l_ov_solid_fs")?;
            let fn_line_vs = load_fn("p2l_ov_line_vs")?;
            let fn_line_fs = load_fn("p2l_ov_line_fs")?;
            let fn_point_vs = load_fn("p2l_ov_point_vs")?;
            let fn_point_fs = load_fn("p2l_ov_point_fs")?;

            let stencil_disabled = cleanup.track(Self::make_stencil_state(device, None)?);
            let stencil_invert_eo = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_ALWAYS,
                    MTL_STENCIL_OP_KEEP,
                    MTL_STENCIL_OP_INVERT,
                )),
            )?);
            let stencil_cover_eo = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_NOT_EQUAL,
                    MTL_STENCIL_OP_ZERO,
                    MTL_STENCIL_OP_ZERO,
                )),
            )?);
            let stencil_once = cleanup.track(Self::make_stencil_state(
                device,
                Some((
                    MTL_COMPARE_FUNCTION_EQUAL,
                    MTL_STENCIL_OP_KEEP,
                    MTL_STENCIL_OP_INCREMENT_CLAMP,
                )),
            )?);

            cleanup.disarm();
            Ok(Self {
                device,
                queue,
                library,
                fn_solid_vs,
                fn_solid_fs,
                fn_line_vs,
                fn_line_fs,
                fn_point_vs,
                fn_point_fs,
                pipelines: HashMap::new(),
                stencil_disabled,
                stencil_invert_eo,
                stencil_cover_eo,
                stencil_once,
                stencil_cache: HashMap::new(),
                stencil_lru_seq: 0,
                pages: Vec::new(),
                active_page: None,
                scratch: OverlayScratch::default(),
                ops: Vec::new(),
            })
        }
    }

    unsafe fn make_stencil_state(
        device: Id,
        cfg: Option<(NSUInteger, NSUInteger, NSUInteger)>,
    ) -> Result<Id, String> {
        let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
        let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let set_u32: unsafe extern "C" fn(Id, Sel, u32) = transmute(objc_msgSend as *const ());
        let set_id: unsafe extern "C" fn(Id, Sel, Id) = transmute(objc_msgSend as *const ());
        let create_f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
            transmute(objc_msgSend as *const ());

        let ds_desc = new_f(cls(c"MTLDepthStencilDescriptor"), sel(c"new"));
        if let Some((cmp, sfail, pass_op)) = cfg {
            let st = new_f(cls(c"MTLStencilDescriptor"), sel(c"new"));
            set_uint(st, sel(c"setStencilCompareFunction:"), cmp);
            set_uint(st, sel(c"setStencilFailureOperation:"), sfail);
            set_uint(st, sel(c"setDepthFailureOperation:"), sfail);
            set_uint(st, sel(c"setDepthStencilPassOperation:"), pass_op);
            set_u32(st, sel(c"setReadMask:"), 0xff);
            set_u32(st, sel(c"setWriteMask:"), 0xff);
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
            0 => (self.fn_solid_vs, self.fn_solid_fs),
            1 => (self.fn_line_vs, self.fn_line_fs),
            _ => (self.fn_point_vs, self.fn_point_fs),
        };
        let desc = new_f(cls(c"MTLRenderPipelineDescriptor"), sel(c"new"));
        set_id(desc, sel(c"setVertexFunction:"), vs);
        set_id(desc, sel(c"setFragmentFunction:"), fs);
        set_uint(desc, sel(c"setRasterSampleCount:"), 1);
        set_uint(
            desc,
            sel(c"setStencilAttachmentPixelFormat:"),
            MTL_PIXEL_FORMAT_STENCIL8,
        );
        let attachments = get_id(desc, sel(c"colorAttachments"));
        let att0 = get_at(attachments, sel(c"objectAtIndexedSubscript:"), 0);
        set_uint(att0, sel(c"setPixelFormat:"), key.pixel_format);
        set_uint(
            att0,
            sel(c"setWriteMask:"),
            if key.color_write {
                MTL_COLOR_WRITE_MASK_ALL
            } else {
                MTL_COLOR_WRITE_MASK_NONE
            },
        );
        set_bool(att0, sel(c"setBlendingEnabled:"), to_objc_bool(true));
        set_uint(att0, sel(c"setSourceRGBBlendFactor:"), MTL_BLEND_FACTOR_ONE);
        set_uint(
            att0,
            sel(c"setDestinationRGBBlendFactor:"),
            MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
        );
        set_uint(
            att0,
            sel(c"setSourceAlphaBlendFactor:"),
            MTL_BLEND_FACTOR_ONE,
        );
        set_uint(
            att0,
            sel(c"setDestinationAlphaBlendFactor:"),
            MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
        );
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

    unsafe fn ensure_stencil_tex(&mut self, w: u32, h: u32) -> Option<Id> {
        self.stencil_lru_seq = self.stencil_lru_seq.wrapping_add(1);
        let seq = self.stencil_lru_seq;
        if let Some((tex, last_used)) = self.stencil_cache.get_mut(&(w, h)) {
            *last_used = seq;
            return Some(*tex);
        }

        if self.stencil_cache.len() >= MAX_CACHED_STENCILS {
            if let Some((&evict_key, _)) =
                self.stencil_cache.iter().min_by_key(|(_, (_, s))| *s)
            {
                if let Some((old_tex, _)) = self.stencil_cache.remove(&evict_key) {
                    release_obj(old_tex);
                }
            }
        }

        let new_f: unsafe extern "C" fn(Class, Sel) -> Id = transmute(objc_msgSend as *const ());
        let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
            transmute(objc_msgSend as *const ());
        let create_f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
            transmute(objc_msgSend as *const ());

        let desc = new_f(cls(c"MTLTextureDescriptor"), sel(c"new"));
        set_uint(desc, sel(c"setTextureType:"), MTL_TEXTURE_TYPE_2D);
        set_uint(desc, sel(c"setPixelFormat:"), MTL_PIXEL_FORMAT_STENCIL8);
        set_uint(desc, sel(c"setWidth:"), w.max(1) as NSUInteger);
        set_uint(desc, sel(c"setHeight:"), h.max(1) as NSUInteger);
        set_uint(desc, sel(c"setMipmapLevelCount:"), 1);
        set_uint(desc, sel(c"setSampleCount:"), 1);
        set_uint(desc, sel(c"setUsage:"), MTL_TEXTURE_USAGE_RENDER_TARGET);
        set_uint(desc, sel(c"setStorageMode:"), MTL_STORAGE_MODE_PRIVATE);
        let tex = create_f(self.device, sel(c"newTextureWithDescriptor:"), desc);
        release_obj(desc);
        if tex.is_null() {
            return None;
        }
        self.stencil_cache.insert((w, h), (tex, seq));
        Some(tex)
    }

    unsafe fn reclaim_pages(&mut self) {
        let get_status: unsafe extern "C" fn(Id, Sel) -> NSUInteger =
            transmute(objc_msgSend as *const ());
        let mut i = 0;
        while i < self.pages.len() {
            let idle = if !self.pages[i].in_flight_cmd.is_null() {
                let status = get_status(self.pages[i].in_flight_cmd, sel(c"status"));
                if status >= 4 {
                    release_obj(self.pages[i].in_flight_cmd);
                    self.pages[i].in_flight_cmd = ptr::null_mut();
                    self.pages[i].used = 0;
                    true
                } else {
                    false
                }
            } else {
                self.pages[i].used = 0;
                true
            };
            if idle && self.pages[i].cap > DEFAULT_UPLOAD_PAGE_CAP {
                // `SharedPage::drop` releases `buf` (and `in_flight_cmd` is already null here).
                drop(self.pages.swap_remove(i));
            } else {
                i += 1;
            }
        }
        self.active_page = None;
    }

    unsafe fn alloc_upload_bytes(&mut self, data: &[u8]) -> Option<(Id, NSUInteger)> {
        let len = data.len().max(16);
        let aligned = len.checked_add(255)? & !255;
        if let Some(idx) = self.active_page {
            let p = &mut self.pages[idx];
            if p.used.checked_add(aligned).is_some_and(|end| end <= p.cap) {
                let off = p.used;
                ptr::copy_nonoverlapping(data.as_ptr(), p.ptr.add(off), data.len());
                p.used = off + aligned;
                return Some((p.buf, off));
            }
        }
        if let Some(idx) = self.pages.iter().position(|p| {
            p.in_flight_cmd.is_null()
                && p.used.checked_add(aligned).is_some_and(|end| end <= p.cap)
        }) {
            self.active_page = Some(idx);
            let p = &mut self.pages[idx];
            let off = p.used;
            ptr::copy_nonoverlapping(data.as_ptr(), p.ptr.add(off), data.len());
            p.used = off + aligned;
            return Some((p.buf, off));
        }
        let cap = aligned.max(DEFAULT_UPLOAD_PAGE_CAP);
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

    #[allow(clippy::too_many_arguments)]
    pub fn draw(
        &mut self,
        native_target_handle: u64,
        target_capacity_w: u32,
        target_capacity_h: u32,
        native_format: i32,
        logical_w: u32,
        logical_h: u32,
        transform: [f32; 4],
        commands: &[u32],
    ) -> bool {
        if native_target_handle == 0
            || target_capacity_w == 0
            || target_capacity_h == 0
            || logical_w == 0
            || logical_h == 0
            || logical_w > target_capacity_w
            || logical_h > target_capacity_h
        {
            return false;
        }
        if !lower_overlay_commands(commands, &mut self.scratch, &mut self.ops) {
            return false;
        }
        if self.ops.is_empty() {
            return true;
        }

        let _pool = AutoreleasePool::new();
        let pixel_format = if native_format > 0 {
            native_format as NSUInteger
        } else {
            MTL_PIXEL_FORMAT_BGRA8_UNORM
        };

        unsafe {
            self.reclaim_pages();
            let Some(stencil_tex) = self.ensure_stencil_tex(target_capacity_w, target_capacity_h)
            else {
                return false;
            };

            let new_f: unsafe extern "C" fn(Class, Sel) -> Id =
                transmute(objc_msgSend as *const ());
            let get_id: unsafe extern "C" fn(Id, Sel) -> Id = transmute(objc_msgSend as *const ());
            let get_at: unsafe extern "C" fn(Id, Sel, NSUInteger) -> Id =
                transmute(objc_msgSend as *const ());
            let set_id: unsafe extern "C" fn(Id, Sel, Id) = transmute(objc_msgSend as *const ());
            let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let set_u32: unsafe extern "C" fn(Id, Sel, u32) = transmute(objc_msgSend as *const ());
            let call0: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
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
            let draw_instanced: unsafe extern "C" fn(
                Id,
                Sel,
                NSUInteger,
                NSUInteger,
                NSUInteger,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            let draw_indexed: unsafe extern "C" fn(
                Id,
                Sel,
                NSUInteger,
                NSUInteger,
                NSUInteger,
                Id,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());

            let cmd_buf = get_id(self.queue, sel(c"commandBuffer"));
            if cmd_buf.is_null() {
                return false;
            }

            let target_tex = native_target_handle as Id;
            let vp = MTLViewport {
                origin_x: 0.0,
                origin_y: 0.0,
                width: logical_w as f64,
                height: logical_h as f64,
                znear: 0.0,
                zfar: 1.0,
            };
            let sc = MTLScissorRect {
                x: 0,
                y: 0,
                width: logical_w as NSUInteger,
                height: logical_h as NSUInteger,
            };

            let open_pass = || -> Id {
                let rp_desc = new_f(cls(c"MTLRenderPassDescriptor"), sel(c"new"));
                let col_arr = get_id(rp_desc, sel(c"colorAttachments"));
                let col0 = get_at(col_arr, sel(c"objectAtIndexedSubscript:"), 0);
                set_id(col0, sel(c"setTexture:"), target_tex);
                set_uint(col0, sel(c"setLoadAction:"), MTL_LOAD_ACTION_LOAD);
                set_uint(col0, sel(c"setStoreAction:"), MTL_STORE_ACTION_STORE);

                let st_att = get_id(rp_desc, sel(c"stencilAttachment"));
                set_id(st_att, sel(c"setTexture:"), stencil_tex);
                set_uint(st_att, sel(c"setLoadAction:"), MTL_LOAD_ACTION_CLEAR);
                set_u32(st_att, sel(c"setClearStencil:"), 0);
                set_uint(st_att, sel(c"setStoreAction:"), MTL_STORE_ACTION_DONT_CARE);

                let enc = enc_with_desc(
                    cmd_buf,
                    sel(c"renderCommandEncoderWithDescriptor:"),
                    rp_desc,
                );
                release_obj(rp_desc);
                if !enc.is_null() {
                    set_vp(enc, sel(c"setViewport:"), vp);
                    set_sc(enc, sel(c"setScissorRect:"), sc);
                    set_uint(
                        enc,
                        sel(c"setFrontFacingWinding:"),
                        MTL_WINDING_COUNTER_CLOCKWISE,
                    );
                    set_uint(enc, sel(c"setCullMode:"), MTL_CULL_MODE_NONE);
                }
                enc
            };

            let mut encoder = open_pass();
            if encoder.is_null() {
                return false;
            }

            let ops_len = self.ops.len();
            for op_idx in 0..ops_len {
                let op = self.ops[op_idx];
                match op {
                    OverlayOp::ClearStencil => {
                        call0(encoder, sel(c"endEncoding"));
                        encoder = open_pass();
                        if encoder.is_null() {
                            return false;
                        }
                    }
                    OverlayOp::DrawLines {
                        seg_offset,
                        seg_count,
                        width_px,
                        color_premul,
                        once_stencil,
                    } => {
                        if seg_count == 0 {
                            continue;
                        }
                        let seg_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[seg_offset..].as_ptr() as *const u8,
                            seg_count * 16,
                        );
                        let (Some((sb, so)), Some(pso)) = (
                            self.alloc_upload_bytes(seg_bytes),
                            self.pipeline_for(PipelineKey {
                                program: 1,
                                pixel_format,
                                color_write: true,
                            }),
                        ) else {
                            continue;
                        };
                        let uni = LineUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            width_px,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            color_premul,
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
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
                    OverlayOp::DrawPoints {
                        pt_offset,
                        pt_count,
                        radius_px,
                        ring_px,
                        fill_premul,
                        stroke_premul,
                        once_stencil,
                    } => {
                        if pt_count == 0 {
                            continue;
                        }
                        let pt_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[pt_offset..].as_ptr() as *const u8,
                            pt_count * 8,
                        );
                        let (Some((pb, po)), Some(pso)) = (
                            self.alloc_upload_bytes(pt_bytes),
                            self.pipeline_for(PipelineKey {
                                program: 2,
                                pixel_format,
                                color_write: true,
                            }),
                        ) else {
                            continue;
                        };
                        let uni = PointUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            radius_px,
                            ring_px,
                            fill_premul,
                            stroke_premul,
                            once_flag: if once_stencil { 1.0 } else { 0.0 },
                            _pad: [0.0; 3],
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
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
                    OverlayOp::FillInvertEvenOdd {
                        pos_offset,
                        pos_len,
                        idx_offset,
                        idx_len,
                    } => {
                        if pos_len == 0 || idx_len == 0 {
                            continue;
                        }
                        let pos_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[pos_offset..].as_ptr() as *const u8,
                            pos_len * 4,
                        );
                        let idx_bytes = std::slice::from_raw_parts(
                            self.scratch.indices[idx_offset..].as_ptr() as *const u8,
                            idx_len * 4,
                        );
                        let (Some((pb, po)), Some((ib, io)), Some(pso)) = (
                            self.alloc_upload_bytes(pos_bytes),
                            self.alloc_upload_bytes(idx_bytes),
                            self.pipeline_for(PipelineKey {
                                program: 0,
                                pixel_format,
                                color_write: false,
                            }),
                        ) else {
                            continue;
                        };
                        let uni = SolidUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            _pad0: [0.0; 2],
                            solid_rgba: [0.0; 4],
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                        set_id(
                            encoder,
                            sel(c"setDepthStencilState:"),
                            self.stencil_invert_eo,
                        );
                        set_u32(encoder, sel(c"setStencilReferenceValue:"), 0);
                        set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), pb, po, 0);
                        set_bytes(
                            encoder,
                            sel(c"setVertexBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<SolidUniforms>(),
                            1,
                        );
                        set_bytes(
                            encoder,
                            sel(c"setFragmentBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<SolidUniforms>(),
                            1,
                        );
                        draw_indexed(
                            encoder,
                            sel(c"drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:"),
                            MTL_PRIMITIVE_TYPE_TRIANGLE,
                            idx_len,
                            MTL_INDEX_TYPE_UINT32,
                            ib,
                            io,
                        );
                    }
                    OverlayOp::FillCoverEvenOdd {
                        pos_offset,
                        pos_len,
                        idx_offset,
                        idx_len,
                        color_premul,
                    } => {
                        if pos_len == 0 || idx_len == 0 {
                            continue;
                        }
                        let pos_bytes = std::slice::from_raw_parts(
                            self.scratch.floats[pos_offset..].as_ptr() as *const u8,
                            pos_len * 4,
                        );
                        let idx_bytes = std::slice::from_raw_parts(
                            self.scratch.indices[idx_offset..].as_ptr() as *const u8,
                            idx_len * 4,
                        );
                        let (Some((pb, po)), Some((ib, io)), Some(pso)) = (
                            self.alloc_upload_bytes(pos_bytes),
                            self.alloc_upload_bytes(idx_bytes),
                            self.pipeline_for(PipelineKey {
                                program: 0,
                                pixel_format,
                                color_write: true,
                            }),
                        ) else {
                            continue;
                        };
                        let uni = SolidUniforms {
                            transform,
                            target_size: [logical_w as f32, logical_h as f32],
                            _pad0: [0.0; 2],
                            solid_rgba: color_premul,
                        };
                        set_id(encoder, sel(c"setRenderPipelineState:"), pso);
                        set_id(
                            encoder,
                            sel(c"setDepthStencilState:"),
                            self.stencil_cover_eo,
                        );
                        set_u32(encoder, sel(c"setStencilReferenceValue:"), 0);
                        set_buf(encoder, sel(c"setVertexBuffer:offset:atIndex:"), pb, po, 0);
                        set_bytes(
                            encoder,
                            sel(c"setVertexBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<SolidUniforms>(),
                            1,
                        );
                        set_bytes(
                            encoder,
                            sel(c"setFragmentBytes:length:atIndex:"),
                            &uni as *const _ as *const c_void,
                            std::mem::size_of::<SolidUniforms>(),
                            1,
                        );
                        draw_indexed(
                            encoder,
                            sel(c"drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:"),
                            MTL_PRIMITIVE_TYPE_TRIANGLE,
                            idx_len,
                            MTL_INDEX_TYPE_UINT32,
                            ib,
                            io,
                        );
                    }
                }
            }

            call0(encoder, sel(c"endEncoding"));
            self.tag_used_pages(cmd_buf);
            call0(cmd_buf, sel(c"commit"));
        }
        true
    }
}

#[cfg(all(test, target_os = "macos"))]
mod tests {
    use super::*;
    use crate::overlay::{CMD_FILL_BATCH, CMD_LINE_BATCH, CMD_POINT_BATCH, CMD_POLYLINE_BATCH};
    use crate::software::draw_overlay_software;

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

    #[link(name = "Metal", kind = "framework")]
    extern "C" {
        fn MTLCreateSystemDefaultDevice() -> Id;
    }

    #[test]
    fn metal_overlay_load_preserves_artwork_and_matches_software_pixel_for_pixel() {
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
            let mut ov = MetalOverlay::new(device as u64, queue as u64)
                .expect("MetalOverlay::new must succeed on macOS");

            let cap_w = 128u32;
            let cap_h = 128u32;
            let log_w = 96u32;
            let log_h = 80u32;

            let get_bool: unsafe extern "C" fn(Id, Sel) -> ObjcBool =
                transmute(objc_msgSend as *const ());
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

            let new_f: unsafe extern "C" fn(Class, Sel) -> Id =
                transmute(objc_msgSend as *const ());
            let set_uint: unsafe extern "C" fn(Id, Sel, NSUInteger) =
                transmute(objc_msgSend as *const ());
            let create_f: unsafe extern "C" fn(Id, Sel, Id) -> Id =
                transmute(objc_msgSend as *const ());
            let desc = new_f(cls(c"MTLTextureDescriptor"), sel(c"new"));
            set_uint(desc, sel(c"setTextureType:"), MTL_TEXTURE_TYPE_2D);
            set_uint(desc, sel(c"setPixelFormat:"), MTL_PIXEL_FORMAT_BGRA8_UNORM);
            set_uint(desc, sel(c"setWidth:"), cap_w as NSUInteger);
            set_uint(desc, sel(c"setHeight:"), cap_h as NSUInteger);
            set_uint(desc, sel(c"setMipmapLevelCount:"), 1);
            set_uint(desc, sel(c"setSampleCount:"), 1);
            set_uint(desc, sel(c"setUsage:"), MTL_TEXTURE_USAGE_RENDER_TARGET);
            #[cfg(target_os = "macos")]
            let storage_mode = if has_unified_memory {
                MTL_STORAGE_MODE_SHARED
            } else {
                MTL_STORAGE_MODE_MANAGED
            };
            #[cfg(not(target_os = "macos"))]
            let storage_mode = {
                let _ = has_unified_memory;
                MTL_STORAGE_MODE_SHARED
            };
            set_uint(desc, sel(c"setStorageMode:"), storage_mode);
            let tex = create_f(device, sel(c"newTextureWithDescriptor:"), desc);
            release_obj(desc);
            assert!(!tex.is_null());

            // Seed BGRA8 texture with non-zero Artwork background RGBA=(51, 102, 153, 255) -> BGRA=(153, 102, 51, 255)
            let bg_bgra = [153u8, 102, 51, 255].repeat((cap_w * cap_h) as usize);
            let replace_f: unsafe extern "C" fn(
                Id,
                Sel,
                MTLRegion,
                NSUInteger,
                *const c_void,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            replace_f(
                tex,
                sel(c"replaceRegion:mipmapLevel:withBytes:bytesPerRow:"),
                MTLRegion {
                    origin: MTLOrigin { x: 0, y: 0, z: 0 },
                    size: MTLSize {
                        width: cap_w as NSUInteger,
                        height: cap_h as NSUInteger,
                        depth: 1,
                    },
                },
                0,
                bg_bgra.as_ptr() as *const c_void,
                (cap_w * 4) as NSUInteger,
            );

            let mut cmds = Vec::new();
            cmds.extend_from_slice(&[CMD_FILL_BATCH, 0x80FF_2020, 2, 4]);
            for &v in &[8.0f32, 8.0, 44.0, 8.0, 44.0, 44.0, 8.0, 44.0] {
                cmds.push(v.to_bits());
            }
            cmds.push(4);
            for &v in &[16.0f32, 16.0, 36.0, 16.0, 36.0, 36.0, 16.0, 36.0] {
                cmds.push(v.to_bits());
            }
            cmds.extend_from_slice(&[CMD_POLYLINE_BATCH, 0x8000_FF00, 4.0f32.to_bits(), 1, 4]);
            for &v in &[54.0f32, 10.0, 86.0, 10.0, 86.0, 42.0, 54.0, 42.0] {
                cmds.push(v.to_bits());
            }
            cmds.extend_from_slice(&[CMD_LINE_BATCH, 0xFFFF_FFFF, 2.0f32.to_bits(), 1]);
            for &v in &[10.0f32, 64.0, 86.0, 64.0] {
                cmds.push(v.to_bits());
            }
            cmds.extend_from_slice(&[
                CMD_POINT_BATCH,
                0xFF20_E040,
                0xFFFF_FF00,
                6.0f32.to_bits(),
                2.0f32.to_bits(),
                1,
            ]);
            for &v in &[70.0f32, 64.0] {
                cmds.push(v.to_bits());
            }

            let tr = [1.0f32, 0.0, 1.0, 0.0];
            assert!(ov.draw(
                tex as u64,
                cap_w,
                cap_h,
                MTL_PIXEL_FORMAT_BGRA8_UNORM as i32,
                log_w,
                log_h,
                tr,
                &cmds,
            ));

            // Wait for queue completion via a barrier command buffer (and synchronize managed CPU mirror on non-UMA macOS)
            let call0: unsafe extern "C" fn(Id, Sel) = transmute(objc_msgSend as *const ());
            let fence_cmd = get_id(queue, sel(c"commandBuffer"));
            assert!(!fence_cmd.is_null());
            #[cfg(target_os = "macos")]
            if !has_unified_memory {
                let set_id: unsafe extern "C" fn(Id, Sel, Id) =
                    transmute(objc_msgSend as *const ());
                let blit = get_id(fence_cmd, sel(c"blitCommandEncoder"));
                assert!(!blit.is_null());
                set_id(blit, sel(c"synchronizeResource:"), tex);
                call0(blit, sel(c"endEncoding"));
            }
            call0(fence_cmd, sel(c"commit"));
            call0(fence_cmd, sel(c"waitUntilCompleted"));

            let mut out_bgra = vec![0u8; (log_w * log_h * 4) as usize];
            let get_bytes: unsafe extern "C" fn(
                Id,
                Sel,
                *mut c_void,
                NSUInteger,
                MTLRegion,
                NSUInteger,
            ) = transmute(objc_msgSend as *const ());
            get_bytes(
                tex,
                sel(c"getBytes:bytesPerRow:fromRegion:mipmapLevel:"),
                out_bgra.as_mut_ptr() as *mut c_void,
                (log_w * 4) as NSUInteger,
                MTLRegion {
                    origin: MTLOrigin { x: 0, y: 0, z: 0 },
                    size: MTLSize {
                        width: log_w as NSUInteger,
                        height: log_h as NSUInteger,
                        depth: 1,
                    },
                },
                0,
            );
            let mut gpu_rgba = out_bgra;
            for px in gpu_rgba.chunks_exact_mut(4) {
                px.swap(0, 2);
            }

            let mut sw_rgba = vec![0u8; (log_w * log_h * 4) as usize];
            for px in sw_rgba.chunks_exact_mut(4) {
                px.copy_from_slice(&[51, 102, 153, 255]);
            }
            assert!(draw_overlay_software(&mut sw_rgba, log_w, log_h, tr, &cmds));

            for &(px, py) in &[
                (2usize, 2usize),
                (26, 26),
                (12, 12),
                (54, 10),
                (70, 10),
                (30, 64),
                (70, 64),
                (75, 64),
            ] {
                let off = (py * log_w as usize + px) * 4;
                for c in 0..4 {
                    let diff = (gpu_rgba[off + c] as i32 - sw_rgba[off + c] as i32).abs();
                    assert!(
                        diff <= 2,
                        "Metal vs Software mismatch at ({px},{py}) ch {c}: gpu={:?} sw={:?}",
                        &gpu_rgba[off..off + 4],
                        &sw_rgba[off..off + 4],
                    );
                }
            }

            release_obj(tex);
            drop(ov);
            release_obj(queue);
            release_obj(device);
        }
    }
}
