//! Direct3D 11 pipeline state guard, offscreen/target management, shader initialization,
//! and reusable GPU resource helpers.

use super::sys::*;
use super::D3d11Backend;
use crate::gpu::{
    FILTER_ANISO_16X, FILTER_ANISO_4X, FILTER_ANISO_8X, FILTER_NEAREST, FILTER_TRILINEAR,
};
#[cfg(not(p2l_precompiled_d3d12_shaders))]
use std::ffi::CStr;
use std::ffi::{c_void, CString};
use std::ptr;

pub(super) struct SavedShaderStage {
    pub(super) shader: *mut c_void,
    pub(super) instances: [*mut c_void; D3D11_SHADER_MAX_INTERFACES],
    pub(super) num_instances: u32,
}

impl SavedShaderStage {
    fn new_query_buf() -> Self {
        Self {
            shader: ptr::null_mut(),
            instances: [ptr::null_mut(); D3D11_SHADER_MAX_INTERFACES],
            num_instances: D3D11_SHADER_MAX_INTERFACES as u32,
        }
    }

    #[inline]
    fn instance_count(&self) -> u32 {
        (self.num_instances as usize).min(D3D11_SHADER_MAX_INTERFACES) as u32
    }

    #[inline]
    fn instances_ptr(&self) -> *const *mut c_void {
        if self.instance_count() > 0 {
            self.instances.as_ptr()
        } else {
            ptr::null()
        }
    }

    pub(super) unsafe fn release(&mut self) {
        let count = self.instance_count() as usize;
        for inst in &mut self.instances[..count] {
            com_release(*inst);
            *inst = ptr::null_mut();
        }
        com_release(self.shader);
        self.shader = ptr::null_mut();
        self.num_instances = 0;
    }
}

/// RAII guard that captures all host `ID3D11DeviceContext` pipeline state touched or cleared by
/// `execute_frame`, disables active optional stages (GS/HS/DS/SO/predication) prior to drawing,
/// and unconditionally restores host state + releases all queried COM references on `Drop`.
pub(super) struct D3d11StateGuard {
    pub(super) ctx: *mut c_void,
    // RS
    pub(super) rs_state: *mut c_void,
    pub(super) num_viewports: u32,
    pub(super) viewports: [D3D11_VIEWPORT; D3D11_VIEWPORT_AND_SCISSORRECT_OBJECT_COUNT_PER_PIPELINE],
    pub(super) num_scissors: u32,
    pub(super) scissors: [D3D11_RECT; D3D11_VIEWPORT_AND_SCISSORRECT_OBJECT_COUNT_PER_PIPELINE],
    // OM
    pub(super) blend_state: *mut c_void,
    pub(super) blend_factor: [f32; 4],
    pub(super) sample_mask: u32,
    pub(super) ds_state: *mut c_void,
    pub(super) stencil_ref: u32,
    pub(super) rtvs: [*mut c_void; D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT],
    pub(super) dsv: *mut c_void,
    // IA
    pub(super) input_layout: *mut c_void,
    pub(super) topology: u32,
    pub(super) vbs: [*mut c_void; 2],
    pub(super) vb_strides: [u32; 2],
    pub(super) vb_offsets: [u32; 2],
    pub(super) ib: *mut c_void,
    pub(super) ib_format: u32,
    pub(super) ib_offset: u32,
    // VS / PS
    pub(super) vs: SavedShaderStage,
    pub(super) vs_cb0: *mut c_void,
    pub(super) ps: SavedShaderStage,
    pub(super) ps_cb0: *mut c_void,
    pub(super) ps_srvs: [*mut c_void; 3],
    pub(super) ps_samplers: [*mut c_void; 2],
    // GS / HS / DS / SO / Predication
    pub(super) gs: SavedShaderStage,
    pub(super) hs: SavedShaderStage,
    pub(super) ds: SavedShaderStage,
    pub(super) so_targets: [*mut c_void; D3D11_SO_BUFFER_SLOT_COUNT],
    pub(super) predicate: *mut c_void,
    pub(super) predicate_value: BOOL,
}

impl D3d11StateGuard {
    pub(super) unsafe fn capture_and_clear_stages(ctx: *mut c_void) -> Self {
        let mut guard = Self {
            ctx,
            rs_state: ptr::null_mut(),
            num_viewports: D3D11_VIEWPORT_AND_SCISSORRECT_OBJECT_COUNT_PER_PIPELINE as u32,
            viewports: std::mem::zeroed(),
            num_scissors: D3D11_VIEWPORT_AND_SCISSORRECT_OBJECT_COUNT_PER_PIPELINE as u32,
            scissors: std::mem::zeroed(),
            blend_state: ptr::null_mut(),
            blend_factor: [1.0; 4],
            sample_mask: 0xffff_ffff,
            ds_state: ptr::null_mut(),
            stencil_ref: 0,
            rtvs: [ptr::null_mut(); D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT],
            dsv: ptr::null_mut(),
            input_layout: ptr::null_mut(),
            topology: 0,
            vbs: [ptr::null_mut(); 2],
            vb_strides: [0; 2],
            vb_offsets: [0; 2],
            ib: ptr::null_mut(),
            ib_format: 0,
            ib_offset: 0,
            vs: SavedShaderStage::new_query_buf(),
            vs_cb0: ptr::null_mut(),
            ps: SavedShaderStage::new_query_buf(),
            ps_cb0: ptr::null_mut(),
            ps_srvs: [ptr::null_mut(); 3],
            ps_samplers: [ptr::null_mut(); 2],
            gs: SavedShaderStage::new_query_buf(),
            hs: SavedShaderStage::new_query_buf(),
            ds: SavedShaderStage::new_query_buf(),
            so_targets: [ptr::null_mut(); D3D11_SO_BUFFER_SLOT_COUNT],
            predicate: ptr::null_mut(),
            predicate_value: 0,
        };

        // Query RS (slots 94, 95, 96)
        let rs_get_state: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) =
            std::mem::transmute(vtable_slot(ctx, 94));
        rs_get_state(ctx, &mut guard.rs_state);

        let rs_get_vp: unsafe extern "system" fn(*mut c_void, *mut u32, *mut D3D11_VIEWPORT) =
            std::mem::transmute(vtable_slot(ctx, 95));
        rs_get_vp(ctx, &mut guard.num_viewports, guard.viewports.as_mut_ptr());

        let rs_get_sc: unsafe extern "system" fn(*mut c_void, *mut u32, *mut D3D11_RECT) =
            std::mem::transmute(vtable_slot(ctx, 96));
        rs_get_sc(ctx, &mut guard.num_scissors, guard.scissors.as_mut_ptr());

        // Query OM (slots 89, 91, 92)
        let om_get_rt: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *mut *mut c_void,
            *mut *mut c_void,
        ) = std::mem::transmute(vtable_slot(ctx, 89));
        om_get_rt(
            ctx,
            D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT as u32,
            guard.rtvs.as_mut_ptr(),
            &mut guard.dsv,
        );

        let om_get_blend: unsafe extern "system" fn(
            *mut c_void,
            *mut *mut c_void,
            *mut [f32; 4],
            *mut u32,
        ) = std::mem::transmute(vtable_slot(ctx, 91));
        om_get_blend(
            ctx,
            &mut guard.blend_state,
            &mut guard.blend_factor,
            &mut guard.sample_mask,
        );

        let om_get_ds: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut u32) =
            std::mem::transmute(vtable_slot(ctx, 92));
        om_get_ds(ctx, &mut guard.ds_state, &mut guard.stencil_ref);

        // Query IA (slots 78, 79, 80, 83)
        let ia_get_il: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) =
            std::mem::transmute(vtable_slot(ctx, 78));
        ia_get_il(ctx, &mut guard.input_layout);

        let ia_get_vb: unsafe extern "system" fn(
            *mut c_void,
            u32,
            u32,
            *mut *mut c_void,
            *mut u32,
            *mut u32,
        ) = std::mem::transmute(vtable_slot(ctx, 79));
        ia_get_vb(
            ctx,
            0,
            2,
            guard.vbs.as_mut_ptr(),
            guard.vb_strides.as_mut_ptr(),
            guard.vb_offsets.as_mut_ptr(),
        );

        let ia_get_ib: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut u32, *mut u32) =
            std::mem::transmute(vtable_slot(ctx, 80));
        ia_get_ib(ctx, &mut guard.ib, &mut guard.ib_format, &mut guard.ib_offset);

        let ia_get_topo: unsafe extern "system" fn(*mut c_void, *mut u32) =
            std::mem::transmute(vtable_slot(ctx, 83));
        ia_get_topo(ctx, &mut guard.topology);

        // Query VS & PS (slots 72, 73, 74, 75, 76, 77)
        let vs_get_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
            std::mem::transmute(vtable_slot(ctx, 72));
        vs_get_cb(ctx, 0, 1, &mut guard.vs_cb0);

        let ps_get_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
            std::mem::transmute(vtable_slot(ctx, 73));
        ps_get_srvs(ctx, 0, 3, guard.ps_srvs.as_mut_ptr());

        let ps_get_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut *mut c_void,
            *mut *mut c_void,
            *mut u32,
        ) = std::mem::transmute(vtable_slot(ctx, 74));
        ps_get_shader(
            ctx,
            &mut guard.ps.shader,
            guard.ps.instances.as_mut_ptr(),
            &mut guard.ps.num_instances,
        );

        let ps_get_samplers: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
            std::mem::transmute(vtable_slot(ctx, 75));
        ps_get_samplers(ctx, 0, 2, guard.ps_samplers.as_mut_ptr());

        let vs_get_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut *mut c_void,
            *mut *mut c_void,
            *mut u32,
        ) = std::mem::transmute(vtable_slot(ctx, 76));
        vs_get_shader(
            ctx,
            &mut guard.vs.shader,
            guard.vs.instances.as_mut_ptr(),
            &mut guard.vs.num_instances,
        );

        let ps_get_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
            std::mem::transmute(vtable_slot(ctx, 77));
        ps_get_cb(ctx, 0, 1, &mut guard.ps_cb0);

        // Query GS / HS / DS / SO / Predication (slots 82, 98, 102, 93, 86)
        let gs_get_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut *mut c_void,
            *mut *mut c_void,
            *mut u32,
        ) = std::mem::transmute(vtable_slot(ctx, 82));
        gs_get_shader(
            ctx,
            &mut guard.gs.shader,
            guard.gs.instances.as_mut_ptr(),
            &mut guard.gs.num_instances,
        );

        let hs_get_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut *mut c_void,
            *mut *mut c_void,
            *mut u32,
        ) = std::mem::transmute(vtable_slot(ctx, 98));
        hs_get_shader(
            ctx,
            &mut guard.hs.shader,
            guard.hs.instances.as_mut_ptr(),
            &mut guard.hs.num_instances,
        );

        let ds_get_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut *mut c_void,
            *mut *mut c_void,
            *mut u32,
        ) = std::mem::transmute(vtable_slot(ctx, 102));
        ds_get_shader(
            ctx,
            &mut guard.ds.shader,
            guard.ds.instances.as_mut_ptr(),
            &mut guard.ds.num_instances,
        );

        let so_get_targets: unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) =
            std::mem::transmute(vtable_slot(ctx, 93));
        so_get_targets(
            ctx,
            D3D11_SO_BUFFER_SLOT_COUNT as u32,
            guard.so_targets.as_mut_ptr(),
        );

        let get_pred: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut BOOL) =
            std::mem::transmute(vtable_slot(ctx, 86));
        get_pred(ctx, &mut guard.predicate, &mut guard.predicate_value);

        // Disable active optional host stages & predication before issuing our draws.
        let gs_set_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const *mut c_void,
            u32,
        ) = std::mem::transmute(vtable_slot(ctx, 23));
        gs_set_shader(ctx, ptr::null_mut(), ptr::null(), 0);

        let hs_set_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const *mut c_void,
            u32,
        ) = std::mem::transmute(vtable_slot(ctx, 60));
        hs_set_shader(ctx, ptr::null_mut(), ptr::null(), 0);

        let ds_set_shader: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const *mut c_void,
            u32,
        ) = std::mem::transmute(vtable_slot(ctx, 64));
        ds_set_shader(ctx, ptr::null_mut(), ptr::null(), 0);

        let so_set_targets: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *const *mut c_void,
            *const u32,
        ) = std::mem::transmute(vtable_slot(ctx, 37));
        so_set_targets(ctx, 0, ptr::null(), ptr::null());

        let set_pred: unsafe extern "system" fn(*mut c_void, *mut c_void, BOOL) =
            std::mem::transmute(vtable_slot(ctx, 30));
        set_pred(ctx, ptr::null_mut(), 0);

        guard
    }
}

impl Drop for D3d11StateGuard {
    fn drop(&mut self) {
        unsafe {
            let ctx = self.ctx;

            // Unbind our PS SRVs before restoring host RTVs to prevent SRV/RTV hazards.
            let null_srvs = [ptr::null_mut(); 3];
            let ps_set_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 8));
            ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());

            // Restore OM RTVs/DSV first, then host PS SRVs.
            let om_set_rt: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const *mut c_void,
                *mut c_void,
            ) = std::mem::transmute(vtable_slot(ctx, 33));
            om_set_rt(
                ctx,
                D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT as u32,
                self.rtvs.as_ptr(),
                self.dsv,
            );

            ps_set_srvs(ctx, 0, 3, self.ps_srvs.as_ptr());

            let ps_set_samplers: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const *mut c_void,
            ) = std::mem::transmute(vtable_slot(ctx, 10));
            ps_set_samplers(ctx, 0, 2, self.ps_samplers.as_ptr());

            let vs_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 7));
            vs_set_cb(ctx, 0, 1, &self.vs_cb0);

            let ps_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 16));
            ps_set_cb(ctx, 0, 1, &self.ps_cb0);

            let vs_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 11));
            vs_set_shader(
                ctx,
                self.vs.shader,
                self.vs.instances_ptr(),
                self.vs.instance_count(),
            );

            let ps_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 9));
            ps_set_shader(
                ctx,
                self.ps.shader,
                self.ps.instances_ptr(),
                self.ps.instance_count(),
            );

            let gs_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 23));
            gs_set_shader(
                ctx,
                self.gs.shader,
                self.gs.instances_ptr(),
                self.gs.instance_count(),
            );

            let hs_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 60));
            hs_set_shader(
                ctx,
                self.hs.shader,
                self.hs.instances_ptr(),
                self.hs.instance_count(),
            );

            let ds_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 64));
            ds_set_shader(
                ctx,
                self.ds.shader,
                self.ds.instances_ptr(),
                self.ds.instance_count(),
            );

            let so_set_targets: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const *mut c_void,
                *const u32,
            ) = std::mem::transmute(vtable_slot(ctx, 37));
            if self.so_targets.iter().any(|p| !p.is_null()) {
                let mut offsets = [0u32; D3D11_SO_BUFFER_SLOT_COUNT];
                for (dst_off, &buf) in offsets.iter_mut().zip(self.so_targets.iter()) {
                    *dst_off = if buf.is_null() { 0 } else { u32::MAX };
                }
                so_set_targets(
                    ctx,
                    D3D11_SO_BUFFER_SLOT_COUNT as u32,
                    self.so_targets.as_ptr(),
                    offsets.as_ptr(),
                );
            } else {
                so_set_targets(ctx, 0, ptr::null(), ptr::null());
            }

            let set_pred: unsafe extern "system" fn(*mut c_void, *mut c_void, BOOL) =
                std::mem::transmute(vtable_slot(ctx, 30));
            set_pred(ctx, self.predicate, self.predicate_value);

            let ia_set_il: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 17));
            ia_set_il(ctx, self.input_layout);

            let ia_set_topo: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(vtable_slot(ctx, 24));
            ia_set_topo(ctx, self.topology);

            let ia_set_vb: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const *mut c_void,
                *const u32,
                *const u32,
            ) = std::mem::transmute(vtable_slot(ctx, 18));
            ia_set_vb(
                ctx,
                0,
                2,
                self.vbs.as_ptr(),
                self.vb_strides.as_ptr(),
                self.vb_offsets.as_ptr(),
            );

            let ia_set_ib: unsafe extern "system" fn(*mut c_void, *mut c_void, u32, u32) =
                std::mem::transmute(vtable_slot(ctx, 19));
            ia_set_ib(ctx, self.ib, self.ib_format, self.ib_offset);

            let om_set_blend: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const [f32; 4],
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 35));
            om_set_blend(ctx, self.blend_state, &self.blend_factor, self.sample_mask);

            let om_set_ds: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
                std::mem::transmute(vtable_slot(ctx, 36));
            om_set_ds(ctx, self.ds_state, self.stencil_ref);

            let rs_set_state: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 43));
            rs_set_state(ctx, self.rs_state);

            let rs_set_vp: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_VIEWPORT) =
                std::mem::transmute(vtable_slot(ctx, 44));
            let vp_count =
                (self.num_viewports as usize).min(D3D11_VIEWPORT_AND_SCISSORRECT_OBJECT_COUNT_PER_PIPELINE) as u32;
            rs_set_vp(
                ctx,
                vp_count,
                if vp_count > 0 { self.viewports.as_ptr() } else { ptr::null() },
            );

            let rs_set_sc: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_RECT) =
                std::mem::transmute(vtable_slot(ctx, 45));
            let sc_count =
                (self.num_scissors as usize).min(D3D11_VIEWPORT_AND_SCISSORRECT_OBJECT_COUNT_PER_PIPELINE) as u32;
            rs_set_sc(
                ctx,
                sc_count,
                if sc_count > 0 { self.scissors.as_ptr() } else { ptr::null() },
            );

            // Release every COM pointer returned by `ID3D11DeviceContext::*Get*`.
            com_release(self.rs_state);
            com_release(self.blend_state);
            com_release(self.ds_state);
            for &r in &self.rtvs {
                com_release(r);
            }
            com_release(self.dsv);
            com_release(self.input_layout);
            for &vb in &self.vbs {
                com_release(vb);
            }
            com_release(self.ib);
            self.vs.release();
            com_release(self.vs_cb0);
            self.ps.release();
            com_release(self.ps_cb0);
            for &srv in &self.ps_srvs {
                com_release(srv);
            }
            for &samp in &self.ps_samplers {
                com_release(samp);
            }
            self.gs.release();
            self.hs.release();
            self.ds.release();
            for &so in &self.so_targets {
                com_release(so);
            }
            com_release(self.predicate);
        }
    }
}

pub(super) struct D3d11TextureEntry {
    pub(super) tex: *mut c_void,
    pub(super) srv: *mut c_void,
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) mipmapped: bool,
    pub(super) filtering: i32,
}

impl Drop for D3d11TextureEntry {
    fn drop(&mut self) {
        unsafe {
            com_release(self.srv);
            com_release(self.tex);
        }
    }
}

pub(super) struct DynamicBuf {
    pub(super) buf: *mut c_void,
    pub(super) cap: u32,
    pub(super) used: u32,
    pub(super) bind_flags: u32,
}

impl DynamicBuf {
    pub(super) fn new(bind_flags: u32) -> Self {
        Self {
            buf: ptr::null_mut(),
            cap: 0,
            used: 0,
            bind_flags,
        }
    }

    pub(super) fn release(&mut self) {
        unsafe { com_release(self.buf) };
        self.buf = ptr::null_mut();
        self.cap = 0;
        self.used = 0;
    }
}

impl Drop for DynamicBuf {
    fn drop(&mut self) {
        self.release();
    }
}

pub(super) struct D3d11Mesh {
    pub(super) pos_buf: *mut c_void,
    pub(super) pos_cap: u32,
    pub(super) pos_bytes: u32,
    pub(super) uv_buf: *mut c_void,
    pub(super) uv_cap: u32,
    pub(super) uv_bytes: u32,
    pub(super) idx_buf: *mut c_void,
    pub(super) idx_cap: u32,
    pub(super) idx_count: u32,
}

impl Default for D3d11Mesh {
    fn default() -> Self {
        Self {
            pos_buf: ptr::null_mut(),
            pos_cap: 0,
            pos_bytes: 0,
            uv_buf: ptr::null_mut(),
            uv_cap: 0,
            uv_bytes: 0,
            idx_buf: ptr::null_mut(),
            idx_cap: 0,
            idx_count: 0,
        }
    }
}

impl Drop for D3d11Mesh {
    fn drop(&mut self) {
        unsafe {
            com_release(self.pos_buf);
            com_release(self.uv_buf);
            com_release(self.idx_buf);
        }
    }
}

pub(super) struct D3d11Offscreen {
    pub(super) color_tex: *mut c_void,
    pub(super) rtv: *mut c_void,
    pub(super) srv: *mut c_void,
    pub(super) ds_tex: *mut c_void,
    pub(super) dsv: *mut c_void,
    pub(super) width: u32,
    pub(super) height: u32,
}

impl D3d11Offscreen {
    pub(super) fn release(&mut self) {
        unsafe {
            com_release(self.dsv);
            com_release(self.ds_tex);
            com_release(self.srv);
            com_release(self.rtv);
            com_release(self.color_tex);
        }
        self.dsv = ptr::null_mut();
        self.ds_tex = ptr::null_mut();
        self.srv = ptr::null_mut();
        self.rtv = ptr::null_mut();
        self.color_tex = ptr::null_mut();
        self.width = 0;
        self.height = 0;
    }
}

impl Drop for D3d11Offscreen {
    fn drop(&mut self) {
        self.release();
    }
}

pub struct D3d11Target {
    pub(super) capacity_width: u32,
    pub(super) capacity_height: u32,
    pub(super) effective_samples: u32,
    pub(super) effective_scale: u32,
    pub(super) resolve_tex: *mut c_void,
    pub(super) resolve_rtv: *mut c_void,
    pub(super) msaa_tex: *mut c_void,
    pub(super) msaa_rtv: *mut c_void,
    pub(super) ssaa_tex: *mut c_void,
    pub(super) ssaa_rtv: *mut c_void,
    pub(super) ssaa_srv: *mut c_void,
    pub(super) ds_tex: *mut c_void,
    pub(super) dsv: *mut c_void,
    pub(super) staging_tex: *mut c_void,
    pub(super) staging_w: u32,
    pub(super) staging_h: u32,
}

impl D3d11Target {
    pub(super) fn empty() -> Self {
        Self {
            capacity_width: 0,
            capacity_height: 0,
            effective_samples: 1,
            effective_scale: 1,
            resolve_tex: ptr::null_mut(),
            resolve_rtv: ptr::null_mut(),
            msaa_tex: ptr::null_mut(),
            msaa_rtv: ptr::null_mut(),
            ssaa_tex: ptr::null_mut(),
            ssaa_rtv: ptr::null_mut(),
            ssaa_srv: ptr::null_mut(),
            ds_tex: ptr::null_mut(),
            dsv: ptr::null_mut(),
            staging_tex: ptr::null_mut(),
            staging_w: 0,
            staging_h: 0,
        }
    }

    pub(super) fn release_all(&mut self) {
        unsafe {
            com_release(self.staging_tex);
            com_release(self.dsv);
            com_release(self.ds_tex);
            com_release(self.ssaa_srv);
            com_release(self.ssaa_rtv);
            com_release(self.ssaa_tex);
            com_release(self.msaa_rtv);
            com_release(self.msaa_tex);
            com_release(self.resolve_rtv);
            com_release(self.resolve_tex);
        }
        self.staging_tex = ptr::null_mut();
        self.staging_w = 0;
        self.staging_h = 0;
        self.dsv = ptr::null_mut();
        self.ds_tex = ptr::null_mut();
        self.ssaa_srv = ptr::null_mut();
        self.ssaa_rtv = ptr::null_mut();
        self.ssaa_tex = ptr::null_mut();
        self.msaa_rtv = ptr::null_mut();
        self.msaa_tex = ptr::null_mut();
        self.resolve_rtv = ptr::null_mut();
        self.resolve_tex = ptr::null_mut();
        self.capacity_width = 0;
        self.capacity_height = 0;
        self.effective_samples = 1;
        self.effective_scale = 1;
    }
}

impl Drop for D3d11Target {
    fn drop(&mut self) {
        self.release_all();
    }
}

impl D3d11Backend {
    pub(super) unsafe fn init_resources(&mut self) -> Result<(), String> {
        #[cfg(p2l_precompiled_d3d12_shaders)]
        let (vs_mesh_bc, ps_mesh_bc, vs_full_bc, ps_comp_bc, ps_down_bc): (
            &[u8],
            &[u8],
            &[u8],
            &[u8],
            &[u8],
        ) = (
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_mesh_vs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_mesh_fs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_fullscreen_vs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_composite_fs.dxbc")),
            include_bytes!(concat!(env!("OUT_DIR"), "/p2l_downsample_fs.dxbc")),
        );

        #[cfg(not(p2l_precompiled_d3d12_shaders))]
        let (vs_mesh_v, ps_mesh_v, vs_full_v, ps_comp_v, ps_down_v) = {
            let d3d_compile = get_d3d_compile()?;
            let compile_hlsl = |entry: &CStr, target_profile: &CStr| -> Result<Vec<u8>, String> {
                let mut code_blob: *mut c_void = ptr::null_mut();
                let mut err_blob: *mut c_void = ptr::null_mut();
                let hr = d3d_compile(
                    HLSL_SOURCE.as_ptr() as *const c_void,
                    HLSL_SOURCE.len(),
                    c"p2l_d3d12.hlsl".as_ptr(),
                    ptr::null(),
                    ptr::null(),
                    entry.as_ptr(),
                    target_profile.as_ptr(),
                    1 << 15, // D3DCOMPILE_OPTIMIZATION_LEVEL3
                    0,
                    &mut code_blob,
                    &mut err_blob,
                );
                if hr < 0 || code_blob.is_null() {
                    com_release(code_blob);
                    let msg = if !err_blob.is_null() {
                        let (p, n) = blob_bytes(err_blob);
                        let s = if !p.is_null() && n > 0 {
                            String::from_utf8_lossy(std::slice::from_raw_parts(
                                p as *const u8,
                                n,
                            ))
                            .into_owned()
                        } else {
                            format!("HRESULT 0x{:08x}", hr as u32)
                        };
                        com_release(err_blob);
                        s
                    } else {
                        format!("HRESULT 0x{:08x}", hr as u32)
                    };
                    return Err(format!("HLSL compile failed ({entry:?}): {msg}"));
                }
                if !err_blob.is_null() {
                    com_release(err_blob);
                }
                let (p, n) = blob_bytes(code_blob);
                if p.is_null() || n == 0 {
                    com_release(code_blob);
                    return Err(format!("HLSL compile returned empty bytecode ({entry:?})"));
                }
                let vec = std::slice::from_raw_parts(p as *const u8, n).to_vec();
                com_release(code_blob);
                Ok(vec)
            };
            (
                compile_hlsl(c"p2l_mesh_vs", c"vs_5_0")?,
                compile_hlsl(c"p2l_mesh_fs", c"ps_5_0")?,
                compile_hlsl(c"p2l_fullscreen_vs", c"vs_5_0")?,
                compile_hlsl(c"p2l_composite_fs", c"ps_5_0")?,
                compile_hlsl(c"p2l_downsample_fs", c"ps_5_0")?,
            )
        };
        #[cfg(not(p2l_precompiled_d3d12_shaders))]
        let (vs_mesh_bc, ps_mesh_bc, vs_full_bc, ps_comp_bc, ps_down_bc) = (
            vs_mesh_v.as_slice(),
            ps_mesh_v.as_slice(),
            vs_full_v.as_slice(),
            ps_comp_v.as_slice(),
            ps_down_v.as_slice(),
        );

        let create_vs: unsafe extern "system" fn(
            *mut c_void,
            *const c_void,
            usize,
            *mut c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 12));
        let create_ps: unsafe extern "system" fn(
            *mut c_void,
            *const c_void,
            usize,
            *mut c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 15));
        let create_il: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_INPUT_ELEMENT_DESC,
            u32,
            *const c_void,
            usize,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 11));

        let make_vs = |bc: &[u8], name: &str| -> Result<*mut c_void, String> {
            let mut out: *mut c_void = ptr::null_mut();
            let hr = create_vs(
                self.device,
                bc.as_ptr() as *const c_void,
                bc.len(),
                ptr::null_mut(),
                &mut out,
            );
            if hr < 0 || out.is_null() {
                Err(format!("CreateVertexShader({name}) failed: 0x{:08x}", hr as u32))
            } else {
                Ok(out)
            }
        };
        let make_ps = |bc: &[u8], name: &str| -> Result<*mut c_void, String> {
            let mut out: *mut c_void = ptr::null_mut();
            let hr = create_ps(
                self.device,
                bc.as_ptr() as *const c_void,
                bc.len(),
                ptr::null_mut(),
                &mut out,
            );
            if hr < 0 || out.is_null() {
                Err(format!("CreatePixelShader({name}) failed: 0x{:08x}", hr as u32))
            } else {
                Ok(out)
            }
        };

        self.vs_mesh = make_vs(vs_mesh_bc, "p2l_mesh_vs")?;
        self.ps_mesh = make_ps(ps_mesh_bc, "p2l_mesh_fs")?;
        self.vs_full = make_vs(vs_full_bc, "p2l_fullscreen_vs")?;
        self.ps_comp = make_ps(ps_comp_bc, "p2l_composite_fs")?;
        self.ps_down = make_ps(ps_down_bc, "p2l_downsample_fs")?;

        // Input layouts
        let mesh_elems = [
            D3D11_INPUT_ELEMENT_DESC {
                SemanticName: c"POSITION".as_ptr(),
                SemanticIndex: 0,
                Format: DXGI_FORMAT_R32G32_FLOAT,
                InputSlot: 0,
                AlignedByteOffset: 0,
                InputSlotClass: 0, // PER_VERTEX_DATA
                InstanceDataStepRate: 0,
            },
            D3D11_INPUT_ELEMENT_DESC {
                SemanticName: c"TEXCOORD".as_ptr(),
                SemanticIndex: 0,
                Format: DXGI_FORMAT_R32G32_FLOAT,
                InputSlot: 1,
                AlignedByteOffset: 0,
                InputSlotClass: 0,
                InstanceDataStepRate: 0,
            },
        ];
        let hr = create_il(
            self.device,
            mesh_elems.as_ptr(),
            mesh_elems.len() as u32,
            vs_mesh_bc.as_ptr() as *const c_void,
            vs_mesh_bc.len(),
            &mut self.il_mesh,
        );
        if hr < 0 || self.il_mesh.is_null() {
            return Err(format!("CreateInputLayout(mesh) failed: 0x{:08x}", hr as u32));
        }

        // Blend states: 4 modes x 2 color_write masks
        // D3D11_BLEND: ZERO=1, ONE=2, INV_SRC_ALPHA=6, DEST_COLOR=9; OP_ADD=1
        let create_bs: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_BLEND_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 20));
        let empty_rt = D3D11_RENDER_TARGET_BLEND_DESC {
            BlendEnable: 0,
            SrcBlend: 2,
            DestBlend: 1,
            BlendOp: 1,
            SrcBlendAlpha: 2,
            DestBlendAlpha: 1,
            BlendOpAlpha: 1,
            RenderTargetWriteMask: 0x0f,
        };
        for blend in 0..4usize {
            for cw in 0..2usize {
                let write_mask = if cw == 1 { 0x0f } else { 0x00 };
                let rt0 = match blend {
                    0 => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 0,
                        SrcBlend: 2,
                        DestBlend: 1,
                        BlendOp: 1,
                        SrcBlendAlpha: 2,
                        DestBlendAlpha: 1,
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                    1 => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 1,
                        SrcBlend: 2,      // ONE
                        DestBlend: 6,     // INV_SRC_ALPHA
                        BlendOp: 1,       // ADD
                        SrcBlendAlpha: 2, // ONE
                        DestBlendAlpha: 6,
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                    2 => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 1,
                        SrcBlend: 2,      // ONE
                        DestBlend: 2,     // ONE
                        BlendOp: 1,       // ADD
                        SrcBlendAlpha: 1, // ZERO
                        DestBlendAlpha: 2, // ONE
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                    _ => D3D11_RENDER_TARGET_BLEND_DESC {
                        BlendEnable: 1,
                        SrcBlend: 9,      // DEST_COLOR
                        DestBlend: 6,     // INV_SRC_ALPHA
                        BlendOp: 1,       // ADD
                        SrcBlendAlpha: 1, // ZERO
                        DestBlendAlpha: 2, // ONE
                        BlendOpAlpha: 1,
                        RenderTargetWriteMask: write_mask,
                    },
                };
                let bd = D3D11_BLEND_DESC {
                    AlphaToCoverageEnable: 0,
                    IndependentBlendEnable: 0,
                    RenderTarget: [
                        rt0, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt, empty_rt,
                    ],
                };
                let hr = create_bs(self.device, &bd, &mut self.blend_states[blend][cw]);
                if hr < 0 || self.blend_states[blend][cw].is_null() {
                    return Err(format!("CreateBlendState failed: 0x{:08x}", hr as u32));
                }
            }
        }

        // Rasterizer states: 3 cull modes x 2 msaa flags
        let create_rs: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_RASTERIZER_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 22));
        for cull in 0..3usize {
            for msaa in 0..2usize {
                let rd = D3D11_RASTERIZER_DESC {
                    FillMode: 3, // SOLID
                    CullMode: match cull {
                        1 => 3, // BACK
                        2 => 2, // FRONT
                        _ => 1, // NONE
                    },
                    FrontCounterClockwise: 1,
                    DepthBias: 0,
                    DepthBiasClamp: 0.0,
                    SlopeScaledDepthBias: 0.0,
                    DepthClipEnable: 1,
                    ScissorEnable: 1,
                    MultisampleEnable: msaa as BOOL,
                    AntialiasedLineEnable: 0,
                };
                let hr = create_rs(self.device, &rd, &mut self.rs_states[cull][msaa]);
                if hr < 0 || self.rs_states[cull][msaa].is_null() {
                    return Err(format!("CreateRasterizerState failed: 0x{:08x}", hr as u32));
                }
            }
        }

        // Depth-stencil states: 0=disabled, 1=write1, 2=test1
        // STENCIL_OP: KEEP=1, REPLACE=3
        // COMPARISON: EQUAL=3, ALWAYS=8
        let create_ds: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_DEPTH_STENCIL_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 21));
        for st in 0..3usize {
            let (st_enable, write_mask, op) = match st {
                0 => (
                    0,
                    0xff,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 1,
                        StencilFunc: 8,
                    },
                ),
                1 => (
                    1,
                    0xff,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 3, // REPLACE
                        StencilFunc: 8,   // ALWAYS
                    },
                ),
                _ => (
                    1,
                    0x00,
                    D3D11_DEPTH_STENCILOP_DESC {
                        StencilFailOp: 1,
                        StencilDepthFailOp: 1,
                        StencilPassOp: 1, // KEEP
                        StencilFunc: 3,   // EQUAL
                    },
                ),
            };
            let dsd = D3D11_DEPTH_STENCIL_DESC {
                DepthEnable: 0,
                DepthWriteMask: 0,
                DepthFunc: 8,
                StencilEnable: st_enable,
                StencilReadMask: 0xff,
                StencilWriteMask: write_mask,
                FrontFace: op,
                BackFace: op,
            };
            let hr = create_ds(self.device, &dsd, &mut self.ds_states[st]);
            if hr < 0 || self.ds_states[st].is_null() {
                return Err(format!("CreateDepthStencilState({st}) failed: 0x{:08x}", hr as u32));
            }
        }

        // 6 Sampler states (matching d3d12.rs)
        let create_samp: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_SAMPLER_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 23));
        let sampler_cfgs: [(u32, f32, u32); 6] = [
            (0x00, 0.0, 1),          // MIN_MAG_MIP_POINT, max_lod 0
            (0x14, 0.0, 1),          // MIN_MAG_LINEAR_MIP_POINT, max_lod 0
            (0x15, 3.402823e38, 1),  // MIN_MAG_MIP_LINEAR
            (0x55, 3.402823e38, 4),  // ANISOTROPIC 4x
            (0x55, 3.402823e38, 8),  // ANISOTROPIC 8x
            (0x55, 3.402823e38, 16), // ANISOTROPIC 16x
        ];
        for (i, &(filter, max_lod, aniso)) in sampler_cfgs.iter().enumerate() {
            let sd = D3D11_SAMPLER_DESC {
                Filter: filter,
                AddressU: 3, // CLAMP
                AddressV: 3,
                AddressW: 3,
                MipLODBias: 0.0,
                MaxAnisotropy: aniso,
                ComparisonFunc: 1, // NEVER
                BorderColor: [0.0; 4],
                MinLOD: 0.0,
                MaxLOD: max_lod,
            };
            let hr = create_samp(self.device, &sd, &mut self.samplers[i]);
            if hr < 0 || self.samplers[i].is_null() {
                return Err(format!("CreateSamplerState({i}) failed: 0x{:08x}", hr as u32));
            }
        }

        // Dynamic constant buffer (256 bytes, multiple of 16)
        self.cb0 = self
            .create_buffer(
                CB_BYTE_WIDTH,
                D3D11_USAGE_DYNAMIC,
                D3D11_BIND_CONSTANT_BUFFER,
                D3D11_CPU_ACCESS_WRITE,
                None,
            )
            .ok_or_else(|| "CreateBuffer(cb0) failed".to_string())?;

        // Static fullscreen triangle VB for scissored sub-rect RTV clears
        let clear_verts: [f32; 6] = [0.0, 0.0, 2.0, 0.0, 0.0, 2.0];
        let clear_verts_bytes = f32_slice_as_bytes(&clear_verts)
            .ok_or_else(|| "clear_verts byte size overflow".to_string())?;
        self.clear_tri_vb = self
            .create_buffer(
                clear_verts_bytes.len() as u32,
                D3D11_USAGE_IMMUTABLE,
                D3D11_BIND_VERTEX_BUFFER,
                0,
                Some(clear_verts_bytes),
            )
            .ok_or_else(|| "CreateBuffer(clear_tri_vb) failed".to_string())?;

        // Dummy 1x1 transparent BGRA8 texture & SRV
        let zero_px = [0u8; 4];
        let init = D3D11_SUBRESOURCE_DATA {
            pSysMem: zero_px.as_ptr() as *const c_void,
            SysMemPitch: 4,
            SysMemSlicePitch: 0,
        };
        let dummy_desc = D3D11_TEXTURE2D_DESC {
            Width: 1,
            Height: 1,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_IMMUTABLE,
            BindFlags: D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        self.dummy_tex = self
            .create_tex2d(&dummy_desc, Some(&init))
            .ok_or_else(|| "CreateTexture2D(dummy) failed".to_string())?;
        self.dummy_srv = self
            .create_srv_2d(self.dummy_tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1)
            .ok_or_else(|| "CreateShaderResourceView(dummy) failed".to_string())?;

        Ok(())
    }

    pub(super) unsafe fn query_adapter_name(device: *mut c_void) -> CString {
        let qi: unsafe extern "system" fn(*mut c_void, *const GUID, *mut *mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(device, 0));
        let mut dxgi_dev: *mut c_void = ptr::null_mut();
        if qi(device, &IID_IDXGIDEVICE, &mut dxgi_dev) >= 0 && !dxgi_dev.is_null() {
            // IDXGIDevice::GetAdapter is vtable slot 7.
            let get_adapter: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> HRESULT =
                std::mem::transmute(vtable_slot(dxgi_dev, 7));
            let mut adapter: *mut c_void = ptr::null_mut();
            if get_adapter(dxgi_dev, &mut adapter) >= 0 && !adapter.is_null() {
                // IDXGIAdapter::GetDesc is vtable slot 8.
                let get_desc: unsafe extern "system" fn(
                    *mut c_void,
                    *mut DXGI_ADAPTER_DESC,
                ) -> HRESULT = std::mem::transmute(vtable_slot(adapter, 8));
                let mut desc: DXGI_ADAPTER_DESC = std::mem::zeroed();
                if get_desc(adapter, &mut desc) >= 0 {
                    let len = desc
                        .Description
                        .iter()
                        .position(|&c| c == 0)
                        .unwrap_or(desc.Description.len());
                    let name = String::from_utf16_lossy(&desc.Description[..len])
                        .trim()
                        .replace('\0', "");
                    com_release(adapter);
                    com_release(dxgi_dev);
                    if !name.is_empty() {
                        return CString::new(name).unwrap();
                    }
                    return CString::new("Direct3D 11 GPU").unwrap();
                }
                com_release(adapter);
            }
            com_release(dxgi_dev);
        }
        CString::new("Direct3D 11 GPU").unwrap()
    }

    #[inline]
    pub(super) unsafe fn device_removed_reason(&self) -> HRESULT {
        let f: unsafe extern "system" fn(*mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.device, 39));
        f(self.device)
    }

    #[inline]
    pub(super) unsafe fn is_device_removed(&self) -> bool {
        self.device_removed_reason() != 0
    }

    pub(super) unsafe fn create_buffer(
        &self,
        byte_width: u32,
        usage: u32,
        bind_flags: u32,
        cpu_access: u32,
        init_bytes: Option<&[u8]>,
    ) -> Option<*mut c_void> {
        let actual_width = match init_bytes {
            Some(bytes) => {
                let len = u32::try_from(bytes.len()).ok()?;
                if len == 0 || len > MAX_BUFFER_BYTES {
                    return None;
                }
                len
            }
            None => {
                let w = byte_width.max(16);
                if w > MAX_BUFFER_BYTES {
                    return None;
                }
                w
            }
        };
        let desc = D3D11_BUFFER_DESC {
            ByteWidth: actual_width,
            Usage: usage,
            BindFlags: bind_flags,
            CPUAccessFlags: cpu_access,
            MiscFlags: 0,
            StructureByteStride: 0,
        };
        let init_data = init_bytes.map(|bytes| D3D11_SUBRESOURCE_DATA {
            pSysMem: bytes.as_ptr() as *const c_void,
            SysMemPitch: 0,
            SysMemSlicePitch: 0,
        });
        let create_buf: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_BUFFER_DESC,
            *const D3D11_SUBRESOURCE_DATA,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 3));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_buf(
            self.device,
            &desc,
            init_data.as_ref().map_or(ptr::null(), |d| d as *const _),
            &mut out,
        );
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    pub(super) unsafe fn create_tex2d(
        &self,
        desc: &D3D11_TEXTURE2D_DESC,
        init_data: Option<*const D3D11_SUBRESOURCE_DATA>,
    ) -> Option<*mut c_void> {
        let create_t: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_TEXTURE2D_DESC,
            *const D3D11_SUBRESOURCE_DATA,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 5));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_t(
            self.device,
            desc,
            init_data.unwrap_or(ptr::null()),
            &mut out,
        );
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    pub(super) unsafe fn create_srv_2d(
        &self,
        res: *mut c_void,
        format: u32,
        mip_levels: u32,
    ) -> Option<*mut c_void> {
        let desc = D3D11_SHADER_RESOURCE_VIEW_DESC {
            Format: format,
            ViewDimension: D3D11_SRV_DIMENSION_TEXTURE2D,
            u: [0, mip_levels.max(1), 0, 0],
        };
        let create_srv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const D3D11_SHADER_RESOURCE_VIEW_DESC,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 7));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_srv(self.device, res, &desc, &mut out);
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    pub(super) unsafe fn create_rtv(&self, res: *mut c_void) -> Option<*mut c_void> {
        let create_rtv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 9));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_rtv(self.device, res, ptr::null(), &mut out);
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    pub(super) unsafe fn create_dsv(&self, res: *mut c_void) -> Option<*mut c_void> {
        let create_dsv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 10));
        let mut out: *mut c_void = ptr::null_mut();
        let hr = create_dsv(self.device, res, ptr::null(), &mut out);
        if hr >= 0 && !out.is_null() {
            Some(out)
        } else {
            None
        }
    }

    pub(super) unsafe fn supports_msaa(&self, format: u32, samples: u32) -> bool {
        let check_ms: unsafe extern "system" fn(*mut c_void, u32, u32, *mut u32) -> HRESULT =
            std::mem::transmute(vtable_slot(self.device, 30));
        let mut levels: u32 = 0;
        check_ms(self.device, format, samples, &mut levels) >= 0 && levels > 0
    }

    pub(super) unsafe fn update_cb<T: Copy>(&self, val: &T) -> bool {
        let map_fn: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            u32,
            u32,
            u32,
            *mut D3D11_MAPPED_SUBRESOURCE,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.context, 14));
        let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
            std::mem::transmute(vtable_slot(self.context, 15));
        let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
        if map_fn(
            self.context,
            self.cb0,
            0,
            D3D11_MAP_WRITE_DISCARD,
            0,
            &mut mapped,
        ) < 0
            || mapped.pData.is_null()
        {
            return false;
        }
        ptr::copy_nonoverlapping(
            val as *const T as *const u8,
            mapped.pData as *mut u8,
            std::mem::size_of::<T>(),
        );
        unmap_fn(self.context, self.cb0, 0);
        true
    }

    pub(super) unsafe fn upload_dynamic_buf(
        device: *mut c_void,
        context: *mut c_void,
        db: &mut DynamicBuf,
        bytes: &[u8],
    ) -> Option<(*mut c_void, u32)> {
        let len = u32::try_from(bytes.len()).ok()?;
        if len == 0 || len > MAX_BUFFER_BYTES {
            return None;
        }
        let aligned_used = db.used.checked_add(15).map(|v| v & !15);
        let needs_grow = db.buf.is_null() || len > db.cap;
        if needs_grow {
            let new_cap = len.checked_next_power_of_two()?.max(256 * 1024);
            if new_cap > MAX_BUFFER_BYTES {
                return None;
            }
            let desc = D3D11_BUFFER_DESC {
                ByteWidth: new_cap,
                Usage: D3D11_USAGE_DYNAMIC,
                BindFlags: db.bind_flags,
                CPUAccessFlags: D3D11_CPU_ACCESS_WRITE,
                MiscFlags: 0,
                StructureByteStride: 0,
            };
            let create_buf: unsafe extern "system" fn(
                *mut c_void,
                *const D3D11_BUFFER_DESC,
                *const D3D11_SUBRESOURCE_DATA,
                *mut *mut c_void,
            ) -> HRESULT = std::mem::transmute(vtable_slot(device, 3));
            let mut buf: *mut c_void = ptr::null_mut();
            if create_buf(device, &desc, ptr::null(), &mut buf) < 0 || buf.is_null() {
                return None;
            }
            db.release();
            db.buf = buf;
            db.cap = new_cap;
            db.used = 0;
        }

        let (offset, map_type) = if !needs_grow && db.used > 0 {
            match aligned_used.and_then(|au| au.checked_add(len).map(|end| (au, end))) {
                Some((au, end)) if end <= db.cap => (au, D3D11_MAP_WRITE_NO_OVERWRITE),
                _ => (0, D3D11_MAP_WRITE_DISCARD),
            }
        } else {
            (0, D3D11_MAP_WRITE_DISCARD)
        };

        let new_used = offset.checked_add(len)?;
        if new_used > db.cap {
            return None;
        }

        let map_fn: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            u32,
            u32,
            u32,
            *mut D3D11_MAPPED_SUBRESOURCE,
        ) -> HRESULT = std::mem::transmute(vtable_slot(context, 14));
        let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 15));
        let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
        if map_fn(context, db.buf, 0, map_type, 0, &mut mapped) < 0 || mapped.pData.is_null() {
            return None;
        }
        ptr::copy_nonoverlapping(
            bytes.as_ptr(),
            (mapped.pData as *mut u8).add(offset as usize),
            bytes.len(),
        );
        unmap_fn(context, db.buf, 0);
        db.used = new_used;
        Some((db.buf, offset))
    }

    pub(super) unsafe fn sync_mesh_buffer(
        device: *mut c_void,
        context: *mut c_void,
        buf: &mut *mut c_void,
        cap: &mut u32,
        bind_flags: u32,
        bytes: &[u8],
    ) -> bool {
        let Ok(len) = u32::try_from(bytes.len()) else { return false };
        if len == 0 {
            return true;
        }
        if len > MAX_BUFFER_BYTES {
            return false;
        }
        if !(*buf).is_null() && *cap >= len {
            let map_fn: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                u32,
                u32,
                *mut D3D11_MAPPED_SUBRESOURCE,
            ) -> HRESULT = std::mem::transmute(vtable_slot(context, 14));
            let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
                std::mem::transmute(vtable_slot(context, 15));
            let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
            if map_fn(
                context,
                *buf,
                0,
                D3D11_MAP_WRITE_DISCARD,
                0,
                &mut mapped,
            ) >= 0
                && !mapped.pData.is_null()
            {
                ptr::copy_nonoverlapping(bytes.as_ptr(), mapped.pData as *mut u8, bytes.len());
                unmap_fn(context, *buf, 0);
                return true;
            }
            return false;
        }

        let Some(new_cap) = len.checked_next_power_of_two().map(|c| c.max(256)) else {
            return false;
        };
        if new_cap > MAX_BUFFER_BYTES {
            return false;
        }
        let desc = D3D11_BUFFER_DESC {
            ByteWidth: new_cap,
            Usage: D3D11_USAGE_DYNAMIC,
            BindFlags: bind_flags,
            CPUAccessFlags: D3D11_CPU_ACCESS_WRITE,
            MiscFlags: 0,
            StructureByteStride: 0,
        };
        let create_buf: unsafe extern "system" fn(
            *mut c_void,
            *const D3D11_BUFFER_DESC,
            *const D3D11_SUBRESOURCE_DATA,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 3));
        let mut new_buf: *mut c_void = ptr::null_mut();
        if create_buf(device, &desc, ptr::null(), &mut new_buf) < 0 || new_buf.is_null() {
            return false;
        }
        let map_fn: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            u32,
            u32,
            u32,
            *mut D3D11_MAPPED_SUBRESOURCE,
        ) -> HRESULT = std::mem::transmute(vtable_slot(context, 14));
        let unmap_fn: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 15));
        let mut mapped: D3D11_MAPPED_SUBRESOURCE = std::mem::zeroed();
        if map_fn(
            context,
            new_buf,
            0,
            D3D11_MAP_WRITE_DISCARD,
            0,
            &mut mapped,
        ) < 0
            || mapped.pData.is_null()
        {
            com_release(new_buf);
            return false;
        }
        ptr::copy_nonoverlapping(bytes.as_ptr(), mapped.pData as *mut u8, bytes.len());
        unmap_fn(context, new_buf, 0);
        com_release(*buf);
        *buf = new_buf;
        *cap = new_cap;
        true
    }

    #[inline]
    pub(super) fn sampler_for(&self, tex: &D3d11TextureEntry, nearest_mag: bool) -> *mut c_void {
        let idx: usize = if nearest_mag || tex.filtering == FILTER_NEAREST {
            0
        } else if !tex.mipmapped || tex.filtering < FILTER_TRILINEAR {
            1
        } else if tex.filtering >= FILTER_ANISO_16X {
            5
        } else if tex.filtering >= FILTER_ANISO_8X {
            4
        } else if tex.filtering >= FILTER_ANISO_4X {
            3
        } else {
            2
        };
        self.samplers[idx]
    }

    pub(super) unsafe fn make_offscreen(&self, w: u32, h: u32, with_stencil: bool) -> Option<D3d11Offscreen> {
        let nw = w.max(64);
        let nh = h.max(64);
        if nw > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION || nh > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION {
            return None;
        }
        let color_desc = D3D11_TEXTURE2D_DESC {
            Width: nw,
            Height: nh,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let color_tex = self.create_tex2d(&color_desc, None)?;
        let Some(rtv) = self.create_rtv(color_tex) else {
            com_release(color_tex);
            return None;
        };
        let Some(srv) = self.create_srv_2d(color_tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1) else {
            com_release(rtv);
            com_release(color_tex);
            return None;
        };
        let (ds_tex, dsv) = if with_stencil {
            let ds_desc = D3D11_TEXTURE2D_DESC {
                Width: nw,
                Height: nh,
                MipLevels: 1,
                ArraySize: 1,
                Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
                SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: D3D11_BIND_DEPTH_STENCIL,
                CPUAccessFlags: 0,
                MiscFlags: 0,
            };
            let Some(dt) = self.create_tex2d(&ds_desc, None) else {
                com_release(srv);
                com_release(rtv);
                com_release(color_tex);
                return None;
            };
            let Some(dv) = self.create_dsv(dt) else {
                com_release(dt);
                com_release(srv);
                com_release(rtv);
                com_release(color_tex);
                return None;
            };
            (dt, dv)
        } else {
            (ptr::null_mut(), ptr::null_mut())
        };
        Some(D3d11Offscreen {
            color_tex,
            rtv,
            srv,
            ds_tex,
            dsv,
            width: nw,
            height: nh,
        })
    }

    pub(super) unsafe fn ensure_offscreen(
        &self,
        slot: &mut Option<D3d11Offscreen>,
        w: u32,
        h: u32,
        with_stencil: bool,
    ) -> bool {
        if let Some(existing) = slot.as_ref() {
            if existing.width >= w && existing.height >= h {
                return true;
            }
            let nw = w.max(existing.width).max(64);
            let nh = h.max(existing.height).max(64);
            let Some(rebuilt) = self.make_offscreen(nw, nh, with_stencil) else {
                return false;
            };
            *slot = Some(rebuilt);
            return true;
        }
        let Some(created) = self.make_offscreen(w.max(64), h.max(64), with_stencil) else {
            return false;
        };
        *slot = Some(created);
        true
    }

    pub(super) unsafe fn ensure_snapshot(&mut self, w: u32, h: u32) -> bool {
        if !self.snapshot_tex.is_null() && self.snapshot_w >= w && self.snapshot_h >= h {
            return true;
        }
        let nw = w.max(self.snapshot_w).max(64);
        let nh = h.max(self.snapshot_h).max(64);
        if nw > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION || nh > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION {
            return false;
        }
        let desc = D3D11_TEXTURE2D_DESC {
            Width: nw,
            Height: nh,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags: 0,
            MiscFlags: 0,
        };
        let Some(tex) = self.create_tex2d(&desc, None) else { return false };
        let Some(srv) = self.create_srv_2d(tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1) else {
            com_release(tex);
            return false;
        };
        com_release(self.snapshot_srv);
        com_release(self.snapshot_tex);
        self.snapshot_tex = tex;
        self.snapshot_srv = srv;
        self.snapshot_w = nw;
        self.snapshot_h = nh;
        true
    }
}
