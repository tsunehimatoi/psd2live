//! Direct3D 11 `GpuBackend` implementation: texture/mesh uploads, target lifecycle,
//! frame command execution, multi-pass compositing, and pixel readback.

use super::resources::{D3d11StateGuard, D3d11Target, D3d11TextureEntry};
use super::sys::*;
use super::D3d11Backend;
use crate::gpu::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_D3D11,
};
use std::ffi::{c_void, CStr};
use std::ptr;

impl GpuBackend for D3d11Backend {
    type Target = D3d11Target;

    fn backend_kind(&self) -> i32 {
        BACKEND_D3D11
    }

    fn adapter_name_cstr(&self) -> &CStr {
        &self.adapter_name
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        let first = mips.first()?;
        if first.width == 0
            || first.height == 0
            || first.width > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION
            || first.height > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION
        {
            return None;
        }
        let mip_count = u32::try_from(mips.len()).ok()?;
        let id = self.next_tex_id;
        let next_id = id.checked_add(1)?;
        unsafe {
            if self.is_device_removed() {
                return None;
            }
            let mut padded_storage: Vec<Vec<u8>> = Vec::new();
            let mut init_data: Vec<D3D11_SUBRESOURCE_DATA> = Vec::with_capacity(mips.len());
            for mip in mips {
                let row_bytes = (mip.width as usize).checked_mul(4)?;
                let row_pitch = u32::try_from(row_bytes).ok()?;
                let total = row_bytes.checked_mul(mip.height as usize)?;
                let ptr_data = if mip.bgra_premul.len() >= total {
                    mip.bgra_premul.as_ptr()
                } else {
                    let mut tmp = vec![0u8; total];
                    let n = mip.bgra_premul.len().min(total);
                    tmp[..n].copy_from_slice(&mip.bgra_premul[..n]);
                    padded_storage.push(tmp);
                    padded_storage.last().unwrap().as_ptr()
                };
                init_data.push(D3D11_SUBRESOURCE_DATA {
                    pSysMem: ptr_data as *const c_void,
                    SysMemPitch: row_pitch,
                    SysMemSlicePitch: 0,
                });
            }
            let desc = D3D11_TEXTURE2D_DESC {
                Width: first.width,
                Height: first.height,
                MipLevels: mip_count,
                ArraySize: 1,
                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                Usage: D3D11_USAGE_DEFAULT,
                BindFlags: D3D11_BIND_SHADER_RESOURCE,
                CPUAccessFlags: 0,
                MiscFlags: 0,
            };
            let tex = self.create_tex2d(&desc, Some(init_data.as_ptr()))?;
            let Some(srv) = self.create_srv_2d(tex, DXGI_FORMAT_B8G8R8A8_UNORM, mip_count) else {
                com_release(tex);
                return None;
            };
            self.next_tex_id = next_id;
            self.textures.insert(
                id,
                D3d11TextureEntry {
                    tex,
                    srv,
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
        let Some(right) = x.checked_add(w) else { return false };
        let Some(bottom) = y.checked_add(h) else { return false };
        if w == 0 || h == 0 || right > entry.width || bottom > entry.height {
            return false;
        }
        let Some(row_bytes) = (w as usize).checked_mul(4) else { return false };
        let Ok(row_pitch) = u32::try_from(row_bytes) else { return false };
        let Some(total) = row_bytes.checked_mul(h as usize) else { return false };
        if bgra_premul.len() < total {
            return false;
        }
        unsafe {
            if self.is_device_removed() {
                return false;
            }
            let bx = D3D11_BOX {
                left: x,
                top: y,
                front: 0,
                right,
                bottom,
                back: 1,
            };
            let update_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                *const D3D11_BOX,
                *const c_void,
                u32,
                u32,
            ) = std::mem::transmute(vtable_slot(self.context, 48));
            update_sub(
                self.context,
                entry.tex,
                0,
                &bx,
                bgra_premul.as_ptr() as *const c_void,
                row_pitch,
                0,
            );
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
        // Validate all slice byte lengths and bounds upfront so invalid calls never partially
        // mutate an existing mesh entry.
        let pos_bytes = match positions {
            Some(p) => {
                let Some(b) = f32_slice_as_bytes(p) else { return false };
                let Ok(len) = u32::try_from(b.len()) else { return false };
                if len > MAX_BUFFER_BYTES {
                    return false;
                }
                Some((b, len))
            }
            None => None,
        };
        let uv_bytes = match uvs {
            Some(u) => {
                let Some(b) = f32_slice_as_bytes(u) else { return false };
                let Ok(len) = u32::try_from(b.len()) else { return false };
                if len > MAX_BUFFER_BYTES {
                    return false;
                }
                Some((b, len))
            }
            None => None,
        };
        let idx_bytes = match indices {
            Some(idx) => {
                let Some(b) = u32_slice_as_bytes(idx) else { return false };
                let Ok(len) = u32::try_from(b.len()) else { return false };
                let Ok(count) = u32::try_from(idx.len()) else { return false };
                if len > MAX_BUFFER_BYTES {
                    return false;
                }
                Some((b, count))
            }
            None => None,
        };

        unsafe {
            if self.is_device_removed() {
                return false;
            }
            let dev = self.device;
            let ctx = self.context;
            let existed = self.meshes.contains_key(&mesh_id);
            let entry = self.meshes.entry(mesh_id).or_default();
            if let Some((bytes, len)) = pos_bytes {
                if len == 0 {
                    entry.pos_bytes = 0;
                } else if Self::sync_mesh_buffer(
                    dev,
                    ctx,
                    &mut entry.pos_buf,
                    &mut entry.pos_cap,
                    D3D11_BIND_VERTEX_BUFFER,
                    bytes,
                ) {
                    entry.pos_bytes = len;
                } else {
                    if !existed {
                        self.meshes.remove(&mesh_id);
                    }
                    return false;
                }
            }
            if let Some((bytes, len)) = uv_bytes {
                if len == 0 {
                    entry.uv_bytes = 0;
                } else if Self::sync_mesh_buffer(
                    dev,
                    ctx,
                    &mut entry.uv_buf,
                    &mut entry.uv_cap,
                    D3D11_BIND_VERTEX_BUFFER,
                    bytes,
                ) {
                    entry.uv_bytes = len;
                } else {
                    if !existed {
                        self.meshes.remove(&mesh_id);
                    }
                    return false;
                }
            }
            if let Some((bytes, count)) = idx_bytes {
                if count == 0 {
                    entry.idx_count = 0;
                } else if Self::sync_mesh_buffer(
                    dev,
                    ctx,
                    &mut entry.idx_buf,
                    &mut entry.idx_cap,
                    D3D11_BIND_INDEX_BUFFER,
                    bytes,
                ) {
                    entry.idx_count = count;
                } else {
                    if !existed {
                        self.meshes.remove(&mesh_id);
                    }
                    return false;
                }
            }
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        self.meshes.remove(&mesh_id);
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(D3d11Target::empty())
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
        if w > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION || h > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION {
            return None;
        }
        let cap_w = (w.max(target.capacity_width).checked_add(63)? / 64) * 64;
        let cap_h = (h.max(target.capacity_height).checked_add(63)? / 64) * 64;
        if cap_w > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION
            || cap_h > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION
        {
            return None;
        }

        let eff_scale = if scale >= 2 && cap_w <= 8192 && cap_h <= 8192 {
            2
        } else {
            1
        };
        let eff_samples = unsafe {
            if eff_scale > 1 || samples <= 1 {
                1
            } else if samples >= 8
                && self.supports_msaa(DXGI_FORMAT_B8G8R8A8_UNORM, 8)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 8)
            {
                8
            } else if samples >= 4
                && self.supports_msaa(DXGI_FORMAT_B8G8R8A8_UNORM, 4)
                && self.supports_msaa(DXGI_FORMAT_D24_UNORM_S8_UINT, 4)
            {
                4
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
            // Build into a fresh temporary `D3d11Target` so a failed allocation never destroys a
            // previously valid target, and avoid unbinding host RTVs/SRVs on the shared context.
            unsafe {
                let mut fresh = D3d11Target::empty();
                let resolve_desc = D3D11_TEXTURE2D_DESC {
                    Width: cap_w,
                    Height: cap_h,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                    SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                    Usage: D3D11_USAGE_DEFAULT,
                    BindFlags: D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE,
                    CPUAccessFlags: 0,
                    MiscFlags: 0,
                };
                let resolve_tex = self.create_tex2d(&resolve_desc, None)?;
                fresh.resolve_tex = resolve_tex;
                fresh.resolve_rtv = self.create_rtv(resolve_tex)?;

                let draw_w = cap_w.checked_mul(eff_scale)?;
                let draw_h = cap_h.checked_mul(eff_scale)?;

                if eff_samples > 1 {
                    let msaa_desc = D3D11_TEXTURE2D_DESC {
                        Width: draw_w,
                        Height: draw_h,
                        MipLevels: 1,
                        ArraySize: 1,
                        Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                        SampleDesc: DXGI_SAMPLE_DESC {
                            Count: eff_samples,
                            Quality: 0,
                        },
                        Usage: D3D11_USAGE_DEFAULT,
                        BindFlags: D3D11_BIND_RENDER_TARGET,
                        CPUAccessFlags: 0,
                        MiscFlags: 0,
                    };
                    let msaa_tex = self.create_tex2d(&msaa_desc, None)?;
                    fresh.msaa_tex = msaa_tex;
                    fresh.msaa_rtv = self.create_rtv(msaa_tex)?;
                } else if eff_scale > 1 {
                    let ssaa_desc = D3D11_TEXTURE2D_DESC {
                        Width: draw_w,
                        Height: draw_h,
                        MipLevels: 1,
                        ArraySize: 1,
                        Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                        SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                        Usage: D3D11_USAGE_DEFAULT,
                        BindFlags: D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE,
                        CPUAccessFlags: 0,
                        MiscFlags: 0,
                    };
                    let ssaa_tex = self.create_tex2d(&ssaa_desc, None)?;
                    fresh.ssaa_tex = ssaa_tex;
                    fresh.ssaa_rtv = self.create_rtv(ssaa_tex)?;
                    fresh.ssaa_srv =
                        self.create_srv_2d(ssaa_tex, DXGI_FORMAT_B8G8R8A8_UNORM, 1)?;
                }

                let ds_desc = D3D11_TEXTURE2D_DESC {
                    Width: draw_w,
                    Height: draw_h,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
                    SampleDesc: DXGI_SAMPLE_DESC {
                        Count: eff_samples,
                        Quality: 0,
                    },
                    Usage: D3D11_USAGE_DEFAULT,
                    BindFlags: D3D11_BIND_DEPTH_STENCIL,
                    CPUAccessFlags: 0,
                    MiscFlags: 0,
                };
                let ds_tex = self.create_tex2d(&ds_desc, None)?;
                fresh.ds_tex = ds_tex;
                fresh.dsv = self.create_dsv(ds_tex)?;
                fresh.capacity_width = cap_w;
                fresh.capacity_height = cap_h;
                fresh.effective_samples = eff_samples;
                fresh.effective_scale = eff_scale;
                *target = fresh;
            }
        }

        Some(TargetInfo {
            native_texture: target.resolve_tex as u64,
            capacity_width: target.capacity_width,
            capacity_height: target.capacity_height,
            native_format: DXGI_FORMAT_B8G8R8A8_UNORM as i32,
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
        let Some(row_bytes) = w.checked_mul(4) else { return false };
        let Some(total_bytes) = row_bytes.checked_mul(h) else { return false };
        if target.resolve_tex.is_null()
            || w == 0
            || h == 0
            || width > target.capacity_width
            || height > target.capacity_height
            || out_rgba_premul.len() < total_bytes
        {
            return false;
        }
        unsafe {
            if self.is_device_removed() {
                return false;
            }
            if target.staging_tex.is_null() || target.staging_w < width || target.staging_h < height
            {
                let sw = width.max(target.staging_w);
                let sh = height.max(target.staging_h);
                let desc = D3D11_TEXTURE2D_DESC {
                    Width: sw,
                    Height: sh,
                    MipLevels: 1,
                    ArraySize: 1,
                    Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                    SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
                    Usage: D3D11_USAGE_STAGING,
                    BindFlags: 0,
                    CPUAccessFlags: D3D11_CPU_ACCESS_READ,
                    MiscFlags: 0,
                };
                let Some(st) = self.create_tex2d(&desc, None) else { return false };
                com_release(target.staging_tex);
                target.staging_tex = st;
                target.staging_w = sw;
                target.staging_h = sh;
            }

            // `CopySubresourceRegion` is a predicated D3D11 command; temporarily clear any host
            // predication so readback is never silently skipped on a shared context.
            let get_pred: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut BOOL) =
                std::mem::transmute(vtable_slot(self.context, 86));
            let set_pred: unsafe extern "system" fn(*mut c_void, *mut c_void, BOOL) =
                std::mem::transmute(vtable_slot(self.context, 30));
            let mut saved_pred: *mut c_void = ptr::null_mut();
            let mut saved_pred_val: BOOL = 0;
            get_pred(self.context, &mut saved_pred, &mut saved_pred_val);
            if !saved_pred.is_null() {
                set_pred(self.context, ptr::null_mut(), 0);
            }

            let copy_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                u32,
                u32,
                u32,
                *mut c_void,
                u32,
                *const D3D11_BOX,
            ) = std::mem::transmute(vtable_slot(self.context, 46));
            let bx = D3D11_BOX {
                left: 0,
                top: 0,
                front: 0,
                right: width,
                bottom: height,
                back: 1,
            };
            copy_sub(
                self.context,
                target.staging_tex,
                0,
                0,
                0,
                0,
                target.resolve_tex,
                0,
                &bx,
            );
            if !saved_pred.is_null() {
                set_pred(self.context, saved_pred, saved_pred_val);
                com_release(saved_pred);
            }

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
                target.staging_tex,
                0,
                D3D11_MAP_READ,
                0,
                &mut mapped,
            ) < 0
                || mapped.pData.is_null()
            {
                return false;
            }

            let row_pitch = mapped.RowPitch as usize;
            if row_pitch < row_bytes {
                unmap_fn(self.context, target.staging_tex, 0);
                return false;
            }

            // Swizzle BGRA8 premul -> RGBA8 premul.
            let src_base = mapped.pData as *const u8;
            for r in 0..h {
                let src_row = std::slice::from_raw_parts(src_base.add(r * row_pitch), row_bytes);
                let dst_row = &mut out_rgba_premul[r * row_bytes..(r + 1) * row_bytes];
                for (s, d) in src_row.chunks_exact(4).zip(dst_row.chunks_exact_mut(4)) {
                    d[0] = s[2];
                    d[1] = s[1];
                    d[2] = s[0];
                    d[3] = s[3];
                }
            }
            unmap_fn(self.context, target.staging_tex, 0);
            !self.is_device_removed()
        }
    }

    fn destroy_target(&mut self, mut target: Self::Target) {
        // Do not clobber shared host RTVs/SRVs; `D3d11StateGuard` guarantees none of our views
        // remain bound on `self.context` outside `execute_frame`.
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
        let scale = target.effective_scale.max(1);
        let Some(draw_w) = width.checked_mul(scale) else { return false };
        let Some(draw_h) = height.checked_mul(scale) else { return false };

        unsafe {
            if self.is_device_removed() {
                return false;
            }

            let ctx = self.context;
            // Capture host pipeline state and clear active optional stages (GS/HS/DS/SO/predication)
            // before issuing any draws; host state is unconditionally restored on scope exit.
            let _state_guard = D3d11StateGuard::capture_and_clear_stages(ctx);

            // Reset per-frame inline cursors so the first upload per frame uses DISCARD.
            self.inline_pos_vb.used = 0;
            self.inline_uv_vb.used = 0;
            self.inline_idx_ib.used = 0;

            let vs_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 7));
            let ps_set_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 8));
            let ps_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 9));
            let ps_set_samplers: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const *mut c_void,
            ) = std::mem::transmute(vtable_slot(ctx, 10));
            let vs_set_shader: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const *mut c_void,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 11));
            let draw_indexed: unsafe extern "system" fn(*mut c_void, u32, u32, i32) =
                std::mem::transmute(vtable_slot(ctx, 12));
            let draw: unsafe extern "system" fn(*mut c_void, u32, u32) =
                std::mem::transmute(vtable_slot(ctx, 13));
            let ps_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 16));
            let ia_set_il: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 17));
            let ia_set_vb: unsafe extern "system" fn(
                *mut c_void,
                u32,
                u32,
                *const *mut c_void,
                *const u32,
                *const u32,
            ) = std::mem::transmute(vtable_slot(ctx, 18));
            let ia_set_ib: unsafe extern "system" fn(*mut c_void, *mut c_void, u32, u32) =
                std::mem::transmute(vtable_slot(ctx, 19));
            let ia_set_topo: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(vtable_slot(ctx, 24));
            let om_set_rt: unsafe extern "system" fn(
                *mut c_void,
                u32,
                *const *mut c_void,
                *mut c_void,
            ) = std::mem::transmute(vtable_slot(ctx, 33));
            let om_set_blend: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *const [f32; 4],
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 35));
            let om_set_ds: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
                std::mem::transmute(vtable_slot(ctx, 36));
            let rs_set_state: unsafe extern "system" fn(*mut c_void, *mut c_void) =
                std::mem::transmute(vtable_slot(ctx, 43));
            let rs_set_vp: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_VIEWPORT) =
                std::mem::transmute(vtable_slot(ctx, 44));
            let rs_set_sc: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_RECT) =
                std::mem::transmute(vtable_slot(ctx, 45));
            let copy_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                u32,
                u32,
                u32,
                *mut c_void,
                u32,
                *const D3D11_BOX,
            ) = std::mem::transmute(vtable_slot(ctx, 46));
            let clear_rtv: unsafe extern "system" fn(*mut c_void, *mut c_void, *const [f32; 4]) =
                std::mem::transmute(vtable_slot(ctx, 50));
            let clear_dsv: unsafe extern "system" fn(*mut c_void, *mut c_void, u32, f32, u8) =
                std::mem::transmute(vtable_slot(ctx, 53));
            let resolve_sub: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                u32,
                *mut c_void,
                u32,
                u32,
            ) = std::mem::transmute(vtable_slot(ctx, 57));

            // Unbind any host SRVs on slots 0..3 before binding our RTVs (prevents D3D11 hazards).
            let null_srvs = [ptr::null_mut(); 3];
            ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());

            // Bind our shared constant buffer to b0 for both VS and PS.
            let cb_arr = [self.cb0];
            vs_set_cb(ctx, 0, 1, cb_arr.as_ptr());
            ps_set_cb(ctx, 0, 1, cb_arr.as_ptr());

            let vp = D3D11_VIEWPORT {
                TopLeftX: 0.0,
                TopLeftY: 0.0,
                Width: draw_w as f32,
                Height: draw_h as f32,
                MinDepth: 0.0,
                MaxDepth: 1.0,
            };
            rs_set_vp(ctx, 1, &vp);

            let zero_rgba = [0.0f32; 4];
            let blend_factor = [0.0f32; 4];
            let linear_samp = self.samplers[2];

            let mut active_pass = PassTarget::Root;
            let mut active_msaa = target.effective_samples > 1;
            let mut active_dsv: *mut c_void = ptr::null_mut();

            let bind_pass = |this: &mut Self,
                             pass: PassTarget|
             -> Option<(*mut c_void, *mut c_void, bool)> {
                // Always unbind PS SRVs before binding an RTV so a previously sampled mask/layer
                // cannot trigger a D3D11 SRV/RTV simultaneous-bind hazard.
                ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());
                match pass {
                    PassTarget::Root => {
                        let rtv = if target.effective_samples > 1 {
                            target.msaa_rtv
                        } else if target.effective_scale > 1 {
                            target.ssaa_rtv
                        } else {
                            target.resolve_rtv
                        };
                        if rtv.is_null() {
                            return None;
                        }
                        om_set_rt(ctx, 1, &rtv, target.dsv);
                        Some((rtv, target.dsv, target.effective_samples > 1))
                    }
                    PassTarget::Layer(d) => {
                        while this.layers.len() <= d as usize {
                            let created = this.make_offscreen(draw_w, draw_h, true)?;
                            this.layers.push(created);
                        }
                        if this.layers[d as usize].width < draw_w
                            || this.layers[d as usize].height < draw_h
                        {
                            let nw = draw_w.max(this.layers[d as usize].width);
                            let nh = draw_h.max(this.layers[d as usize].height);
                            let rebuilt = this.make_offscreen(nw, nh, true)?;
                            this.layers[d as usize] = rebuilt;
                        }
                        let l = &this.layers[d as usize];
                        let rtv = l.rtv;
                        let dsv = l.dsv;
                        om_set_rt(ctx, 1, &rtv, dsv);
                        Some((rtv, dsv, false))
                    }
                    PassTarget::Mask => {
                        let mut m = this.mask_offscreen.take();
                        let ok = this.ensure_offscreen(&mut m, draw_w, draw_h, false);
                        this.mask_offscreen = m;
                        if !ok {
                            return None;
                        }
                        let rtv = this.mask_offscreen.as_ref()?.rtv;
                        om_set_rt(ctx, 1, &rtv, ptr::null_mut());
                        Some((rtv, ptr::null_mut(), false))
                    }
                }
            };

            for op in ops {
                match *op {
                    LowOp::BeginPass {
                        pass,
                        clear_color,
                        clear_stencil,
                    } => {
                        active_pass = pass;
                        let Some((rtv, dsv, msaa)) = bind_pass(self, pass) else {
                            return false;
                        };
                        active_msaa = msaa;
                        active_dsv = dsv;

                        if let Some(rect) = clear_color {
                            if rect[0] == 0
                                && rect[1] == 0
                                && rect[2] >= draw_w
                                && rect[3] >= draw_h
                            {
                                clear_rtv(ctx, rtv, &zero_rgba);
                            } else if rect[2] > 0 && rect[3] > 0 {
                                // D3D11 ClearRenderTargetView clears the entire RTV; emulate an exact
                                // scissored sub-rect clear via a solid-zero overwrite triangle.
                                let uni = MeshUniforms {
                                    transform: [draw_w as f32, 0.0, draw_h as f32, 0.0],
                                    target_size: [draw_w as f32, draw_h as f32],
                                    _pad0: [0.0; 2],
                                    solid_rgba: [0.0; 4],
                                    mult_opacity: [1.0; 4],
                                    screen_flags: [0.0; 4],
                                    shader_kind: 1, // SolidColor
                                    flip_y: 0,
                                    _pad1: 0,
                                    _pad2: 0,
                                    homog_row0: [0.0; 4],
                                    homog_row1: [0.0; 4],
                                    homog_row2: [0.0; 4],
                                };
                                if !self.update_cb(&uni) {
                                    return false;
                                }
                                let sc = rect_to_d3d11(rect);
                                rs_set_sc(ctx, 1, &sc);
                                rs_set_state(ctx, self.rs_states[0][usize::from(active_msaa)]);
                                om_set_blend(
                                    ctx,
                                    self.blend_states[0][1],
                                    &blend_factor,
                                    0xffffffff,
                                );
                                om_set_ds(ctx, self.ds_states[0], 0);
                                ia_set_il(ctx, self.il_mesh);
                                ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                                vs_set_shader(ctx, self.vs_mesh, ptr::null(), 0);
                                ps_set_shader(ctx, self.ps_mesh, ptr::null(), 0);
                                let vbs = [self.clear_tri_vb, self.clear_tri_vb];
                                let strides = [8u32, 8u32];
                                let offsets = [0u32, 0u32];
                                ia_set_vb(ctx, 0, 2, vbs.as_ptr(), strides.as_ptr(), offsets.as_ptr());
                                draw(ctx, 3, 0);
                            }
                        }

                        if clear_stencil && !active_dsv.is_null() {
                            clear_dsv(ctx, active_dsv, D3D11_CLEAR_STENCIL, 1.0, 0);
                        }
                    }
                    LowOp::ClearStencil => {
                        if !active_dsv.is_null() {
                            clear_dsv(ctx, active_dsv, D3D11_CLEAR_STENCIL, 1.0, 0);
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
                        let needs_uv = !matches!(shader, MeshShaderMode::SolidColor(_));
                        let (pos_buf, pos_off, uv_buf, uv_off, idx_buf, idx_off, idx_count) =
                            match source {
                                TriSource::CachedMesh(id) => {
                                    let Some(m) = self.meshes.get(&id) else { continue };
                                    if m.idx_count == 0
                                        || m.pos_bytes == 0
                                        || m.pos_buf.is_null()
                                        || m.idx_buf.is_null()
                                    {
                                        continue;
                                    }
                                    if needs_uv && (m.uv_bytes == 0 || m.uv_buf.is_null()) {
                                        continue;
                                    }
                                    let uv_b = if m.uv_bytes > 0 && !m.uv_buf.is_null() {
                                        m.uv_buf
                                    } else {
                                        m.pos_buf
                                    };
                                    (m.pos_buf, 0, uv_b, 0, m.idx_buf, 0, m.idx_count)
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
                                    if needs_uv && uv_len == 0 {
                                        continue;
                                    }
                                    let Some(pos_end) = pos_offset.checked_add(pos_len) else {
                                        return false;
                                    };
                                    let Some(pos_slice) = scratch.floats.get(pos_offset..pos_end)
                                    else {
                                        return false;
                                    };
                                    let Some(pos_bytes) = f32_slice_as_bytes(pos_slice) else {
                                        return false;
                                    };
                                    let Some(idx_end) = idx_offset.checked_add(idx_len) else {
                                        return false;
                                    };
                                    let Some(idx_slice) = scratch.indices.get(idx_offset..idx_end)
                                    else {
                                        return false;
                                    };
                                    let Some(idx_bytes) = u32_slice_as_bytes(idx_slice) else {
                                        return false;
                                    };
                                    let Ok(idx_count_u32) = u32::try_from(idx_len) else {
                                        return false;
                                    };
                                    let Some((pb, po)) = Self::upload_dynamic_buf(
                                        self.device,
                                        ctx,
                                        &mut self.inline_pos_vb,
                                        pos_bytes,
                                    ) else {
                                        return false;
                                    };
                                    let (ub, uo) = if uv_len > 0 {
                                        let Some(uv_end) = uv_offset.checked_add(uv_len) else {
                                            return false;
                                        };
                                        let Some(uv_slice) = scratch.floats.get(uv_offset..uv_end)
                                        else {
                                            return false;
                                        };
                                        let Some(uv_bytes) = f32_slice_as_bytes(uv_slice) else {
                                            return false;
                                        };
                                        let Some(u) = Self::upload_dynamic_buf(
                                            self.device,
                                            ctx,
                                            &mut self.inline_uv_vb,
                                            uv_bytes,
                                        ) else {
                                            return false;
                                        };
                                        u
                                    } else {
                                        (pb, po)
                                    };
                                    let Some((ib, io)) = Self::upload_dynamic_buf(
                                        self.device,
                                        ctx,
                                        &mut self.inline_idx_ib,
                                        idx_bytes,
                                    ) else {
                                        return false;
                                    };
                                    (pb, po, ub, uo, ib, io, idx_count_u32)
                                }
                            };

                        let (tex_srv, samp0) = if texture_id != 0 {
                            let Some(te) = self.textures.get(&texture_id) else { continue };
                            (te.srv, self.sampler_for(te, nearest_mag))
                        } else {
                            (self.dummy_srv, self.samplers[0])
                        };

                        let mask_srv = if !matches!(mask, MaskSampling::None)
                            && !matches!(active_pass, PassTarget::Mask)
                        {
                            self.mask_offscreen
                                .as_ref()
                                .map_or(self.dummy_srv, |m| m.srv)
                        } else {
                            self.dummy_srv
                        };

                        let (shader_kind, solid_rgba, surf_srv, flip_y, h0, h1, h2) = match shader {
                            MeshShaderMode::Textured => (
                                0,
                                [0.0; 4],
                                self.dummy_srv,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::SolidColor(rgba) => (
                                1,
                                rgba,
                                self.dummy_srv,
                                0,
                                [0.0; 4],
                                [0.0; 4],
                                [0.0; 4],
                            ),
                            MeshShaderMode::MaskAlpha => (
                                2,
                                [0.0; 4],
                                self.dummy_srv,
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
                                let Some(surf_id) = u32::try_from(surface_tex).ok() else {
                                    continue;
                                };
                                let Some(se) = self.textures.get(&surf_id) else {
                                    continue;
                                };
                                (
                                    3,
                                    [0.0; 4],
                                    se.srv,
                                    if flip_y { 1 } else { 0 },
                                    [homography_inv[0], homography_inv[1], homography_inv[2], 0.0],
                                    [homography_inv[3], homography_inv[4], homography_inv[5], 0.0],
                                    [homography_inv[6], homography_inv[7], homography_inv[8], 0.0],
                                )
                            }
                        };

                        let (st_idx, st_ref) = if active_dsv.is_null() {
                            (0usize, 0u32)
                        } else {
                            match stencil {
                                StencilMode::Disabled => (0, 0),
                                StencilMode::WriteOne => (1, 1),
                                StencilMode::TestEqualOne => (2, 1),
                            }
                        };
                        let blend_idx = match blend {
                            HwBlend::SourceOver => 1usize,
                            HwBlend::CubismAdd => 2,
                            HwBlend::CubismMultiply => 3,
                        };
                        let cull_idx = match cull {
                            CullMode::None => 0usize,
                            CullMode::BackCcwFront => 1,
                            CullMode::FrontCwFront => 2,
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
                        if !self.update_cb(&uni) {
                            return false;
                        }

                        let sc = rect_to_d3d11(scissor);
                        rs_set_sc(ctx, 1, &sc);
                        rs_set_state(ctx, self.rs_states[cull_idx][usize::from(active_msaa)]);
                        om_set_blend(
                            ctx,
                            self.blend_states[blend_idx][usize::from(color_write)],
                            &blend_factor,
                            0xffffffff,
                        );
                        om_set_ds(ctx, self.ds_states[st_idx], st_ref);
                        ia_set_il(ctx, self.il_mesh);
                        ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        vs_set_shader(ctx, self.vs_mesh, ptr::null(), 0);
                        ps_set_shader(ctx, self.ps_mesh, ptr::null(), 0);
                        let srvs = [tex_srv, mask_srv, surf_srv];
                        ps_set_srvs(ctx, 0, 3, srvs.as_ptr());
                        let samps = [samp0, linear_samp];
                        ps_set_samplers(ctx, 0, 2, samps.as_ptr());
                        let vbs = [pos_buf, uv_buf];
                        let strides = [8u32, 8u32];
                        let offsets = [pos_off, uv_off];
                        ia_set_vb(ctx, 0, 2, vbs.as_ptr(), strides.as_ptr(), offsets.as_ptr());
                        ia_set_ib(ctx, idx_buf, DXGI_FORMAT_R32_UINT, idx_off);
                        draw_indexed(ctx, idx_count, 0, 0);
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
                        // Validate destination (including self-composite guard) BEFORE ensuring
                        // snapshot or unbinding RTVs/SRVs.
                        match dst {
                            PassTarget::Root => {}
                            PassTarget::Layer(d) => {
                                if d == src_depth || d as usize >= self.layers.len() {
                                    continue;
                                }
                            }
                            PassTarget::Mask => continue,
                        }
                        if !self.ensure_snapshot(draw_w, draw_h) {
                            return false;
                        }

                        // Unbind RTVs and SRVs before copying/resolving into `snapshot_tex`.
                        ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());
                        om_set_rt(ctx, 0, ptr::null(), ptr::null_mut());

                        match dst {
                            PassTarget::Root if target.effective_samples > 1 => {
                                resolve_sub(
                                    ctx,
                                    target.resolve_tex,
                                    0,
                                    target.msaa_tex,
                                    0,
                                    DXGI_FORMAT_B8G8R8A8_UNORM,
                                );
                                let max_w = target.capacity_width.min(self.snapshot_w);
                                let max_h = target.capacity_height.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    let bx = D3D11_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_sub(
                                        ctx,
                                        self.snapshot_tex,
                                        0,
                                        left,
                                        top,
                                        0,
                                        target.resolve_tex,
                                        0,
                                        &bx,
                                    );
                                }
                            }
                            PassTarget::Root => {
                                let src_tex = if target.effective_scale > 1 {
                                    target.ssaa_tex
                                } else {
                                    target.resolve_tex
                                };
                                let max_w = (target.capacity_width * scale).min(self.snapshot_w);
                                let max_h = (target.capacity_height * scale).min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    let bx = D3D11_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_sub(
                                        ctx,
                                        self.snapshot_tex,
                                        0,
                                        left,
                                        top,
                                        0,
                                        src_tex,
                                        0,
                                        &bx,
                                    );
                                }
                            }
                            PassTarget::Layer(d) => {
                                let max_w = self.layers[d as usize].width.min(self.snapshot_w);
                                let max_h = self.layers[d as usize].height.min(self.snapshot_h);
                                let left = scissor[0].min(max_w);
                                let top = scissor[1].min(max_h);
                                let right = scissor[0].saturating_add(scissor[2]).min(max_w);
                                let bottom = scissor[1].saturating_add(scissor[3]).min(max_h);
                                if left < right && top < bottom {
                                    let bx = D3D11_BOX {
                                        left,
                                        top,
                                        front: 0,
                                        right,
                                        bottom,
                                        back: 1,
                                    };
                                    copy_sub(
                                        ctx,
                                        self.snapshot_tex,
                                        0,
                                        left,
                                        top,
                                        0,
                                        self.layers[d as usize].color_tex,
                                        0,
                                        &bx,
                                    );
                                }
                            }
                            PassTarget::Mask => unreachable!(),
                        }

                        active_pass = dst;
                        let Some((_, dsv, msaa)) = bind_pass(self, dst) else {
                            return false;
                        };
                        active_msaa = msaa;
                        active_dsv = dsv;

                        let src_srv = self.layers[src_depth as usize].srv;
                        let mask_srv = if matches!(mask, MaskSampling::None) {
                            self.dummy_srv
                        } else {
                            self.mask_offscreen
                                .as_ref()
                                .map_or(self.dummy_srv, |m| m.srv)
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
                        if !self.update_cb(&uni) {
                            return false;
                        }

                        let sc = rect_to_d3d11(scissor);
                        rs_set_sc(ctx, 1, &sc);
                        rs_set_state(ctx, self.rs_states[0][usize::from(active_msaa)]);
                        om_set_blend(ctx, self.blend_states[0][1], &blend_factor, 0xffffffff);
                        om_set_ds(ctx, self.ds_states[0], 0);
                        ia_set_il(ctx, ptr::null_mut());
                        ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                        vs_set_shader(ctx, self.vs_full, ptr::null(), 0);
                        ps_set_shader(ctx, self.ps_comp, ptr::null(), 0);
                        let srvs = [src_srv, self.snapshot_srv, mask_srv];
                        ps_set_srvs(ctx, 0, 3, srvs.as_ptr());
                        let samps = [linear_samp, linear_samp];
                        ps_set_samplers(ctx, 0, 2, samps.as_ptr());
                        draw(ctx, 3, 0);
                    }
                }
            }

            let _ = active_pass;

            // Unbind RTVs & SRVs before final resolve/downsample (state guard restores host state).
            ps_set_srvs(ctx, 0, 3, null_srvs.as_ptr());
            om_set_rt(ctx, 0, ptr::null(), ptr::null_mut());

            if target.effective_samples > 1 && !target.msaa_tex.is_null() {
                resolve_sub(
                    ctx,
                    target.resolve_tex,
                    0,
                    target.msaa_tex,
                    0,
                    DXGI_FORMAT_B8G8R8A8_UNORM,
                );
            } else if scale == 2
                && !target.ssaa_tex.is_null()
                && !target.ssaa_srv.is_null()
                && !target.resolve_rtv.is_null()
            {
                let rtv = target.resolve_rtv;
                om_set_rt(ctx, 1, &rtv, ptr::null_mut());
                clear_rtv(ctx, rtv, &zero_rgba);
                let out_w = width;
                let out_h = height;
                let ds_vp = D3D11_VIEWPORT {
                    TopLeftX: 0.0,
                    TopLeftY: 0.0,
                    Width: out_w as f32,
                    Height: out_h as f32,
                    MinDepth: 0.0,
                    MaxDepth: 1.0,
                };
                let ds_sc = rect_to_d3d11([0, 0, out_w, out_h]);
                rs_set_vp(ctx, 1, &ds_vp);
                rs_set_sc(ctx, 1, &ds_sc);
                rs_set_state(ctx, self.rs_states[0][0]);
                om_set_blend(ctx, self.blend_states[0][1], &blend_factor, 0xffffffff);
                om_set_ds(ctx, self.ds_states[0], 0);
                ia_set_il(ctx, ptr::null_mut());
                ia_set_topo(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
                vs_set_shader(ctx, self.vs_full, ptr::null(), 0);
                ps_set_shader(ctx, self.ps_down, ptr::null(), 0);
                let uni = DownsampleUniforms {
                    inv_src_size: [
                        1.0 / (target.capacity_width * 2) as f32,
                        1.0 / (target.capacity_height * 2) as f32,
                    ],
                    _pad: [0.0; 2],
                };
                if !self.update_cb(&uni) {
                    return false;
                }
                let srvs = [target.ssaa_srv, self.dummy_srv, self.dummy_srv];
                ps_set_srvs(ctx, 0, 3, srvs.as_ptr());
                let samps = [linear_samp, linear_samp];
                ps_set_samplers(ctx, 0, 2, samps.as_ptr());
                draw(ctx, 3, 0);
            }

            !self.is_device_removed()
        }
    }
}
