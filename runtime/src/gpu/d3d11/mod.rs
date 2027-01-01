//! Native Windows Direct3D 11 `GpuBackend` (`P2L_GPU_BACKEND_D3D11`) with zero external crate
//! dependencies. Supports both zero-copy host sharing (`ID3D11Device*` + `ID3D11DeviceContext*`)
//! and standalone hardware/WARP creation via dynamically loaded `d3d11.dll`.

#![allow(non_snake_case, non_camel_case_types, clippy::too_many_arguments)]

mod render;
mod resources;
mod sys;
#[cfg(all(test, feature = "gpu-software"))]
mod tests;

pub use self::resources::D3d11Target;
use self::resources::{D3d11Mesh, D3d11Offscreen, D3d11TextureEntry, DynamicBuf};
use self::sys::*;
use std::collections::HashMap;
use std::ffi::{c_void, CString};
use std::ptr;

pub struct D3d11Backend {
    pub(super) device: *mut c_void,
    pub(super) context: *mut c_void,
    pub(super) adapter_name: CString,
    // Shaders & input layouts
    pub(super) vs_mesh: *mut c_void,
    pub(super) ps_mesh: *mut c_void,
    pub(super) vs_full: *mut c_void,
    pub(super) ps_comp: *mut c_void,
    pub(super) ps_down: *mut c_void,
    pub(super) il_mesh: *mut c_void,
    // Fixed pipeline state objects
    // blend_states[blend_mode: 0..4][color_write: 0..2]
    pub(super) blend_states: [[*mut c_void; 2]; 4],
    // rs_states[cull: 0..3][msaa: 0..2]
    pub(super) rs_states: [[*mut c_void; 2]; 3],
    // ds_states[stencil_code: 0..3]
    pub(super) ds_states: [*mut c_void; 3],
    // samplers: 0=nearest, 1=bilinear, 2=trilinear(also s1), 3=aniso4, 4=aniso8, 5=aniso16
    pub(super) samplers: [*mut c_void; 6],
    // Shared uniform buffer & static clear-rect triangle VB
    pub(super) cb0: *mut c_void,
    pub(super) clear_tri_vb: *mut c_void,
    // Reusable dynamic inline buffers
    inline_pos_vb: DynamicBuf,
    inline_uv_vb: DynamicBuf,
    inline_idx_ib: DynamicBuf,
    // Dummy 1x1 transparent BGRA8 texture for unused SRV slots
    pub(super) dummy_tex: *mut c_void,
    pub(super) dummy_srv: *mut c_void,
    // User resources
    pub(super) next_tex_id: u32,
    textures: HashMap<u32, D3d11TextureEntry>,
    meshes: HashMap<u32, D3d11Mesh>,
    // Offscreen passes & snapshot copy target
    layers: Vec<D3d11Offscreen>,
    mask_offscreen: Option<D3d11Offscreen>,
    pub(super) snapshot_tex: *mut c_void,
    pub(super) snapshot_srv: *mut c_void,
    pub(super) snapshot_w: u32,
    pub(super) snapshot_h: u32,
}

impl Drop for D3d11Backend {
    fn drop(&mut self) {
        unsafe {
            // Do not clobber shared host RTVs/SRVs on Drop (including partial-init Drop);
            // `D3d11StateGuard` guarantees none of our views remain bound outside `execute_frame`.
            self.textures.clear();
            self.meshes.clear();
            self.layers.clear();
            self.mask_offscreen = None;
            com_release(self.snapshot_srv);
            com_release(self.snapshot_tex);
            com_release(self.dummy_srv);
            com_release(self.dummy_tex);
            self.inline_pos_vb.release();
            self.inline_uv_vb.release();
            self.inline_idx_ib.release();
            com_release(self.clear_tri_vb);
            com_release(self.cb0);
            for s in &mut self.samplers {
                com_release(*s);
                *s = ptr::null_mut();
            }
            for d in &mut self.ds_states {
                com_release(*d);
                *d = ptr::null_mut();
            }
            for row in &mut self.rs_states {
                for r in row {
                    com_release(*r);
                    *r = ptr::null_mut();
                }
            }
            for row in &mut self.blend_states {
                for b in row {
                    com_release(*b);
                    *b = ptr::null_mut();
                }
            }
            com_release(self.il_mesh);
            com_release(self.ps_down);
            com_release(self.ps_comp);
            com_release(self.vs_full);
            com_release(self.ps_mesh);
            com_release(self.vs_mesh);
            com_release(self.context);
            com_release(self.device);
        }
    }
}

impl D3d11Backend {
    pub fn new(d3d11_device: u64, d3d11_context: u64) -> Result<Self, String> {
        unsafe {
            let (device, context) = if d3d11_device != 0 && d3d11_context != 0 {
                let d = d3d11_device as *mut c_void;
                let c = d3d11_context as *mut c_void;
                com_add_ref(d);
                com_add_ref(c);
                (d, c)
            } else if d3d11_device != 0 && d3d11_context == 0 {
                let d = d3d11_device as *mut c_void;
                com_add_ref(d);
                let get_imm: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) =
                    std::mem::transmute(vtable_slot(d, 40));
                let mut c: *mut c_void = ptr::null_mut();
                get_imm(d, &mut c);
                if c.is_null() {
                    com_release(d);
                    return Err("ID3D11Device::GetImmediateContext returned null".to_string());
                }
                (d, c)
            } else if d3d11_device == 0 && d3d11_context == 0 {
                create_standalone_d3d11_device()?
            } else {
                return Err(
                    "Direct3D 11 device pointer is null while context pointer is non-null"
                        .to_string(),
                );
            };

            // Validate feature level >= 11.0 (`ID3D11Device::GetFeatureLevel`, vtable slot 37)
            // and immediate context type (`ID3D11DeviceContext::GetType`, vtable slot 112).
            let get_feature_level: unsafe extern "system" fn(*mut c_void) -> u32 =
                std::mem::transmute(vtable_slot(device, 37));
            let feature_level = get_feature_level(device);
            if feature_level < D3D_FEATURE_LEVEL_11_0 {
                com_release(context);
                com_release(device);
                return Err(format!(
                    "Direct3D 11 device feature level 0x{:04x} is below required 11.0 (0x{:04x})",
                    feature_level, D3D_FEATURE_LEVEL_11_0
                ));
            }
            let get_ctx_type: unsafe extern "system" fn(*mut c_void) -> u32 =
                std::mem::transmute(vtable_slot(context, 112));
            let ctx_type = get_ctx_type(context);
            if ctx_type != D3D11_DEVICE_CONTEXT_IMMEDIATE {
                com_release(context);
                com_release(device);
                return Err(format!(
                    "Direct3D 11 device context must be an immediate context (got type {ctx_type})"
                ));
            }

            let adapter_name = Self::query_adapter_name(device);

            let mut backend = Self {
                device,
                context,
                adapter_name,
                vs_mesh: ptr::null_mut(),
                ps_mesh: ptr::null_mut(),
                vs_full: ptr::null_mut(),
                ps_comp: ptr::null_mut(),
                ps_down: ptr::null_mut(),
                il_mesh: ptr::null_mut(),
                blend_states: [[ptr::null_mut(); 2]; 4],
                rs_states: [[ptr::null_mut(); 2]; 3],
                ds_states: [ptr::null_mut(); 3],
                samplers: [ptr::null_mut(); 6],
                cb0: ptr::null_mut(),
                clear_tri_vb: ptr::null_mut(),
                inline_pos_vb: DynamicBuf::new(D3D11_BIND_VERTEX_BUFFER),
                inline_uv_vb: DynamicBuf::new(D3D11_BIND_VERTEX_BUFFER),
                inline_idx_ib: DynamicBuf::new(D3D11_BIND_INDEX_BUFFER),
                dummy_tex: ptr::null_mut(),
                dummy_srv: ptr::null_mut(),
                next_tex_id: 1,
                textures: HashMap::new(),
                meshes: HashMap::new(),
                layers: Vec::new(),
                mask_offscreen: None,
                snapshot_tex: ptr::null_mut(),
                snapshot_srv: ptr::null_mut(),
                snapshot_w: 0,
                snapshot_h: 0,
            };

            backend.init_resources()?;

            let removed = backend.device_removed_reason();
            if removed != 0 {
                return Err(format!(
                    "D3D11 device removed during initialization: HRESULT 0x{:08x}",
                    removed as u32
                ));
            }
            Ok(backend)
        }
    }
}
