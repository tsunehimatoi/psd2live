//! Backend-agnostic `GpuEngine` frame lowering for evaluated rigs and binary canvas scenes.

use super::types::{
    build_mip_pyramid_into, contains_rect, convert_to_bgra8_premul, cull_for_transform,
    decode_scene_commands, hw_blend_for, intersect_rect, is_fixed_function,
    project_bounds_to_scissor, sanitize_alpha_mode, sanitize_color_mode, scene_map, union_rect,
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, RigView, SceneCmd, StencilMode, TriSource, FILTER_TRILINEAR, GROUP_FLAG_INVERT_MASK,
    LEAF_FLAG_CULL_BACKFACES, LEAF_FLAG_INVERT_MASK, LEAF_FLAG_NEAREST_MAG, PIXEL_BGRA8_PREMUL,
    PIXEL_RGBA8_STRAIGHT, QUAD_FLAG_NEAREST_MAG,
};
use crate::eval::{render_group_part, RENDER_END_GROUP};
use crate::ffi::Handle;
use crate::render::Affine;
use crate::rig::TextureKind;
use std::collections::HashMap;

pub(crate) struct GpuEngine<B: GpuBackend> {
    pub backend: B,
    pixel_scratch: Vec<u8>,
    mip_arena: Vec<u8>,
    mip_ranges: Vec<(u32, u32, usize, usize)>,
    mesh_bounds: HashMap<u32, [f32; 4]>,
    pub(super) frame_scratch: FrameScratch,
    pub(super) ops: Vec<LowOp>,
    group_ends: Vec<usize>,
    group_stack: Vec<usize>,
    last_mask_key: Vec<(u32, u32)>,
    /// Scissor of the pass that drew `last_mask_key`; the mask target holds that mask only inside it.
    last_mask_scissor: [u32; 4],
    /// Optional cache of embedded PNG textures lazily uploaded when `page_textures` is NULL in `draw_rig`.
    embedded_rig_textures: HashMap<(u64, usize), (u32, std::sync::Weak<crate::ffi::Model>)>,
}

impl<B: GpuBackend> GpuEngine<B> {
    pub fn new(backend: B) -> Self {
        Self {
            backend,
            pixel_scratch: Vec::new(),
            mip_arena: Vec::new(),
            mip_ranges: Vec::new(),
            mesh_bounds: HashMap::new(),
            frame_scratch: FrameScratch::default(),
            ops: Vec::new(),
            group_ends: Vec::new(),
            group_stack: Vec::new(),
            last_mask_key: Vec::new(),
            last_mask_scissor: [0; 4],
            embedded_rig_textures: HashMap::new(),
        }
    }

    pub fn upload_texture(
        &mut self,
        pixels: Option<&[u8]>,
        width: u32,
        height: u32,
        format: i32,
        mipmaps: bool,
        filtering: i32,
    ) -> Option<u32> {
        if width == 0 || height == 0 {
            return None;
        }
        let pixel_count = (width as usize).checked_mul(height as usize)?;
        let byte_len = pixel_count.checked_mul(4)?;
        if let Some(px) = pixels {
            if px.len() < byte_len {
                return None;
            }
            // Convert Level 0 to BGRA8 premul (zero-copy borrow when already PIXEL_BGRA8_PREMUL!).
            let l0_is_borrowed = format == PIXEL_BGRA8_PREMUL;
            if !l0_is_borrowed {
                let _ = convert_to_bgra8_premul(px, pixel_count, format, &mut self.pixel_scratch);
            }
            let l0_slice: &[u8] = if l0_is_borrowed {
                &px[..byte_len]
            } else {
                &self.pixel_scratch[..byte_len]
            };

            if mipmaps && (width > 1 || height > 1) {
                build_mip_pyramid_into(
                    l0_slice,
                    width,
                    height,
                    &mut self.mip_arena,
                    &mut self.mip_ranges,
                );
                let mut mips = Vec::with_capacity(1 + self.mip_ranges.len());
                mips.push(MipLevel {
                    width,
                    height,
                    bgra_premul: l0_slice,
                });
                for &(mw, mh, off, len) in &self.mip_ranges {
                    mips.push(MipLevel {
                        width: mw,
                        height: mh,
                        bgra_premul: &self.mip_arena[off..off + len],
                    });
                }
                self.backend.upload_texture(&mips, filtering)
            } else {
                let mips = [MipLevel {
                    width,
                    height,
                    bgra_premul: l0_slice,
                }];
                self.backend.upload_texture(&mips, filtering)
            }
        } else {
            self.pixel_scratch.clear();
            self.pixel_scratch.resize(byte_len, 0);
            let mips = [MipLevel {
                width,
                height,
                bgra_premul: &self.pixel_scratch[..byte_len],
            }];
            self.backend.upload_texture(&mips, filtering)
        }
    }

    pub fn update_texture(
        &mut self,
        tex_id: u32,
        x: u32,
        y: u32,
        w: u32,
        h: u32,
        pixels: &[u8],
        format: i32,
    ) -> bool {
        if w == 0 || h == 0 {
            return false;
        }
        let Some(pixel_count) = (w as usize).checked_mul(h as usize) else { return false };
        let Some(byte_len) = pixel_count.checked_mul(4) else { return false };
        if pixels.len() < byte_len {
            return false;
        }
        let bgra = convert_to_bgra8_premul(pixels, pixel_count, format, &mut self.pixel_scratch);
        self.backend.update_texture(tex_id, x, y, w, h, bgra)
    }

    pub fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool {
        if let Some(p) = positions {
            if p.len() >= 2 {
                let mut min_x = f32::INFINITY;
                let mut min_y = f32::INFINITY;
                let mut max_x = f32::NEG_INFINITY;
                let mut max_y = f32::NEG_INFINITY;
                for xy in p.chunks_exact(2) {
                    min_x = min_x.min(xy[0]);
                    max_x = max_x.max(xy[0]);
                    min_y = min_y.min(xy[1]);
                    max_y = max_y.max(xy[1]);
                }
                self.mesh_bounds
                    .insert(mesh_id, [min_x, min_y, max_x, max_y]);
            } else {
                self.mesh_bounds.remove(&mesh_id);
            }
        }
        self.backend.sync_mesh(mesh_id, positions, uvs, indices)
    }

    pub fn free_mesh(&mut self, mesh_id: u32) {
        self.mesh_bounds.remove(&mesh_id);
        self.backend.free_mesh(mesh_id);
    }

    /// Pathway A: Zero-copy direct GPU rendering of an evaluated `P2lRig` (`ffi::Handle`); `map` takes canvas pixels to
    /// image pixels, `width` x `height` of them.
    #[allow(clippy::too_many_arguments)]
    pub fn draw_rig(
        &mut self,
        target: &mut B::Target,
        target_scale: u32,
        handle: &Handle,
        page_textures: &[u32],
        width: u32,
        height: u32,
        map: Affine,
    ) -> bool {
        let ssaa = target_scale.max(1);
        let (Some(draw_w), Some(draw_h)) =
            (width.max(1).checked_mul(ssaa), height.max(1).checked_mul(ssaa))
        else {
            return false;
        };
        let full_scissor = [0, 0, draw_w, draw_h];
        let view = RigView::new(map, ssaa as f32);

        // Reclaim cached embedded textures whose owning `Model` has been dropped.
        let mut stale_tids: Vec<u32> = Vec::new();
        self.embedded_rig_textures.retain(|_, (tid, weak)| {
            if weak.strong_count() == 0 {
                stale_tids.push(*tid);
                false
            } else {
                true
            }
        });
        for tid in stale_tids {
            self.backend.free_texture(tid);
        }

        // Resolve page texture IDs (either caller-supplied `page_textures` or lazy embedded PNG uploads).
        let model_key = handle.model.id;
        let tex_count = handle.model.rig.textures.len();
        let mut resolved_pages = vec![0u32; tex_count];
        let mut transient_override_tids: Vec<u32> = Vec::new();
        for (page, slot) in resolved_pages.iter_mut().enumerate() {
            if let Some(&tid) = page_textures.get(page) {
                if tid != 0 {
                    *slot = tid;
                    continue;
                }
            }
            if let Some(host_img) = handle.textures.get(page).and_then(|t| t.as_ref()) {
                // Transient host override texture via `p2l_render_texture`; freed after frame execution.
                if let Some(tid) = self.upload_texture(
                    Some(&host_img.rgba),
                    host_img.width,
                    host_img.height,
                    PIXEL_RGBA8_STRAIGHT,
                    true,
                    FILTER_TRILINEAR,
                ) {
                    transient_override_tids.push(tid);
                    *slot = tid;
                    continue;
                }
            }
            if let Some(&(cached, _)) = self.embedded_rig_textures.get(&(model_key, page)) {
                *slot = cached;
                continue;
            }
            if let Some(tex) = handle.model.rig.textures.get(page) {
                if tex.kind == TextureKind::Png && !tex.data.is_empty() {
                    if let Some(decoded_lock) = handle.model.decoded.get(page) {
                        if let Some(img) = decoded_lock
                            .get_or_init(|| crate::png::decode(&tex.data))
                            .as_ref()
                        {
                            if let Some(tid) = self.upload_texture(
                                Some(&img.rgba),
                                img.width,
                                img.height,
                                PIXEL_RGBA8_STRAIGHT,
                                true,
                                FILTER_TRILINEAR,
                            ) {
                                self.embedded_rig_textures.insert(
                                    (model_key, page),
                                    (tid, std::sync::Arc::downgrade(&handle.model)),
                                );
                                *slot = tid;
                            }
                        }
                    }
                }
            }
        }

        self.frame_scratch.clear();
        self.ops.clear();
        self.last_mask_key.clear();

        let cmds = &handle.render_commands;
        self.group_ends.clear();
        self.group_ends.resize(cmds.len(), 0);
        self.group_stack.clear();
        for (i, &cmd) in cmds.iter().enumerate() {
            if render_group_part(cmd).is_some() {
                self.group_stack.push(i);
            } else if cmd == RENDER_END_GROUP {
                if let Some(open) = self.group_stack.pop() {
                    self.group_ends[open] = i;
                }
            }
        }
        while let Some(open) = self.group_stack.pop() {
            self.group_ends[open] = cmds.len();
        }

        self.ops.push(LowOp::BeginPass {
            pass: PassTarget::Root,
            clear_color: Some(full_scissor),
            clear_stencil: true,
        });

        let group_ends_snapshot = self.group_ends.clone();
        self.lower_rig_span(
            handle,
            &resolved_pages,
            cmds,
            &group_ends_snapshot,
            0,
            cmds.len(),
            PassTarget::Root,
            0,
            full_scissor,
            &view,
            draw_w,
            draw_h,
        );

        let ok = self.backend.execute_frame(
            target,
            width.max(1),
            height.max(1),
            &self.frame_scratch,
            &self.ops,
        );
        for tid in transient_override_tids {
            self.backend.free_texture(tid);
        }
        ok
    }

    #[allow(clippy::too_many_arguments)]
    fn lower_rig_span(
        &mut self,
        handle: &Handle,
        pages: &[u32],
        cmds: &[i32],
        ends: &[usize],
        from: usize,
        to: usize,
        surface: PassTarget,
        depth: u32,
        active_scissor: [u32; 4],
        view: &RigView,
        draw_w: u32,
        draw_h: u32,
    ) {
        let mut i = from;
        while i < to {
            let cmd = cmds[i];
            if cmd >= 0 {
                self.lower_rig_mesh(
                    handle,
                    pages,
                    cmd as usize,
                    surface,
                    depth,
                    active_scissor,
                    view,
                    draw_w,
                    draw_h,
                );
                i += 1;
            } else if let Some(part) = render_group_part(cmd) {
                let end = ends[i];
                self.lower_rig_group(
                    handle,
                    pages,
                    part,
                    cmds,
                    ends,
                    i + 1,
                    end,
                    surface,
                    depth,
                    active_scissor,
                    view,
                    draw_w,
                    draw_h,
                );
                i = end + 1;
            } else {
                i += 1;
            }
        }
    }

    fn rig_span_scissor(
        handle: &Handle,
        cmds: &[i32],
        from: usize,
        to: usize,
        view: &RigView,
        draw_w: u32,
        draw_h: u32,
    ) -> Option<[u32; 4]> {
        let mut acc = None;
        for &cmd in &cmds[from..to] {
            if cmd >= 0 {
                let m = cmd as usize;
                let opacity = handle.evaluator.pose.opacity.get(m).copied().unwrap_or(0.0);
                if opacity > 0.0 {
                    if let Some(b) = crate::hit::mesh_bounds_for(&handle.model.rig, &handle.evaluator.pose, m) {
                        acc = union_rect(acc, project_bounds_to_scissor(b, view.map, draw_w, draw_h));
                    }
                }
            }
        }
        acc
    }

    fn rig_group_draws_in_place(
        handle: &Handle,
        blend: u8,
        alpha_blend: u8,
        masked: bool,
        opacity: f32,
        multiply: [f32; 3],
        screen: [f32; 3],
        cmds: &[i32],
        ends: &[usize],
        from: usize,
        to: usize,
    ) -> bool {
        if blend != 0 || alpha_blend != 0 || masked || opacity < 0.9999 {
            return false;
        }
        if multiply != [1.0, 1.0, 1.0] || screen != [0.0, 0.0, 0.0] {
            return false;
        }
        let mut i = from;
        while i < to {
            let cmd = cmds[i];
            if cmd >= 0 {
                if let Some(m) = handle.model.rig.meshes.get(cmd as usize) {
                    if m.blend != 0 || m.alpha_blend != 0 {
                        return false;
                    }
                }
                i += 1;
            } else if let Some(part) = render_group_part(cmd) {
                if let Some(g) = handle.model.groups.get(part) {
                    if sanitize_color_mode(g.blend) != 0 || sanitize_alpha_mode(g.alpha_blend) != 0
                    {
                        return false;
                    }
                }
                i = ends[i] + 1;
            } else {
                i += 1;
            }
        }
        true
    }

    #[allow(clippy::too_many_arguments)]
    fn emit_rig_mask_pass(
        &mut self,
        handle: &Handle,
        pages: &[u32],
        mask_meshes: &[u32],
        return_pass: PassTarget,
        scissor: [u32; 4],
        view: &RigView,
    ) -> bool {
        let mut key = Vec::with_capacity(mask_meshes.len());
        for &mid in mask_meshes {
            let m = mid as usize;
            let Some(mesh) = handle.model.rig.meshes.get(m) else { continue };
            if !handle.evaluator.pose.mesh_is_active(m) {
                continue;
            }
            let Ok(page) = usize::try_from(mesh.page) else { continue };
            let tid = pages.get(page).copied().unwrap_or(0);
            if tid != 0 {
                key.push((mid, tid));
            }
        }
        if self.last_mask_key == key
            && !key.is_empty()
            && contains_rect(self.last_mask_scissor, scissor)
        {
            return true;
        }
        self.ops.push(LowOp::BeginPass {
            pass: PassTarget::Mask,
            clear_color: Some(scissor),
            clear_stencil: false,
        });
        for &(mid, tid) in &key {
            let m = mid as usize;
            let Some(mesh) = handle.model.rig.meshes.get(m) else { continue };
            let Some(g) = mesh.geometry.as_ref() else { continue };
            let pos = handle.evaluator.pose.vertices_for(&handle.model.rig, m);
            if g.indices.is_empty() || pos.is_empty() {
                continue;
            }
            let (po, pl) = self.frame_scratch.push_positions(pos, view);
            let (uo, ul) = self.frame_scratch.push_floats(&g.uvs);
            let (io, il) = self.frame_scratch.push_indices(&g.indices);
            self.ops.push(LowOp::DrawTriangles {
                source: TriSource::Inline {
                    pos_offset: po,
                    pos_len: pl,
                    uv_offset: uo,
                    uv_len: ul,
                    idx_offset: io,
                    idx_len: il,
                },
                transform: view.backend_transform,
                texture_id: tid,
                shader: MeshShaderMode::MaskAlpha,
                blend: HwBlend::SourceOver,
                multiply: [1.0; 3],
                screen: [0.0; 3],
                opacity: 1.0,
                mask: MaskSampling::None,
                cull: cull_for_transform(mesh.culling, view.map),
                nearest_mag: false,
                stencil: StencilMode::Disabled,
                color_write: true,
                scissor,
            });
        }
        self.last_mask_key = key;
        self.last_mask_scissor = scissor;
        self.ops.push(LowOp::BeginPass {
            pass: return_pass,
            clear_color: None,
            clear_stencil: false,
        });
        true
    }

    #[allow(clippy::too_many_arguments)]
    fn lower_rig_mesh(
        &mut self,
        handle: &Handle,
        pages: &[u32],
        m: usize,
        surface: PassTarget,
        depth: u32,
        active_scissor: [u32; 4],
        view: &RigView,
        draw_w: u32,
        draw_h: u32,
    ) {
        let Some(mesh) = handle.model.rig.meshes.get(m) else { return };
        let opacity = handle
            .evaluator
            .pose
            .opacity
            .get(m)
            .copied()
            .unwrap_or(0.0)
            .clamp(0.0, 1.0);
        if opacity <= 0.0 {
            return;
        }
        let Some(g) = mesh.geometry.as_ref() else {
            return;
        };
        let pos = handle.evaluator.pose.vertices_for(&handle.model.rig, m);
        if g.indices.is_empty() || pos.is_empty() {
            return;
        }
        let Ok(page) = usize::try_from(mesh.page) else { return };
        let tid = pages.get(page).copied().unwrap_or(0);
        if tid == 0 {
            return;
        }
        let Some(bounds) = crate::hit::mesh_bounds_for(&handle.model.rig, &handle.evaluator.pose, m) else { return };
        let Some(mesh_sc) = project_bounds_to_scissor(bounds, view.map, draw_w, draw_h) else {
            return;
        };
        let Some(scissor) = intersect_rect(mesh_sc, active_scissor) else { return };

        let color_mode = sanitize_color_mode(mesh.blend as i32);
        let alpha_mode = sanitize_alpha_mode(mesh.alpha_blend as i32);
        let multiply = handle
            .evaluator
            .pose
            .multiply
            .get(m)
            .copied()
            .unwrap_or([1.0, 1.0, 1.0]);
        let screen = handle
            .evaluator
            .pose
            .screen
            .get(m)
            .copied()
            .unwrap_or([0.0, 0.0, 0.0]);

        // Check for optional bound dynamic surface (`SURF` chunk).
        let shader = handle
            .model
            .mesh_surface
            .get(m)
            .copied()
            .filter(|&si| si >= 0)
            .and_then(|si| {
                let sb = handle.surface_bindings.get(si as usize)?;
                if sb.native_handle == 0 {
                    return None;
                }
                let surf = handle.model.rig.extensions.surfaces.get(si as usize)?;
                let mut corners = crate::surface::surface_canvas_corners(
                    &handle.model.rig,
                    &handle.evaluator.pose,
                    surf,
                )?;
                // Shaders look the texture up by the vertex positions they are given.
                if view.places_vertices {
                    view.map.apply_all(corners.as_flattened_mut());
                }
                let mat = crate::surface::unit_square_to_quad_homography(corners)?;
                let inv = crate::surface::invert_mat3(mat)?;
                Some(MeshShaderMode::DynamicSurface {
                    surface_tex: sb.native_handle,
                    homography_inv: inv,
                    flip_y: sb.flip_y,
                })
            })
            .unwrap_or(MeshShaderMode::Textured);

        let mask_ids: Vec<u32> = mesh.masked_by.iter().map(|&id| id as u32).collect();
        let mask_sampling = if mask_ids.is_empty() {
            MaskSampling::None
        } else if mesh.invert_mask {
            MaskSampling::Inverted
        } else {
            MaskSampling::Normal
        };

        let (po, pl) = self.frame_scratch.push_positions(pos, view);
        let (uo, ul) = self.frame_scratch.push_floats(&g.uvs);
        let (io, il) = self.frame_scratch.push_indices(&g.indices);
        let tri_src = TriSource::Inline {
            pos_offset: po,
            pos_len: pl,
            uv_offset: uo,
            uv_len: ul,
            idx_offset: io,
            idx_len: il,
        };

        if is_fixed_function(color_mode, alpha_mode) {
            if !mask_ids.is_empty() {
                self.emit_rig_mask_pass(handle, pages, &mask_ids, surface, scissor, view);
            }
            self.ops.push(LowOp::DrawTriangles {
                source: tri_src,
                transform: view.backend_transform,
                texture_id: tid,
                shader,
                blend: hw_blend_for(color_mode),
                multiply,
                screen,
                opacity,
                mask: mask_sampling,
                cull: cull_for_transform(mesh.culling, view.map),
                nearest_mag: false,
                stencil: StencilMode::Disabled,
                color_write: true,
                scissor,
            });
        } else {
            if !mask_ids.is_empty() {
                self.emit_rig_mask_pass(
                    handle,
                    pages,
                    &mask_ids,
                    PassTarget::Layer(depth),
                    scissor,
                    view,
                );
                // Clear `Layer(depth)` within `scissor` right after mask pass.
                self.ops.push(LowOp::BeginPass {
                    pass: PassTarget::Layer(depth),
                    clear_color: Some(scissor),
                    clear_stencil: false,
                });
            } else {
                self.ops.push(LowOp::BeginPass {
                    pass: PassTarget::Layer(depth),
                    clear_color: Some(scissor),
                    clear_stencil: false,
                });
            }
            self.ops.push(LowOp::DrawTriangles {
                source: tri_src,
                transform: view.backend_transform,
                texture_id: tid,
                shader,
                blend: HwBlend::SourceOver,
                multiply,
                screen,
                opacity,
                mask: mask_sampling,
                cull: cull_for_transform(mesh.culling, view.map),
                nearest_mag: false,
                stencil: StencilMode::Disabled,
                color_write: true,
                scissor,
            });
            self.ops.push(LowOp::CompositeLayer {
                src_depth: depth,
                dst: surface,
                scissor,
                color_mode,
                alpha_mode,
                opacity: 1.0,
                multiply: [1.0, 1.0, 1.0],
                screen: [0.0, 0.0, 0.0],
                mask: MaskSampling::None,
            });
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn lower_rig_group(
        &mut self,
        handle: &Handle,
        pages: &[u32],
        part: usize,
        cmds: &[i32],
        ends: &[usize],
        from: usize,
        to: usize,
        surface: PassTarget,
        depth: u32,
        active_scissor: [u32; 4],
        view: &RigView,
        draw_w: u32,
        draw_h: u32,
    ) {
        let Some(group) = handle.model.groups.get(part) else {
            self.lower_rig_span(
                handle,
                pages,
                cmds,
                ends,
                from,
                to,
                surface,
                depth,
                active_scissor,
                view,
                draw_w,
                draw_h,
            );
            return;
        };
        let pose = &handle.evaluator.pose;
        let opacity = pose.part_opacity.get(part).copied().unwrap_or(1.0);
        if opacity <= 0.0 {
            return;
        }
        let multiply = pose
            .part_multiply
            .get(part)
            .copied()
            .unwrap_or([1.0, 1.0, 1.0]);
        let screen = pose
            .part_screen
            .get(part)
            .copied()
            .unwrap_or([0.0, 0.0, 0.0]);
        let color_mode = sanitize_color_mode(group.blend);
        let alpha_mode = sanitize_alpha_mode(group.alpha_blend);

        if Self::rig_group_draws_in_place(
            handle,
            color_mode,
            alpha_mode,
            !group.masks.is_empty(),
            opacity,
            multiply,
            screen,
            cmds,
            ends,
            from,
            to,
        ) {
            self.lower_rig_span(
                handle,
                pages,
                cmds,
                ends,
                from,
                to,
                surface,
                depth,
                active_scissor,
                view,
                draw_w,
                draw_h,
            );
            return;
        }

        let Some(raw_sc) =
            Self::rig_span_scissor(handle, cmds, from, to, view, draw_w, draw_h)
        else {
            return;
        };
        let Some(scissor) = intersect_rect(raw_sc, active_scissor) else { return };

        self.ops.push(LowOp::BeginPass {
            pass: PassTarget::Layer(depth),
            clear_color: Some(scissor),
            clear_stencil: false,
        });
        self.lower_rig_span(
            handle,
            pages,
            cmds,
            ends,
            from,
            to,
            PassTarget::Layer(depth),
            depth + 1,
            scissor,
            view,
            draw_w,
            draw_h,
        );

        let mask_sampling = if group.masks.is_empty() {
            MaskSampling::None
        } else {
            self.emit_rig_mask_pass(
                handle,
                pages,
                &group.masks,
                PassTarget::Layer(depth),
                scissor,
                view,
            );
            if group.invert_mask {
                MaskSampling::Inverted
            } else {
                MaskSampling::Normal
            }
        };

        self.ops.push(LowOp::CompositeLayer {
            src_depth: depth,
            dst: surface,
            scissor,
            color_mode,
            alpha_mode,
            opacity: opacity.clamp(0.0, 1.0),
            multiply,
            screen,
            mask: mask_sampling,
        });
    }

    /// Pathway B: Decodes and renders a 32-bit word-aligned `CanvasScene` / `AtlasScene` binary command stream.
    pub fn draw_canvas_scene(
        &mut self,
        target: &mut B::Target,
        target_scale: u32,
        width: u32,
        height: u32,
        pixel_transform_4: [f32; 4],
        commands_words: &[u32],
    ) -> bool {
        let ssaa = target_scale.max(1);
        let draw_w = width.max(1) * ssaa;
        let draw_h = height.max(1) * ssaa;
        let full_scissor = [0, 0, draw_w, draw_h];
        let s_f = ssaa as f32;
        let view_tr = [
            pixel_transform_4[0] * s_f,
            pixel_transform_4[1] * s_f,
            pixel_transform_4[2] * s_f,
            pixel_transform_4[3] * s_f,
        ];

        let Some(decoded) = decode_scene_commands(commands_words) else {
            return false;
        };

        self.frame_scratch.clear();
        self.ops.clear();
        self.last_mask_key.clear();

        self.ops.push(LowOp::BeginPass {
            pass: PassTarget::Root,
            clear_color: Some(full_scissor),
            clear_stencil: true,
        });

        // Precompute matching `CMD_END_GROUP` index for every `CMD_BEGIN_GROUP`.
        let mut group_ends = vec![decoded.len(); decoded.len()];
        let mut stack = Vec::new();
        for (idx, cmd) in decoded.iter().enumerate() {
            match cmd {
                SceneCmd::BeginGroup { .. } => stack.push(idx),
                SceneCmd::EndGroup => {
                    if let Some(open) = stack.pop() {
                        group_ends[open] = idx;
                    }
                }
                _ => {}
            }
        }

        self.lower_scene_span(
            &decoded,
            &group_ends,
            0,
            decoded.len(),
            PassTarget::Root,
            0,
            full_scissor,
            view_tr,
            draw_w,
            draw_h,
        );

        self.backend.execute_frame(
            target,
            width.max(1),
            height.max(1),
            &self.frame_scratch,
            &self.ops,
        )
    }

    fn scene_span_scissor(
        &self,
        cmds: &[SceneCmd<'_>],
        from: usize,
        to: usize,
        view_tr: [f32; 4],
        draw_w: u32,
        draw_h: u32,
    ) -> Option<[u32; 4]> {
        let mut acc = None;
        for cmd in &cmds[from..to] {
            if let SceneCmd::DrawLeaf { mesh_id, opacity, .. } = *cmd {
                if opacity > 0.0 {
                    if let Some(&b) = self.mesh_bounds.get(&mesh_id) {
                        acc = union_rect(acc, project_bounds_to_scissor(b, scene_map(view_tr), draw_w, draw_h));
                    } else {
                        return Some([0, 0, draw_w, draw_h]);
                    }
                }
            }
        }
        acc
    }

    fn emit_scene_mask_pass(
        &mut self,
        masks: &[(u32, u32)],
        return_pass: PassTarget,
        scissor: [u32; 4],
        view_tr: [f32; 4],
    ) {
        self.ops.push(LowOp::BeginPass {
            pass: PassTarget::Mask,
            clear_color: Some(scissor),
            clear_stencil: false,
        });
        for &(mask_mesh_id, mask_tex_id) in masks {
            if mask_mesh_id == 0 || mask_tex_id == 0 {
                continue;
            }
            self.ops.push(LowOp::DrawTriangles {
                source: TriSource::CachedMesh(mask_mesh_id),
                transform: view_tr,
                texture_id: mask_tex_id,
                shader: MeshShaderMode::MaskAlpha,
                blend: HwBlend::SourceOver,
                multiply: [1.0; 3],
                screen: [0.0; 3],
                opacity: 1.0,
                mask: MaskSampling::None,
                cull: CullMode::None,
                nearest_mag: false,
                stencil: StencilMode::Disabled,
                color_write: true,
                scissor,
            });
        }
        self.ops.push(LowOp::BeginPass {
            pass: return_pass,
            clear_color: None,
            clear_stencil: false,
        });
    }

    #[allow(clippy::too_many_arguments)]
    fn lower_scene_span(
        &mut self,
        cmds: &[SceneCmd<'_>],
        ends: &[usize],
        from: usize,
        to: usize,
        surface: PassTarget,
        depth: u32,
        active_scissor: [u32; 4],
        view_tr: [f32; 4],
        draw_w: u32,
        draw_h: u32,
    ) {
        let mut i = from;
        while i < to {
            match cmds[i] {
                SceneCmd::DrawLeaf {
                    mesh_id,
                    texture_id,
                    blend_mode,
                    alpha_mode,
                    flags,
                    opacity,
                    multiply,
                    screen,
                    tint,
                    ref masks,
                } => {
                    i += 1;
                    if mesh_id == 0 || texture_id == 0 || opacity <= 0.0 {
                        continue;
                    }
                    let leaf_sc = self
                        .mesh_bounds
                        .get(&mesh_id)
                        .and_then(|&b| project_bounds_to_scissor(b, scene_map(view_tr), draw_w, draw_h))
                        .unwrap_or(active_scissor);
                    let Some(scissor) = intersect_rect(leaf_sc, active_scissor) else {
                        continue;
                    };
                    let color_mode = sanitize_color_mode(blend_mode as i32);
                    let alpha_mode = sanitize_alpha_mode(alpha_mode as i32);
                    let invert_mask = (flags & LEAF_FLAG_INVERT_MASK) != 0;
                    let cull_back = (flags & LEAF_FLAG_CULL_BACKFACES) != 0;
                    let nearest_mag = (flags & LEAF_FLAG_NEAREST_MAG) != 0;
                    let mask_sampling = if masks.is_empty() {
                        MaskSampling::None
                    } else if invert_mask {
                        MaskSampling::Inverted
                    } else {
                        MaskSampling::Normal
                    };

                    if is_fixed_function(color_mode, alpha_mode) {
                        if !masks.is_empty() {
                            self.emit_scene_mask_pass(masks, surface, scissor, view_tr);
                        }
                        self.ops.push(LowOp::DrawTriangles {
                            source: TriSource::CachedMesh(mesh_id),
                            transform: view_tr,
                            texture_id,
                            shader: MeshShaderMode::Textured,
                            blend: hw_blend_for(color_mode),
                            multiply,
                            screen,
                            opacity,
                            mask: mask_sampling,
                            cull: cull_for_transform(cull_back, scene_map(view_tr)),
                            nearest_mag,
                            stencil: StencilMode::Disabled,
                            color_write: true,
                            scissor,
                        });
                        if let Some(tint_rgba) = tint {
                            // Hover wash draws over the mesh; SolidColor ignores maskTex.
                            self.ops.push(LowOp::DrawTriangles {
                                source: TriSource::CachedMesh(mesh_id),
                                transform: view_tr,
                                texture_id: 0,
                                shader: MeshShaderMode::SolidColor(tint_rgba),
                                blend: HwBlend::SourceOver,
                                multiply: [1.0; 3],
                                screen: [0.0; 3],
                                opacity: 1.0,
                                mask: MaskSampling::None,
                                cull: cull_for_transform(cull_back, scene_map(view_tr)),
                                nearest_mag: false,
                                stencil: StencilMode::Disabled,
                                color_write: true,
                                scissor,
                            });
                        }
                    } else {
                        self.ops.push(LowOp::BeginPass {
                            pass: PassTarget::Layer(depth),
                            clear_color: Some(scissor),
                            clear_stencil: false,
                        });
                        self.ops.push(LowOp::DrawTriangles {
                            source: TriSource::CachedMesh(mesh_id),
                            transform: view_tr,
                            texture_id,
                            shader: MeshShaderMode::Textured,
                            blend: HwBlend::SourceOver,
                            multiply,
                            screen,
                            opacity,
                            mask: MaskSampling::None,
                            cull: cull_for_transform(cull_back, scene_map(view_tr)),
                            nearest_mag,
                            stencil: StencilMode::Disabled,
                            color_write: true,
                            scissor,
                        });
                        if let Some(tint_rgba) = tint {
                            self.ops.push(LowOp::DrawTriangles {
                                source: TriSource::CachedMesh(mesh_id),
                                transform: view_tr,
                                texture_id: 0,
                                shader: MeshShaderMode::SolidColor(tint_rgba),
                                blend: HwBlend::SourceOver,
                                multiply: [1.0; 3],
                                screen: [0.0; 3],
                                opacity: 1.0,
                                mask: MaskSampling::None,
                                cull: cull_for_transform(cull_back, scene_map(view_tr)),
                                nearest_mag: false,
                                stencil: StencilMode::Disabled,
                                color_write: true,
                                scissor,
                            });
                        }
                        if !masks.is_empty() {
                            self.emit_scene_mask_pass(
                                masks,
                                PassTarget::Layer(depth),
                                scissor,
                                view_tr,
                            );
                        }
                        self.ops.push(LowOp::CompositeLayer {
                            src_depth: depth,
                            dst: surface,
                            scissor,
                            color_mode,
                            alpha_mode,
                            opacity: 1.0,
                            multiply: [1.0, 1.0, 1.0],
                            screen: [0.0, 0.0, 0.0],
                            mask: mask_sampling,
                        });
                    }
                }
                SceneCmd::BeginGroup {
                    blend_mode,
                    alpha_mode,
                    flags,
                    opacity,
                    multiply,
                    screen,
                    ref masks,
                } => {
                    let end = ends[i];
                    let child_from = i + 1;
                    i = (end + 1).min(to);
                    if opacity <= 0.001 || child_from >= end {
                        continue;
                    }
                    let Some(raw_sc) =
                        self.scene_span_scissor(cmds, child_from, end, view_tr, draw_w, draw_h)
                    else {
                        continue;
                    };
                    let Some(scissor) = intersect_rect(raw_sc, active_scissor) else {
                        continue;
                    };
                    let color_mode = sanitize_color_mode(blend_mode as i32);
                    let alpha_mode = sanitize_alpha_mode(alpha_mode as i32);
                    let invert_mask = (flags & GROUP_FLAG_INVERT_MASK) != 0;

                    self.ops.push(LowOp::BeginPass {
                        pass: PassTarget::Layer(depth),
                        clear_color: Some(scissor),
                        clear_stencil: true,
                    });
                    self.lower_scene_span(
                        cmds,
                        ends,
                        child_from,
                        end,
                        PassTarget::Layer(depth),
                        depth + 1,
                        scissor,
                        view_tr,
                        draw_w,
                        draw_h,
                    );
                    let mask_sampling = if masks.is_empty() {
                        MaskSampling::None
                    } else {
                        self.emit_scene_mask_pass(
                            masks,
                            PassTarget::Layer(depth),
                            scissor,
                            view_tr,
                        );
                        if invert_mask {
                            MaskSampling::Inverted
                        } else {
                            MaskSampling::Normal
                        }
                    };
                    self.ops.push(LowOp::CompositeLayer {
                        src_depth: depth,
                        dst: surface,
                        scissor,
                        color_mode,
                        alpha_mode,
                        opacity: opacity.clamp(0.0, 1.0),
                        multiply,
                        screen,
                        mask: mask_sampling,
                    });
                }
                SceneCmd::EndGroup => {
                    i += 1;
                }
                SceneCmd::TextureQuad {
                    texture_id,
                    flags,
                    alpha,
                    corners,
                    uvs,
                    clips,
                } => {
                    i += 1;
                    if texture_id == 0 || alpha <= 0.0 {
                        continue;
                    }
                    let has_clip = clips.len() >= 4;
                    if has_clip {
                        let rect_count = clips.len() / 4;
                        let c_pos_start = self.frame_scratch.floats.len();
                        let c_idx_start = self.frame_scratch.indices.len();
                        for r in 0..rect_count {
                            let x0 = clips[r * 4];
                            let y0 = clips[r * 4 + 1];
                            let x1 = clips[r * 4 + 2];
                            let y1 = clips[r * 4 + 3];
                            let base = (r * 4) as u32;
                            self.frame_scratch
                                .floats
                                .extend_from_slice(&[x0, y0, x1, y0, x0, y1, x1, y1]);
                            self.frame_scratch.indices.extend_from_slice(&[
                                base,
                                base + 1,
                                base + 2,
                                base + 1,
                                base + 3,
                                base + 2,
                            ]);
                        }
                        let c_pos_len = self.frame_scratch.floats.len() - c_pos_start;
                        let c_idx_len = self.frame_scratch.indices.len() - c_idx_start;
                        self.ops.push(LowOp::ClearStencil);
                        self.ops.push(LowOp::DrawTriangles {
                            source: TriSource::Inline {
                                pos_offset: c_pos_start,
                                pos_len: c_pos_len,
                                uv_offset: c_pos_start,
                                uv_len: 0,
                                idx_offset: c_idx_start,
                                idx_len: c_idx_len,
                            },
                            transform: view_tr,
                            texture_id: 0,
                            shader: MeshShaderMode::SolidColor([0.0; 4]),
                            blend: HwBlend::SourceOver,
                            multiply: [1.0; 3],
                            screen: [0.0; 3],
                            opacity: 1.0,
                            mask: MaskSampling::None,
                            cull: CullMode::None,
                            nearest_mag: false,
                            stencil: StencilMode::WriteOne,
                            color_write: false,
                            scissor: active_scissor,
                        });
                    }
                    let quad_idx = [0u32, 1, 2, 1, 3, 2];
                    let (qpo, qpl) = self.frame_scratch.push_floats(&corners);
                    let (quo, qul) = self.frame_scratch.push_floats(&uvs);
                    let (qio, qil) = self.frame_scratch.push_indices(&quad_idx);
                    self.ops.push(LowOp::DrawTriangles {
                        source: TriSource::Inline {
                            pos_offset: qpo,
                            pos_len: qpl,
                            uv_offset: quo,
                            uv_len: qul,
                            idx_offset: qio,
                            idx_len: qil,
                        },
                        transform: view_tr,
                        texture_id,
                        shader: MeshShaderMode::Textured,
                        blend: HwBlend::SourceOver,
                        multiply: [1.0; 3],
                        screen: [0.0; 3],
                        opacity: alpha.clamp(0.0, 1.0),
                        mask: MaskSampling::None,
                        cull: CullMode::None,
                        nearest_mag: (flags & QUAD_FLAG_NEAREST_MAG) != 0,
                        stencil: if has_clip {
                            StencilMode::TestEqualOne
                        } else {
                            StencilMode::Disabled
                        },
                        color_write: true,
                        scissor: active_scissor,
                    });
                }
            }
        }
    }
}
