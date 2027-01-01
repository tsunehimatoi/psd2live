//! Native macOS / iOS Metal `GpuBackend` (`P2L_GPU_BACKEND_METAL`), sharing the host's `id<MTLDevice>`
//! and `id<MTLCommandQueue>` on the same queue with zero readback and zero external crate dependencies.

mod render;
mod sys;

pub use sys::MetalTarget;

use super::{
    FrameScratch, GpuBackend, LowOp, MipLevel, TargetInfo, BACKEND_METAL, FILTER_ANISO_16X,
    FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
use std::collections::HashMap;
use std::ffi::{c_void, CStr, CString};
use std::mem::transmute;
use std::ptr;
#[cfg(p2l_precompiled_metal_shaders)]
use sys::{dispatch_data_create, dispatch_release};
use sys::{
    class_respondsToSelector, cls, nsstring, nsstring_to_rust, objc_bool_is_true, objc_msgSend,
    object_getClass, release_obj, retain_obj, sel, to_objc_bool, AutoreleasePool, Class, Id,
    MTLOrigin, MTLRegion, MTLSize, MtlMesh, MtlOffscreen, MtlTextureEntry, NSUInteger, ObjcBool,
    PipelineKey, Sel, SharedPage, MTL_BLEND_FACTOR_DST_COLOR, MTL_BLEND_FACTOR_ONE,
    MTL_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, MTL_BLEND_FACTOR_ZERO, MTL_COLOR_WRITE_MASK_ALL,
    MTL_COLOR_WRITE_MASK_NONE, MTL_COMPARE_FUNCTION_ALWAYS, MTL_COMPARE_FUNCTION_EQUAL,
    MTL_PIXEL_FORMAT_BGRA8_UNORM, MTL_PIXEL_FORMAT_STENCIL8, MTL_RESOURCE_STORAGE_MODE_SHARED,
    MTL_SAMPLER_ADDR_CLAMP_TO_EDGE, MTL_SAMPLER_MIN_MAG_LINEAR, MTL_SAMPLER_MIN_MAG_NEAREST,
    MTL_SAMPLER_MIP_LINEAR, MTL_SAMPLER_MIP_NOT_MIPMAPPED, MTL_STENCIL_OP_KEEP,
    MTL_STENCIL_OP_REPLACE, MTL_STORAGE_MODE_PRIVATE, MTL_STORAGE_MODE_SHARED,
    MTL_TEXTURE_TYPE_2D, MTL_TEXTURE_TYPE_2D_MULTISAMPLE, MTL_TEXTURE_USAGE_RENDER_TARGET,
    MTL_TEXTURE_USAGE_SHADER_READ,
};
#[cfg(target_os = "macos")]
use sys::MTL_STORAGE_MODE_MANAGED;

const MSL_SOURCE: &str = include_str!("../p2l_metal.metal");

pub struct MetalBackend {
    pub(super) device: Id,
    pub(super) queue: Id,
    pub(super) has_unified_memory: bool,
    adapter_name: CString,
    library: Id,
    fn_mesh_vs: Id,
    fn_mesh_fs: Id,
    fn_full_vs: Id,
    fn_comp_fs: Id,
    fn_down_fs: Id,
    pipelines: HashMap<PipelineKey, Id>,
    pub(super) stencil_disabled: Id,
    pub(super) stencil_write_one: Id,
    pub(super) stencil_test_one: Id,
    pub(super) sampler_nearest: Id,
    pub(super) sampler_bilinear: Id,
    sampler_trilinear: Id,
    sampler_aniso4: Id,
    sampler_aniso8: Id,
    sampler_aniso16: Id,
    pub(super) dummy_tex: Id,
    next_tex_id: u32,
    pub(super) textures: HashMap<u32, MtlTextureEntry>,
    pub(super) meshes: HashMap<u32, MtlMesh>,
    pub(super) layers: Vec<MtlOffscreen>,
    pub(super) mask_offscreen: MtlOffscreen,
    pub(super) snapshot_tex: Id,
    pub(super) snapshot_w: u32,
    pub(super) snapshot_h: u32,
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
                fn_down_fs,
                pipelines: HashMap::new(),
                stencil_disabled,
                stencil_write_one,
                stencil_test_one,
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
    pub(super) unsafe fn create_texture_2d(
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

    pub(super) unsafe fn pipeline_for(&mut self, key: PipelineKey) -> Option<Id> {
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

    pub(super) unsafe fn reclaim_pages(&mut self) {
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

    pub(super) unsafe fn alloc_upload_bytes(&mut self, data: &[u8]) -> Option<(Id, NSUInteger)> {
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

    pub(super) unsafe fn tag_used_pages(&mut self, cmd_buf: Id) {
        for page in &mut self.pages {
            if page.used > 0 && page.in_flight_cmd.is_null() {
                page.in_flight_cmd = retain_obj(cmd_buf);
            }
        }
        self.active_page = None;
    }

    pub(super) unsafe fn ensure_offscreen(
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

    pub(super) unsafe fn ensure_snapshot(&mut self, w: u32, h: u32) -> bool {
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
    pub(super) fn sampler_for(&self, tex: &MtlTextureEntry, nearest_mag: bool) -> Id {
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
        render::execute_frame(self, target, width, height, scratch, ops)
    }
}
