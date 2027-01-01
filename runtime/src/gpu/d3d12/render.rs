//! Direct3D 12 command list recording, barrier transitions, frame execution, and pixel readback.
//!
//! Implements `GpuBackend` for `D3d12Backend` over the resource and pipeline state helpers.

use super::*;
use crate::gpu::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_D3D12,
};
use std::ffi::CStr;

impl D3d12Backend {
    pub(super) unsafe fn acquire_allocator(&mut self) -> Option<(usize, *mut c_void)> {
        let done = self.fence_completed();
        for (i, &(fv, alloc)) in self.allocators.iter().enumerate() {
            if fv <= done {
                let reset_f: unsafe extern "system" fn(*mut c_void) -> HRESULT =
                    std::mem::transmute(vtable_slot(alloc, 8));
                if reset_f(alloc) == 0 {
                    return Some((i, alloc));
                }
            }
        }
        let create_alloc: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *const GUID,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.device, 9));
        let mut alloc: *mut c_void = ptr::null_mut();
        if create_alloc(
            self.device,
            D3D12_COMMAND_LIST_TYPE_DIRECT,
            &IID_ID3D12_COMMAND_ALLOCATOR,
            &mut alloc,
        ) < 0
            || alloc.is_null()
        {
            return None;
        }
        let idx = self.allocators.len();
        self.allocators.push((0, alloc));
        Some((idx, alloc))
    }

    pub(super) unsafe fn begin_cmd_list(&mut self) -> Option<usize> {
        if self.is_device_removed() {
            return None;
        }
        let (idx, alloc) = self.acquire_allocator()?;
        let reset_cl: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(self.cmd_list, 10));
        if reset_cl(self.cmd_list, alloc, ptr::null_mut()) < 0 {
            return None;
        }
        self.recording_cmd_list = true;
        self.current_cmd_srv_used = 0;
        Some(idx)
    }

    pub(super) unsafe fn submit_cmd_list(&mut self, alloc_idx: usize) -> u64 {
        self.recording_cmd_list = false;
        let close_cl: unsafe extern "system" fn(*mut c_void) -> HRESULT =
            std::mem::transmute(vtable_slot(self.cmd_list, 9));
        let _ = close_cl(self.cmd_list);
        let exec_f: unsafe extern "system" fn(*mut c_void, u32, *const *mut c_void) =
            std::mem::transmute(vtable_slot(self.queue, 10));
        let lists = [self.cmd_list];
        exec_f(self.queue, 1, lists.as_ptr());
        let fv = self.signal_queue();
        self.allocators[alloc_idx].0 = fv;
        if self.current_cmd_srv_used > 0 {
            self.ring_in_flight.push_back((fv, self.current_cmd_srv_used));
            self.ring_in_flight_slots += self.current_cmd_srv_used;
            self.current_cmd_srv_used = 0;
        }
        for p in &mut self.upload_pages {
            if p.used > 0 && p.fence_val == 0 {
                p.fence_val = fv;
            }
        }
        self.active_upload = None;
        fv
    }


    #[inline]
    pub(super) unsafe fn emit_barrier(&self, res: *mut c_void, before: u32, after: u32) {
        if before == after || res.is_null() {
            return;
        }
        let b = D3D12_RESOURCE_BARRIER {
            Type: 0,
            Flags: 0,
            Transition: D3D12_RESOURCE_TRANSITION_BARRIER {
                pResource: res,
                Subresource: 0xffffffff,
                StateBefore: before,
                StateAfter: after,
            },
        };
        let rb: unsafe extern "system" fn(*mut c_void, u32, *const D3D12_RESOURCE_BARRIER) =
            std::mem::transmute(vtable_slot(self.cmd_list, 26));
        rb(self.cmd_list, 1, &b);
    }

}

impl GpuBackend for D3d12Backend {
    type Target = D3d12Target;

    fn backend_kind(&self) -> i32 {
        BACKEND_D3D12
    }

    fn adapter_name_cstr(&self) -> &CStr {
        &self.adapter_name
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        let first = mips.first()?;
        let mip_levels = u16::try_from(mips.len()).ok()?;
        let mut total_staging = 0usize;
        let mut mip_layouts = Vec::with_capacity(mips.len());
        for mip in mips {
            if mip.width == 0 || mip.height == 0 {
                return None;
            }
            let row_bytes = (mip.width as usize).checked_mul(4)?;
            let row_pitch = row_bytes.checked_add(255)? & !255;
            let _ = u32::try_from(row_pitch).ok()?;
            let mip_upload = row_pitch.checked_mul(mip.height as usize)?;
            let rel_off = total_staging.checked_add(511)? & !511;
            total_staging = rel_off.checked_add(mip_upload)?;
            mip_layouts.push((row_bytes, row_pitch, mip_upload, rel_off));
        }
        unsafe {
            self.reclaim_completed();
            let tex = self.create_committed_tex2d(
                first.width,
                first.height,
                mip_levels,
                1,
                DXGI_FORMAT_B8G8R8A8_UNORM,
                D3D12_RESOURCE_FLAG_NONE,
                D3D12_RESOURCE_STATE_COPY_DEST,
                None,
            )?;

            let Some(alloc_idx) = self.begin_cmd_list() else {
                com_release(tex);
                return None;
            };
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));

            let Some((up_res, base_ptr, _, base_off)) = self.alloc_upload_raw(total_staging, 512)
            else {
                let _ = self.submit_cmd_list(alloc_idx);
                com_release(tex);
                return None;
            };
            if base_off.checked_add(total_staging).is_none() {
                let _ = self.submit_cmd_list(alloc_idx);
                com_release(tex);
                return None;
            }

            for (level, (mip, &(row_bytes, row_pitch, mip_upload, rel_off))) in
                mips.iter().zip(&mip_layouts).enumerate()
            {
                let up_ptr = base_ptr.add(rel_off);
                let up_off = base_off.checked_add(rel_off).expect("validated staging offset");

                if row_pitch == row_bytes && mip.bgra_premul.len() >= mip_upload {
                    ptr::copy_nonoverlapping(mip.bgra_premul.as_ptr(), up_ptr, mip_upload);
                } else {
                    for r in 0..mip.height as usize {
                        let dst_row = up_ptr.add(r * row_pitch);
                        if mip.bgra_premul.len() >= (r + 1) * row_bytes {
                            ptr::copy_nonoverlapping(
                                mip.bgra_premul.as_ptr().add(r * row_bytes),
                                dst_row,
                                row_bytes,
                            );
                        } else {
                            ptr::write_bytes(dst_row, 0, row_bytes);
                        }
                    }
                }
                let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                    pResource: tex,
                    Type: 0,
                    u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                        SubresourceIndex: level as u32,
                    },
                };
                let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                    pResource: up_res,
                    Type: 1,
                    u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                        PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
                            Offset: up_off as u64,
                            Footprint: D3D12_SUBRESOURCE_FOOTPRINT {
                                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                                Width: mip.width,
                                Height: mip.height,
                                Depth: 1,
                                RowPitch: row_pitch as u32,
                            },
                        },
                    },
                };
                copy_tex(self.cmd_list, &dst_loc, 0, 0, 0, &src_loc, ptr::null());
            }

            self.emit_barrier(
                tex,
                D3D12_RESOURCE_STATE_COPY_DEST,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            );
            let _ = self.submit_cmd_list(alloc_idx);

            let srv_slot = self.alloc_cpu_srv(tex, DXGI_FORMAT_B8G8R8A8_UNORM, mips.len() as u32);
            let id = self.next_tex_id;
            self.next_tex_id = self.next_tex_id.checked_add(1)?;
            self.textures.insert(
                id,
                D3dTextureEntry {
                    resource: tex,
                    srv_slot,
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
        let Some(entry) = self.textures.get(&tex_id) else { return false };
        if w == 0 || h == 0 || x + w > entry.width || y + h > entry.height {
            return false;
        }
        let row_bytes = (w as usize) * 4;
        if bgra_premul.len() < row_bytes * (h as usize) {
            return false;
        }
        let tex_res = entry.resource;
        unsafe {
            self.reclaim_completed();
            let row_pitch = (row_bytes + 255) & !255;
            let total_upload = row_pitch * (h as usize);
            let Some((up_res, up_ptr, _, up_off)) = self.alloc_upload_raw(total_upload, 512) else {
                return false;
            };
            for r in 0..h as usize {
                ptr::copy_nonoverlapping(
                    bgra_premul.as_ptr().add(r * row_bytes),
                    up_ptr.add(r * row_pitch),
                    row_bytes,
                );
            }
            let Some(alloc_idx) = self.begin_cmd_list() else { return false };
            self.emit_barrier(
                tex_res,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                D3D12_RESOURCE_STATE_COPY_DEST,
            );
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));
            let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                pResource: tex_res,
                Type: 0,
                u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                    SubresourceIndex: 0,
                },
            };
            let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                pResource: up_res,
                Type: 1,
                u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                    PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
                        Offset: up_off as u64,
                        Footprint: D3D12_SUBRESOURCE_FOOTPRINT {
                            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                            Width: w,
                            Height: h,
                            Depth: 1,
                            RowPitch: row_pitch as u32,
                        },
                    },
                },
            };
            copy_tex(self.cmd_list, &dst_loc, x, y, 0, &src_loc, ptr::null());
            self.emit_barrier(
                tex_res,
                D3D12_RESOURCE_STATE_COPY_DEST,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            );
            let _ = self.submit_cmd_list(alloc_idx);
        }
        true
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(entry) = self.textures.get_mut(&tex_id) else { return false };
        entry.filtering = filtering;
        true
    }

    fn free_texture(&mut self, tex_id: u32) {
        if let Some(entry) = self.textures.remove(&tex_id) {
            let fv = self.pending_retire_fence();
            self.retire_cpu_srv_at(entry.srv_slot, fv);
            unsafe { self.retire_resource_at(entry.resource, fv) };
        }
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
        unsafe {
            if self.is_device_removed() {
                return false;
            }
            self.reclaim_completed();
            let done = self.fence_completed();
            let existing_idle = self
                .meshes
                .get(&mesh_id)
                .is_some_and(|m| m.last_draw_fence <= done);

            let mut new_pos: Option<(MeshAlloc, u32)> = None;
            let mut pos_in_place: Option<u32> = None;
            if let Some(p) = positions {
                let bytes = std::slice::from_raw_parts(p.as_ptr() as *const u8, p.len() * 4);
                let wrote_existing = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.pos.try_write_in_place(bytes));
                if wrote_existing {
                    pos_in_place = Some(bytes.len() as u32);
                } else {
                    let Some(alloc) = self.alloc_mesh_slice(bytes.len()) else {
                        return false;
                    };
                    let _ = alloc.try_write_in_place(bytes);
                    new_pos = Some((alloc, bytes.len() as u32));
                }
            }

            let mut new_uv: Option<(MeshAlloc, u32)> = None;
            let mut uv_in_place: Option<u32> = None;
            if let Some(u) = uvs {
                let bytes = std::slice::from_raw_parts(u.as_ptr() as *const u8, u.len() * 4);
                let wrote_existing = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.uv.try_write_in_place(bytes));
                if wrote_existing {
                    uv_in_place = Some(bytes.len() as u32);
                } else {
                    let Some(alloc) = self.alloc_mesh_slice(bytes.len()) else {
                        if let Some((a, _)) = new_pos {
                            self.retire_mesh_alloc(a, 0);
                        }
                        return false;
                    };
                    let _ = alloc.try_write_in_place(bytes);
                    new_uv = Some((alloc, bytes.len() as u32));
                }
            }

            let mut new_idx: Option<(MeshAlloc, u32, u32)> = None;
            let mut idx_in_place: Option<(u32, u32)> = None;
            if let Some(idx) = indices {
                let bytes = std::slice::from_raw_parts(idx.as_ptr() as *const u8, idx.len() * 4);
                let wrote_existing = existing_idle
                    && self
                        .meshes
                        .get(&mesh_id)
                        .is_some_and(|m| m.idx.try_write_in_place(bytes));
                if wrote_existing {
                    idx_in_place = Some((bytes.len() as u32, idx.len() as u32));
                } else {
                    let Some(alloc) = self.alloc_mesh_slice(bytes.len()) else {
                        if let Some((a, _)) = new_pos {
                            self.retire_mesh_alloc(a, 0);
                        }
                        if let Some((a, _)) = new_uv {
                            self.retire_mesh_alloc(a, 0);
                        }
                        return false;
                    };
                    let _ = alloc.try_write_in_place(bytes);
                    new_idx = Some((alloc, bytes.len() as u32, idx.len() as u32));
                }
            }

            let mut to_retire: Vec<(MeshAlloc, u64)> = Vec::new();
            let entry = self.meshes.entry(mesh_id).or_default();
            let last_fv = entry.last_draw_fence;
            if let Some(nb) = pos_in_place {
                entry.pos_bytes = nb;
            } else if let Some((alloc, nb)) = new_pos {
                if entry.pos.is_some() {
                    to_retire.push((entry.pos, last_fv));
                }
                entry.pos = alloc;
                entry.pos_bytes = nb;
            }
            if let Some(nb) = uv_in_place {
                entry.uv_bytes = nb;
            } else if let Some((alloc, nb)) = new_uv {
                if entry.uv.is_some() {
                    to_retire.push((entry.uv, last_fv));
                }
                entry.uv = alloc;
                entry.uv_bytes = nb;
            }
            if let Some((nb, count)) = idx_in_place {
                entry.idx_bytes = nb;
                entry.idx_count = count;
            } else if let Some((alloc, nb, count)) = new_idx {
                if entry.idx.is_some() {
                    to_retire.push((entry.idx, last_fv));
                }
                entry.idx = alloc;
                entry.idx_bytes = nb;
                entry.idx_count = count;
            }
            for (old, fv) in to_retire {
                self.retire_mesh_alloc(old, fv);
            }
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        if let Some(m) = self.meshes.remove(&mesh_id) {
            self.retire_mesh_alloc(m.pos, m.last_draw_fence);
            self.retire_mesh_alloc(m.uv, m.last_draw_fence);
            self.retire_mesh_alloc(m.idx, m.last_draw_fence);
        }
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(D3d12Target {
            capacity_width: 0,
            capacity_height: 0,
            effective_samples: 1,
            effective_scale: 1,
            resolve_res: ptr::null_mut(),
            resolve_rtv_slot: None,
            external_state: D3D12_RESOURCE_STATE_COMMON,
            msaa_res: ptr::null_mut(),
            msaa_rtv_slot: None,
            ssaa_res: ptr::null_mut(),
            ssaa_rtv_slot: None,
            ssaa_srv_slot: None,
            ds_res: ptr::null_mut(),
            dsv_slot: None,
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
        if unsafe { self.is_device_removed() } {
            return None;
        }
        let w = width.max(1);
        let h = height.max(1);
        let cap_w = ((w.max(target.capacity_width) + 63) / 64) * 64;
        let cap_h = ((h.max(target.capacity_height) + 63) / 64) * 64;

        let eff_scale = if scale >= 2 && cap_w <= 8192 && cap_h <= 8192 { 2 } else { 1 };
        let eff_samples = unsafe {
            if eff_scale > 1 || samples <= 1 {
                1
            } else if samples >= 8
                && self.supports_msaa(DXGI_FORMAT_R8G8B8A8_UNORM, 8)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 8)
            {
                8
            } else if samples >= 4
                && self.supports_msaa(DXGI_FORMAT_R8G8B8A8_UNORM, 4)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 4)
            {
                4
            } else {
                1
            }
        };

        let needs_rebuild = target.resolve_res.is_null()
            || cap_w != target.capacity_width
            || cap_h != target.capacity_height
            || eff_samples != target.effective_samples
            || eff_scale != target.effective_scale;

        if needs_rebuild {
            unsafe {
                self.reclaim_completed();
                self.release_target_resources(target);
                let col_clear = D3D12_CLEAR_VALUE {
                    Format: DXGI_FORMAT_R8G8B8A8_UNORM,
                    Value: D3D12_CLEAR_VALUE_UNION { Color: [0.0; 4] },
                };
                let resolve_res = self.create_committed_tex2d(
                    cap_w,
                    cap_h,
                    1,
                    1,
                    DXGI_FORMAT_R8G8B8A8_UNORM,
                    D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET
                        | D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS,
                    D3D12_RESOURCE_STATE_COMMON,
                    Some(col_clear),
                )?;
                target.resolve_res = resolve_res;
                target.resolve_rtv_slot = Some(self.alloc_rtv(resolve_res));
                target.external_state = D3D12_RESOURCE_STATE_COMMON;

                let draw_w = cap_w * eff_scale;
                let draw_h = cap_h * eff_scale;
                if eff_samples > 1 {
                    let Some(msaa_res) = self.create_committed_tex2d(
                        draw_w,
                        draw_h,
                        1,
                        eff_samples,
                        DXGI_FORMAT_R8G8B8A8_UNORM,
                        D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET,
                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                        Some(col_clear),
                    ) else {
                        self.release_target_resources(target);
                        return None;
                    };
                    target.msaa_res = msaa_res;
                    target.msaa_rtv_slot = Some(self.alloc_rtv(msaa_res));
                } else if eff_scale > 1 {
                    let Some(ssaa_res) = self.create_committed_tex2d(
                        draw_w,
                        draw_h,
                        1,
                        1,
                        DXGI_FORMAT_R8G8B8A8_UNORM,
                        D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET,
                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                        Some(col_clear),
                    ) else {
                        self.release_target_resources(target);
                        return None;
                    };
                    target.ssaa_res = ssaa_res;
                    target.ssaa_rtv_slot = Some(self.alloc_rtv(ssaa_res));
                    target.ssaa_srv_slot =
                        Some(self.alloc_cpu_srv(ssaa_res, DXGI_FORMAT_R8G8B8A8_UNORM, 1));
                }

                let ds_clear = D3D12_CLEAR_VALUE {
                    Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
                    Value: D3D12_CLEAR_VALUE_UNION {
                        DepthStencil: D3D12_DEPTH_STENCIL_VALUE {
                            Depth: 1.0,
                            Stencil: 0,
                        },
                    },
                };
                let Some(ds_res) = self.create_committed_tex2d(
                    draw_w,
                    draw_h,
                    1,
                    eff_samples,
                    DXGI_FORMAT_D24_UNORM_S8_UINT,
                    D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL,
                    D3D12_RESOURCE_STATE_DEPTH_WRITE,
                    Some(ds_clear),
                ) else {
                    self.release_target_resources(target);
                    return None;
                };
                target.ds_res = ds_res;
                target.dsv_slot = Some(self.alloc_dsv(ds_res));
                target.capacity_width = cap_w;
                target.capacity_height = cap_h;
                target.effective_samples = eff_samples;
                target.effective_scale = eff_scale;
            }
        }

        Some(TargetInfo {
            native_texture: target.resolve_res as u64,
            capacity_width: target.capacity_width,
            capacity_height: target.capacity_height,
            native_format: DXGI_FORMAT_R8G8B8A8_UNORM as i32,
            effective_samples: target.effective_samples,
            effective_scale: target.effective_scale,
        })
    }

    fn notify_target_state(&mut self, target: &mut Self::Target, native_state: u32) {
        target.external_state = native_state;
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
        if target.resolve_res.is_null()
            || w == 0
            || h == 0
            || width > target.capacity_width
            || height > target.capacity_height
            || out_rgba_premul.len() < w * h * 4
        {
            return false;
        }
        unsafe {
            if self.is_device_removed() {
                return false;
            }
            let ext_state = target.external_state;
            let row_bytes = w * 4;
            let row_pitch = (row_bytes + 255) & !255;
            let total = row_pitch * h;
            let Some(rb_buf) = self.create_committed_buffer(total as u64, D3D12_HEAP_TYPE_READBACK)
            else {
                return false;
            };
            let Some(alloc_idx) = self.begin_cmd_list() else {
                com_release(rb_buf);
                return false;
            };
            self.emit_barrier(
                target.resolve_res,
                ext_state,
                D3D12_RESOURCE_STATE_COPY_SOURCE,
            );
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));
            let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                pResource: rb_buf,
                Type: 1,
                u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                    PlacedFootprint: D3D12_PLACED_SUBRESOURCE_FOOTPRINT {
                        Offset: 0,
                        Footprint: D3D12_SUBRESOURCE_FOOTPRINT {
                            Format: DXGI_FORMAT_R8G8B8A8_UNORM,
                            Width: width,
                            Height: height,
                            Depth: 1,
                            RowPitch: row_pitch as u32,
                        },
                    },
                },
            };
            let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                pResource: target.resolve_res,
                Type: 0,
                u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                    SubresourceIndex: 0,
                },
            };
            let src_box = D3D12_BOX {
                left: 0,
                top: 0,
                front: 0,
                right: width,
                bottom: height,
                back: 1,
            };
            copy_tex(self.cmd_list, &dst_loc, 0, 0, 0, &src_loc, &src_box);
            self.emit_barrier(
                target.resolve_res,
                D3D12_RESOURCE_STATE_COPY_SOURCE,
                ext_state,
            );
            let fv = self.submit_cmd_list(alloc_idx);
            self.wait_fence(fv);
            let ok = if !self.is_device_removed() {
                if let Some(ptr_rb) = res_map(rb_buf) {
                    for r in 0..h {
                        ptr::copy_nonoverlapping(
                            ptr_rb.add(r * row_pitch),
                            out_rgba_premul.as_mut_ptr().add(r * row_bytes),
                            row_bytes,
                        );
                    }
                    res_unmap(rb_buf);
                    true
                } else {
                    false
                }
            } else {
                false
            };
            com_release(rb_buf);
            ok
        }
    }

    fn destroy_target(&mut self, mut target: Self::Target) {
        unsafe { self.release_target_resources(&mut target) };
    }

    fn execute_frame(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        scratch: &FrameScratch,
        ops: &[LowOp],
    ) -> bool {
        if target.resolve_res.is_null() {
            return false;
        }
        let scale = target.effective_scale.max(1);
        let draw_w = width.max(1) * scale;
        let draw_h = height.max(1) * scale;

        unsafe {
            if self.is_device_removed() {
                return false;
            }
            self.reclaim_completed();
            while self.frame_fences.len() >= MAX_FRAMES_IN_FLIGHT {
                if let Some(oldest) = self.frame_fences.pop_front() {
                    self.wait_fence(oldest);
                } else {
                    break;
                }
                if self.is_device_removed() {
                    return false;
                }
            }
            self.reclaim_completed();
            let upcoming_fence = self.next_fence_val;
            let Some(alloc_idx) = self.begin_cmd_list() else { return false };

            // Function pointers on `ID3D12GraphicsCommandList`
            let set_heaps: unsafe extern "system" fn(*mut c_void, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(self.cmd_list, 28));
            let set_root_sig: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(self.cmd_list, 30));
            let set_root_cbv: unsafe extern "system" fn(*mut c_void, u32, u64) =
                std::mem::transmute(vtable_slot(self.cmd_list, 38));
            let set_root_table: unsafe extern "system" fn(
                *mut c_void,
                u32,
                D3D12_GPU_DESCRIPTOR_HANDLE,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 32));
            let set_pso: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(self.cmd_list, 25));
            let set_topo: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 20));
            let set_vp: unsafe extern "system" fn(*mut c_void, u32, *const D3D12_VIEWPORT) =
                std::mem::transmute(vtable_slot(self.cmd_list, 21));
            let set_sc: unsafe extern "system" fn(*mut c_void, u32, *const D3D12_RECT) =
                std::mem::transmute(vtable_slot(self.cmd_list, 22));
            let set_st_ref: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 24));
            let set_vb: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const D3D12_VERTEX_BUFFER_VIEW,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 44));
            let set_ib: unsafe extern "system" fn(*mut c_void, *const D3D12_INDEX_BUFFER_VIEW) =
                std::mem::transmute(vtable_slot(self.cmd_list, 43));
            let om_set_rt: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const D3D12_CPU_DESCRIPTOR_HANDLE,
                BOOL,
                *const D3D12_CPU_DESCRIPTOR_HANDLE,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 46));
            let clear_rtv: unsafe extern "system" fn(
                *mut c_void,
                D3D12_CPU_DESCRIPTOR_HANDLE,
                *const [f32; 4],
                u32,
                *const D3D12_RECT,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 48));
            let clear_dsv: unsafe extern "system" fn(
                *mut c_void,
                D3D12_CPU_DESCRIPTOR_HANDLE,
                u32,
                f32,
                u8,
                u32,
                *const D3D12_RECT,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 47));
            let draw_inst: unsafe extern "system" fn(*mut c_void, u32, u32, u32, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 12));
            let draw_idx: unsafe extern "system" fn(*mut c_void, u32, u32, u32, i32, u32) =
                std::mem::transmute(vtable_slot(self.cmd_list, 13));
            let resolve_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                *mut c_void,
                u32,
                u32,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 19));
            let copy_tex: unsafe extern "system" fn(
                *mut c_void,
                *const D3D12_TEXTURE_COPY_LOCATION,
                u32,
                u32,
                u32,
                *const D3D12_TEXTURE_COPY_LOCATION,
                *const D3D12_BOX,
            ) = std::mem::transmute(vtable_slot(self.cmd_list, 16));

            let heaps = [self.gpu_srv_heap, self.sampler_heap];
            set_heaps(self.cmd_list, 2, heaps.as_ptr());
            set_root_sig(self.cmd_list, self.root_sig);

            let ext_state = target.external_state;
            let mut resolve_state = ext_state;
            if target.effective_samples <= 1 && target.effective_scale == 1 {
                self.emit_barrier(
                    target.resolve_res,
                    ext_state,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                resolve_state = D3D12_RESOURCE_STATE_RENDER_TARGET;
            }

            let vp = D3D12_VIEWPORT {
                TopLeftX: 0.0,
                TopLeftY: 0.0,
                Width: draw_w as f32,
                Height: draw_h as f32,
                MinDepth: 0.0,
                MaxDepth: 1.0,
            };
            set_vp(self.cmd_list, 1, &vp);

            let mut active_pass = PassTarget::Root;
            let mut active_samples: u8 = target.effective_samples.max(1) as u8;
            let mut active_dsv: Option<D3D12_CPU_DESCRIPTOR_HANDLE> = None;

            let bind_pass = |this: &mut Self,
                             pass: PassTarget|
             -> Option<(D3D12_CPU_DESCRIPTOR_HANDLE, Option<D3D12_CPU_DESCRIPTOR_HANDLE>, u8)> {
                match pass {
                    PassTarget::Root => {
                        let rtv_s = if target.effective_samples > 1 {
                            target.msaa_rtv_slot?
                        } else if target.effective_scale > 1 {
                            target.ssaa_rtv_slot?
                        } else {
                            target.resolve_rtv_slot?
                        };
                        let rtv = this.rtv_handle(rtv_s);
                        let dsv = target.dsv_slot.map(|s| this.dsv_handle(s));
                        om_set_rt(
                            this.cmd_list,
                            1,
                            &rtv,
                            0,
                            dsv.as_ref().map_or(ptr::null(), |h| h as *const _),
                        );
                        Some((rtv, dsv, target.effective_samples.max(1) as u8))
                    }
                    PassTarget::Layer(d) => {
                        while this.layers.len() <= d as usize {
                            let created = this.make_new_offscreen(draw_w, draw_h, true)?;
                            this.layers.push(created);
                        }
                        let taken = this.layers.swap_remove(d as usize);
                        let ensured = this.ensure_offscreen_d3d(draw_w, draw_h, true, Some(taken))?;
                        let len = this.layers.len();
                        this.layers.push(ensured);
                        this.layers.swap(d as usize, len);

                        let l = &mut this.layers[d as usize];
                        if l.color_state != D3D12_RESOURCE_STATE_RENDER_TARGET {
                            let prev = l.color_state;
                            let res = l.color_res;
                            l.color_state = D3D12_RESOURCE_STATE_RENDER_TARGET;
                            this.emit_barrier(res, prev, D3D12_RESOURCE_STATE_RENDER_TARGET);
                        }
                        let rtv_s = this.layers[d as usize].rtv_slot;
                        let dsv_s = this.layers[d as usize].dsv_slot;
                        let rtv = this.rtv_handle(rtv_s);
                        let dsv = dsv_s.map(|s| this.dsv_handle(s));
                        om_set_rt(
                            this.cmd_list,
                            1,
                            &rtv,
                            0,
                            dsv.as_ref().map_or(ptr::null(), |h| h as *const _),
                        );
                        Some((rtv, dsv, 1))
                    }
                    PassTarget::Mask => {
                        let prev = this.mask_offscreen.take();
                        let mut m = this.ensure_offscreen_d3d(draw_w, draw_h, false, prev)?;
                        if m.color_state != D3D12_RESOURCE_STATE_RENDER_TARGET {
                            this.emit_barrier(
                                m.color_res,
                                m.color_state,
                                D3D12_RESOURCE_STATE_RENDER_TARGET,
                            );
                            m.color_state = D3D12_RESOURCE_STATE_RENDER_TARGET;
                        }
                        let rtv = this.rtv_handle(m.rtv_slot);
                        this.mask_offscreen = Some(m);
                        om_set_rt(this.cmd_list, 1, &rtv, 0, ptr::null());
                        Some((rtv, None, 1))
                    }
                }
            };

            let zero_rgba = [0.0f32; 4];
            let linear_samp_gpu = D3D12_GPU_DESCRIPTOR_HANDLE {
                ptr: heap_gpu_start(self.sampler_heap).ptr + self.sampler_inc as u64,
            };

            for op in ops {
                match *op {
                    LowOp::BeginPass {
                        pass,
                        clear_color,
                        clear_stencil,
                    } => {
                        active_pass = pass;
                        let Some((rtv, dsv, s)) = bind_pass(self, pass) else {
                            let _ = self.submit_cmd_list(alloc_idx);
                            return false;
                        };
                        active_samples = s;
                        active_dsv = dsv;
                        if let Some(rect) = clear_color {
                            if rect[0] == 0
                                && rect[1] == 0
                                && rect[2] >= draw_w
                                && rect[3] >= draw_h
                            {
                                clear_rtv(self.cmd_list, rtv, &zero_rgba, 0, ptr::null());
                            } else if rect[2] > 0 && rect[3] > 0 {
                                let dr = D3D12_RECT {
                                    left: rect[0] as i32,
                                    top: rect[1] as i32,
                                    right: (rect[0] + rect[2]) as i32,
                                    bottom: (rect[1] + rect[3]) as i32,
                                };
                                clear_rtv(self.cmd_list, rtv, &zero_rgba, 1, &dr);
                            }
                        }
                        if clear_stencil {
                            if let Some(dsv_h) = active_dsv {
                                clear_dsv(
                                    self.cmd_list,
                                    dsv_h,
                                    D3D12_CLEAR_FLAG_STENCIL,
                                    1.0,
                                    0,
                                    0,
                                    ptr::null(),
                                );
                            }
                        }
                    }
                    LowOp::ClearStencil => {
                        if let Some(dsv_h) = active_dsv {
                            clear_dsv(
                                self.cmd_list,
                                dsv_h,
                                D3D12_CLEAR_FLAG_STENCIL,
                                1.0,
                                0,
                                0,
                                ptr::null(),
                            );
                        }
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
                        let (pos_vbv, uv_vbv, ibv, idx_count) = match source {
                            TriSource::CachedMesh(id) => {
                                let Some(m) = self.meshes.get_mut(&id) else { continue };
                                if m.idx_count == 0
                                    || !m.pos.is_some()
                                    || !m.uv.is_some()
                                    || !m.idx.is_some()
                                {
                                    continue;
                                }
                                m.last_draw_fence = upcoming_fence;
                                (
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: m.pos.gpu_va(),
                                        SizeInBytes: m.pos_bytes,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: m.uv.gpu_va(),
                                        SizeInBytes: m.uv_bytes,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_INDEX_BUFFER_VIEW {
                                        BufferLocation: m.idx.gpu_va(),
                                        SizeInBytes: m.idx_bytes,
                                        Format: DXGI_FORMAT_R32_UINT,
                                    },
                                    m.idx_count,
                                )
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
                                let (Some(p_va), Some(u_va), Some(i_va)) = (
                                    self.upload_slice(pos_bytes, 16),
                                    self.upload_slice(uv_bytes, 16),
                                    self.upload_slice(idx_bytes, 16),
                                ) else {
                                    continue;
                                };
                                (
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: p_va,
                                        SizeInBytes: pos_bytes.len() as u32,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_VERTEX_BUFFER_VIEW {
                                        BufferLocation: u_va,
                                        SizeInBytes: uv_bytes.len() as u32,
                                        StrideInBytes: 8,
                                    },
                                    D3D12_INDEX_BUFFER_VIEW {
                                        BufferLocation: i_va,
                                        SizeInBytes: idx_bytes.len() as u32,
                                        Format: DXGI_FORMAT_R32_UINT,
                                    },
                                    idx_len as u32,
                                )
                            }
                        };

                        let (tex_slot, samp_gpu) = if texture_id != 0 {
                            let Some(te) = self.textures.get(&texture_id) else { continue };
                            (te.srv_slot, self.sampler_gpu_handle(te, nearest_mag))
                        } else {
                            (
                                self.dummy_srv_slot,
                                D3D12_GPU_DESCRIPTOR_HANDLE {
                                    ptr: heap_gpu_start(self.sampler_heap).ptr,
                                },
                            )
                        };

                        let mut mask_slot = self.dummy_srv_slot;
                        if !matches!(mask, MaskSampling::None)
                            && !matches!(active_pass, PassTarget::Mask)
                        {
                            if let Some(m) = &mut self.mask_offscreen {
                                if m.color_state != D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE {
                                    let prev = m.color_state;
                                    let res = m.color_res;
                                    m.color_state = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                    self.emit_barrier(
                                        res,
                                        prev,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                }
                            }
                            if let Some(m) = &self.mask_offscreen {
                                mask_slot = m.srv_slot;
                            }
                        }

                        let (shader_kind, solid_rgba, surf_slot, flip_y, h0, h1, h2) = match shader
                        {
                            MeshShaderMode::Textured => (
                                0,
                                [0.0; 4],
                                self.dummy_srv_slot,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::SolidColor(rgba) => (
                                1,
                                rgba,
                                self.dummy_srv_slot,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::MaskAlpha => (
                                2,
                                [0.0; 4],
                                self.dummy_srv_slot,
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
                                let Some(se) = self.textures.get(&(surface_tex as u32)) else {
                                    continue;
                                };
                                (
                                    3,
                                    [0.0; 4],
                                    se.srv_slot,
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

                        let (st_code, st_ref) = match stencil {
                            StencilMode::Disabled => (0, 0),
                            StencilMode::WriteOne => (1, 1),
                            StencilMode::TestEqualOne => (2, 1),
                        };
                        let Some(pso) = self.pso_for(PsoKey {
                            program: 0,
                            samples: active_samples,
                            has_dsv: active_dsv.is_some(),
                            blend: match blend {
                                HwBlend::SourceOver => 1,
                                HwBlend::CubismAdd => 2,
                                HwBlend::CubismMultiply => 3,
                            },
                            cull: match cull {
                                CullMode::None => 0,
                                CullMode::BackCcwFront => 1,
                                CullMode::FrontCwFront => 2,
                            },
                            stencil: st_code,
                            color_write,
                        }) else {
                            continue;
                        };

                        let uni = MeshUniforms {
                            transform,
                            target_size: [draw_w as f32, draw_h as f32],
                            _pad0: [0.0; 2],
                            solid_rgba,
                            mult_opacity: [multiply[0], multiply[1], multiply[2], opacity],
                            screen_flags: [
                                screen[0],
                                screen[1],
                                screen[2],
                                match mask {
                                    MaskSampling::None => 0.0,
                                    MaskSampling::Normal => 1.0,
                                    MaskSampling::Inverted => 2.0,
                                },
                            ],
                            shader_kind,
                            flip_y,
                            _pad1: 0,
                            _pad2: 0,
                            homog_row0: h0,
                            homog_row1: h1,
                            homog_row2: h2,
                        };
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        let srv_gpu = self.stage_srv_triple(tex_slot, mask_slot, surf_slot);

                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        if st_code != 0 {
                            set_st_ref(self.cmd_list, st_ref);
                        }
                        let dr = D3D12_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        set_sc(self.cmd_list, 1, &dr);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, samp_gpu);
                        let vbvs = [pos_vbv, uv_vbv];
                        set_vb(self.cmd_list, 0, 2, vbvs.as_ptr());
                        set_ib(self.cmd_list, &ibv);
                        draw_idx(self.cmd_list, idx_count, 1, 0, 0, 0);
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
                        if src_depth as usize >= self.layers.len()
                            || scissor[2] == 0
                            || scissor[3] == 0
                        {
                            continue;
                        }
                        let Some(snap_srv_slot) = self.ensure_snapshot_d3d(draw_w, draw_h) else {
                            continue;
                        };

                        // Transition source layer -> PIXEL_SHADER_RESOURCE
                        if self.layers[src_depth as usize].color_state
                            != D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE
                        {
                            let prev = self.layers[src_depth as usize].color_state;
                            let res = self.layers[src_depth as usize].color_res;
                            self.layers[src_depth as usize].color_state =
                                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                            self.emit_barrier(
                                res,
                                prev,
                                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                            );
                        }
                        let src_srv_slot = self.layers[src_depth as usize].srv_slot;

                        // Copy or MSAA-resolve `dst` into `snapshot_res`. Note that D3D12's
                        // `ResolveSubresource` requires identical source & destination dimensions,
                        // whereas `msaa_res` is rounded to 64px (`capacity_width x capacity_height`)
                        // and `snapshot_res` tracks high-water `draw_w x draw_h` — so MSAA resolves
                        // into same-sized `target.resolve_res` first, then copies the clamped scissor
                        // sub-box into `self.snapshot_res`.
                        match dst {
                            PassTarget::Root if target.effective_samples > 1 => {
                                let max_w = target.capacity_width.min(self.snapshot_w);
                                let max_h = target.capacity_height.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                self.emit_barrier(
                                    target.msaa_res,
                                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                                );
                                self.emit_barrier(
                                    target.resolve_res,
                                    resolve_state,
                                    D3D12_RESOURCE_STATE_RESOLVE_DEST,
                                );
                                resolve_sub(
                                    self.cmd_list,
                                    target.resolve_res,
                                    0,
                                    target.msaa_res,
                                    0,
                                    DXGI_FORMAT_R8G8B8A8_UNORM,
                                );
                                self.emit_barrier(
                                    target.msaa_res,
                                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                                );
                                if left < right && top < bottom {
                                    self.emit_barrier(
                                        target.resolve_res,
                                        D3D12_RESOURCE_STATE_RESOLVE_DEST,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                    );
                                    resolve_state = D3D12_RESOURCE_STATE_COPY_SOURCE;
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                    );
                                    let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: self.snapshot_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: target.resolve_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let bx = D3D12_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_tex(
                                        self.cmd_list,
                                        &dst_loc,
                                        left,
                                        top,
                                        0,
                                        &src_loc,
                                        &bx,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                } else {
                                    resolve_state = D3D12_RESOURCE_STATE_RESOLVE_DEST;
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                }
                            }
                            PassTarget::Root => {
                                let dst_res = if target.effective_scale > 1 {
                                    target.ssaa_res
                                } else {
                                    target.resolve_res
                                };
                                let src_w = target.capacity_width * scale;
                                let src_h = target.capacity_height * scale;
                                let max_w = src_w.min(self.snapshot_w);
                                let max_h = src_h.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    self.emit_barrier(
                                        dst_res,
                                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                    );
                                    let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: self.snapshot_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: dst_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let bx = D3D12_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_tex(
                                        self.cmd_list,
                                        &dst_loc,
                                        left,
                                        top,
                                        0,
                                        &src_loc,
                                        &bx,
                                    );
                                    self.emit_barrier(
                                        dst_res,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                }
                            }
                            PassTarget::Layer(d) => {
                                if d as usize >= self.layers.len() {
                                    continue;
                                }
                                let max_w = self.layers[d as usize].width.min(self.snapshot_w);
                                let max_h = self.layers[d as usize].height.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    let prev_st = self.layers[d as usize].color_state;
                                    let dst_res = self.layers[d as usize].color_res;
                                    self.emit_barrier(
                                        dst_res,
                                        prev_st,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                    );
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        self.snapshot_state,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                    );
                                    let dst_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: self.snapshot_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let src_loc = D3D12_TEXTURE_COPY_LOCATION {
                                        pResource: dst_res,
                                        Type: 0,
                                        u: D3D12_TEXTURE_COPY_LOCATION_UNION {
                                            SubresourceIndex: 0,
                                        },
                                    };
                                    let bx = D3D12_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_tex(
                                        self.cmd_list,
                                        &dst_loc,
                                        left,
                                        top,
                                        0,
                                        &src_loc,
                                        &bx,
                                    );
                                    self.emit_barrier(
                                        dst_res,
                                        D3D12_RESOURCE_STATE_COPY_SOURCE,
                                        D3D12_RESOURCE_STATE_RENDER_TARGET,
                                    );
                                    self.layers[d as usize].color_state =
                                        D3D12_RESOURCE_STATE_RENDER_TARGET;
                                    self.emit_barrier(
                                        self.snapshot_res,
                                        D3D12_RESOURCE_STATE_COPY_DEST,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                    self.snapshot_state =
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                }
                            }
                            PassTarget::Mask => continue,
                        }

                        let mut mask_slot = self.dummy_srv_slot;
                        if !matches!(mask, MaskSampling::None) {
                            if let Some(m) = &mut self.mask_offscreen {
                                if m.color_state != D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE {
                                    let prev = m.color_state;
                                    let res = m.color_res;
                                    m.color_state = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
                                    self.emit_barrier(
                                        res,
                                        prev,
                                        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                                    );
                                }
                            }
                            if let Some(m) = &self.mask_offscreen {
                                mask_slot = m.srv_slot;
                            }
                        }

                        active_pass = dst;
                        let Some((_, dsv, s)) = bind_pass(self, dst) else {
                            let _ = self.submit_cmd_list(alloc_idx);
                            return false;
                        };
                        active_samples = s;
                        active_dsv = dsv;

                        let Some(pso) = self.pso_for(PsoKey {
                            program: 1,
                            samples: active_samples,
                            has_dsv: active_dsv.is_some(),
                            blend: 0,
                            cull: 0,
                            stencil: 0,
                            color_write: true,
                        }) else {
                            continue;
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
                        let Some(cbv_va) = self.upload_cbv(&uni) else { continue };
                        let srv_gpu =
                            self.stage_srv_triple(src_srv_slot, snap_srv_slot, mask_slot);
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        let dr = D3D12_RECT {
                            left: scissor[0] as i32,
                            top: scissor[1] as i32,
                            right: (scissor[0] + scissor[2]) as i32,
                            bottom: (scissor[1] + scissor[3]) as i32,
                        };
                        set_sc(self.cmd_list, 1, &dr);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, linear_samp_gpu);
                        draw_inst(self.cmd_list, 3, 1, 0, 0);
                    }
                }
            }

            let _ = active_pass;

            // Final MSAA or 2x SSAA resolve into `target.resolve_res`, restoring `target.external_state`.
            if target.effective_samples > 1 && !target.msaa_res.is_null() {
                self.emit_barrier(
                    target.msaa_res,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                );
                self.emit_barrier(
                    target.resolve_res,
                    resolve_state,
                    D3D12_RESOURCE_STATE_RESOLVE_DEST,
                );
                resolve_sub(
                    self.cmd_list,
                    target.resolve_res,
                    0,
                    target.msaa_res,
                    0,
                    DXGI_FORMAT_R8G8B8A8_UNORM,
                );
                self.emit_barrier(
                    target.msaa_res,
                    D3D12_RESOURCE_STATE_RESOLVE_SOURCE,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                self.emit_barrier(
                    target.resolve_res,
                    D3D12_RESOURCE_STATE_RESOLVE_DEST,
                    ext_state,
                );
            } else if scale == 2
                && !target.ssaa_res.is_null()
                && target.resolve_rtv_slot.is_some()
                && target.ssaa_srv_slot.is_some()
            {
                self.emit_barrier(
                    target.ssaa_res,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                );
                self.emit_barrier(
                    target.resolve_res,
                    resolve_state,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                let rtv = self.rtv_handle(target.resolve_rtv_slot.unwrap());
                om_set_rt(self.cmd_list, 1, &rtv, 0, ptr::null());
                clear_rtv(self.cmd_list, rtv, &zero_rgba, 0, ptr::null());
                let out_w = width.max(1);
                let out_h = height.max(1);
                let ds_vp = D3D12_VIEWPORT {
                    TopLeftX: 0.0,
                    TopLeftY: 0.0,
                    Width: out_w as f32,
                    Height: out_h as f32,
                    MinDepth: 0.0,
                    MaxDepth: 1.0,
                };
                let ds_sc = D3D12_RECT {
                    left: 0,
                    top: 0,
                    right: out_w as i32,
                    bottom: out_h as i32,
                };
                set_vp(self.cmd_list, 1, &ds_vp);
                set_sc(self.cmd_list, 1, &ds_sc);
                if let Some(pso) = self.pso_for(PsoKey {
                    program: 4,
                    samples: 1,
                    has_dsv: false,
                    blend: 0,
                    cull: 0,
                    stencil: 0,
                    color_write: true,
                }) {
                    let uni = DownsampleUniforms {
                        inv_src_size: [
                            1.0 / (target.capacity_width * 2) as f32,
                            1.0 / (target.capacity_height * 2) as f32,
                        ],
                        _pad: [0.0; 2],
                    };
                    if let Some(cbv_va) = self.upload_cbv(&uni) {
                        let srv_gpu = self.stage_srv_triple(
                            target.ssaa_srv_slot.unwrap(),
                            self.dummy_srv_slot,
                            self.dummy_srv_slot,
                        );
                        set_pso(self.cmd_list, pso);
                        set_topo(self.cmd_list, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        set_root_cbv(self.cmd_list, 0, cbv_va);
                        set_root_table(self.cmd_list, 1, srv_gpu);
                        set_root_table(self.cmd_list, 2, linear_samp_gpu);
                        draw_inst(self.cmd_list, 3, 1, 0, 0);
                    }
                }
                self.emit_barrier(
                    target.ssaa_res,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                );
                self.emit_barrier(
                    target.resolve_res,
                    D3D12_RESOURCE_STATE_RENDER_TARGET,
                    ext_state,
                );
            } else {
                self.emit_barrier(
                    target.resolve_res,
                    resolve_state,
                    ext_state,
                );
            }

            let fv = self.submit_cmd_list(alloc_idx);
            self.frame_fences.push_back(fv);
            !self.is_device_removed()
        }
    }
}

