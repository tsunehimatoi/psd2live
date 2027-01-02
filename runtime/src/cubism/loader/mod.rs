//! Unified Cubism `.moc3` + `.model3.json` loader and per-instance evaluator.
//!
//! Populates a standard [`Rig`] with Cubism parameters, parts, drawables, Core 5.3 offscreen groups,
//! and companion JSON assets while driving geometric deformation and render order through the Core ABI.

mod assets;
mod manifest;

#[cfg(test)]
pub(crate) use assets::clean_expression_id;
#[cfg(test)]
pub(crate) use assets::{discover_moc_textures, texture_sort_key};

use self::assets::{
    png_dimensions, populate_fallback_hit_areas, populate_standard_cubism_roles, CompanionAssets,
};
use self::manifest::{discover_bare_moc_assets, load_manifest_assets};
use crate::cubism::archive::{join_rel, parent_rel, Bundle, MOC3_MAGIC, ZIP_MAGIC};
use crate::cubism::core::{
    ensure_core, AlignedBuffer, CubismCoreApi, ALIGN_OF_MOC, ALIGN_OF_MODEL, CSM_BLEND_ADDITIVE,
    CSM_BLEND_MULTIPLICATIVE, CSM_IS_DOUBLE_SIDED, CSM_IS_INVERTED_MASK, CSM_IS_VISIBLE,
};
use crate::cubism::json::JsonValue;
use crate::eval::Pose;
use crate::rig::*;
use std::collections::HashMap;
use std::ffi::{c_void, CStr, CString};
use std::path::Path;
use std::sync::Arc;

/// Returns whether [bytes] looks like a Cubism payload (`.moc3`, `.zip`, or JSON `.model3.json`)
/// rather than a `.p2lrt` binary.
pub fn is_cubism_bytes(bytes: &[u8]) -> bool {
    if bytes.len() >= 8 && &bytes[..8] == b"P2LRT\0\0\0" {
        return false;
    }
    if bytes.starts_with(MOC3_MAGIC) || bytes.starts_with(ZIP_MAGIC) {
        return true;
    }
    let trimmed = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
    trimmed.iter().copied().find(|b| !matches!(b, b' ' | b'\t' | b'\r' | b'\n')) == Some(b'{')
}

/// Shared read-only Cubism model state attached to [`crate::ffi::Model`].
pub struct CubismModelData {
    pub api: Arc<CubismCoreApi>,
    pub moc_buffer: AlignedBuffer,
    pub moc_ptr: *const c_void,
    pub model_size: usize,
    pub moc_version: u32,
    pub origin_x: f32,
    pub origin_y: f32,
    pub ppu: f32,
    pub default_part_opacities: Vec<f32>,
    /// Per offscreen `0..offscreen_count`, the part index that owns it.
    pub offscreen_owners: Vec<usize>,
    /// Per drawable `0..drawable_count`, the immediate enclosing offscreen (`None` for root canvas).
    pub drawable_target_offscreen: Vec<Option<usize>>,
    /// Per offscreen `0..offscreen_count`, its enclosing parent offscreen (`None` for root canvas).
    pub offscreen_parent_offscreen: Vec<Option<usize>>,
    /// Per clip, its optional sound path from `.model3.json` (`""` when none).
    pub clip_sounds: Vec<CString>,
    /// `.model3.json` `Layout` entries (`key`, `value`), e.g. `("Width", 1.8)`.
    pub layout: Vec<(CString, f32)>,
    /// Initial wind from `.physics3.json` `Meta.EffectiveForces.Wind`.
    pub initial_wind: (f32, f32),
}

unsafe impl Send for CubismModelData {}
unsafe impl Sync for CubismModelData {}

/// Per-rig mutable `csmModel` instance attached to [`crate::ffi::Handle`].
pub struct CubismInstance {
    model_buffer: AlignedBuffer,
    model_ptr: *mut c_void,
    /// Reusable per-target scratch buckets for O(N) render order assembly.
    root_items: Vec<(i32, RenderItem)>,
    offscreen_items: Vec<Vec<(i32, RenderItem)>>,
}

#[derive(Clone, Copy)]
enum RenderItem {
    Mesh(usize),
    Offscreen(usize),
}

unsafe impl Send for CubismInstance {}

impl CubismModelData {
    pub fn create_instance(&self) -> std::result::Result<CubismInstance, String> {
        let model_buffer = AlignedBuffer::zeroed(self.model_size, ALIGN_OF_MODEL)?;
        let model_ptr = unsafe {
            (self.api.initialize_model_in_place)(
                self.moc_ptr,
                model_buffer.as_mut_ptr() as *mut c_void,
                self.model_size as u32,
            )
        };
        if model_ptr.is_null() {
            return Err("csmInitializeModelInPlace returned null".to_string());
        }
        Ok(CubismInstance {
            model_buffer,
            model_ptr,
            root_items: Vec::new(),
            offscreen_items: vec![Vec::new(); self.offscreen_owners.len()],
        })
    }
}

impl CubismInstance {
    /// Writes finite `parameters` directly (falling back to parameter defaults for missing or non-finite values,
    /// letting Cubism Core apply its native clamping and repeat wrapping) and `part_factors` (`pose * host * clip`
    /// per part) into the underlying `csmModel` buffers ahead of `csmUpdateModel`.
    pub fn prepare_inputs(
        &mut self,
        data: &CubismModelData,
        rig: &Rig,
        parameters: &[f32],
        part_factors: &[f32],
    ) {
        let _ = &self.model_buffer;
        let api = &data.api;
        let model = self.model_ptr;
        unsafe {
            let param_count = (api.get_parameter_count)(model).max(0) as usize;
            let param_ptr = (api.get_parameter_values)(model);
            if !param_ptr.is_null() && param_count > 0 {
                let dst = std::slice::from_raw_parts_mut(param_ptr, param_count);
                for (i, slot) in dst.iter_mut().enumerate() {
                    let default = rig.parameters.get(i).map_or(0.0, |p| p.default);
                    let v = parameters.get(i).copied().filter(|x| x.is_finite()).unwrap_or(default);
                    *slot = if v.is_finite() { v } else { 0.0 };
                }
            }

            let part_count = (api.get_part_count)(model).max(0) as usize;
            let part_ptr = (api.get_part_opacities)(model);
            if !part_ptr.is_null() && part_count > 0 {
                let dst = std::slice::from_raw_parts_mut(part_ptr, part_count);
                for (p, slot) in dst.iter_mut().enumerate() {
                    let base = data.default_part_opacities.get(p).copied().unwrap_or(1.0);
                    let factor = part_factors.get(p).copied().unwrap_or(1.0);
                    *slot = (base * factor).clamp(0.0, 1.0);
                }
            }
        }
    }

    /// Reads deformed canvas-pixel vertices, colors, opacities, draw orders, offscreen composites and render
    /// commands out of the updated `csmModel` buffers into `pose`, `render_order` and `render_commands`.
    /// When `mesh_draw_orders` is non-empty, finite entries replace the mesh's evaluated draw order and any
    /// bucket containing an overridden mesh is re-sorted by `(eval::order_key, rank)`.
    pub fn read_outputs(
        &mut self,
        data: &CubismModelData,
        rig: &Rig,
        mesh_draw_orders: &[f32],
        pose: &mut Pose,
        render_order: &mut Vec<u32>,
        render_commands: &mut Vec<i32>,
    ) {
        let _ = &self.model_buffer;
        let api = &data.api;
        let model = self.model_ptr;
        unsafe {
            let part_count = (api.get_part_count)(model).max(0) as usize;
            let mesh_count = (api.get_drawable_count)(model).max(0) as usize;
            let dyn_flags = slice_or_empty((api.get_drawable_dynamic_flags)(model), mesh_count);
            let opacities = slice_or_empty((api.get_drawable_opacities)(model), mesh_count);
            let draw_orders = slice_or_empty((api.get_drawable_draw_orders)(model), mesh_count);
            let vcounts = slice_or_empty((api.get_drawable_vertex_counts)(model), mesh_count);
            let vpos = slice_or_empty((api.get_drawable_vertex_positions)(model), mesh_count);
            let mul_colors = api
                .get_drawable_multiply_colors
                .map_or(&[][..], |f| slice_or_empty(f(model), mesh_count));
            let scr_colors = api
                .get_drawable_screen_colors
                .map_or(&[][..], |f| slice_or_empty(f(model), mesh_count));

            pose.vertices.resize(mesh_count, Vec::new());
            pose.opacity.resize(mesh_count, 0.0);
            pose.draw_order.resize(mesh_count, 0.0);
            pose.multiply.resize(mesh_count, WHITE);
            pose.screen.resize(mesh_count, BLACK);

            let (ox, oy, ppu) = (data.origin_x, data.origin_y, data.ppu);
            let has_draw_order_overrides = !mesh_draw_orders.is_empty();
            for m in 0..mesh_count {
                let visible = dyn_flags.get(m).copied().unwrap_or(0) & CSM_IS_VISIBLE != 0;
                let op = if visible { opacities.get(m).copied().unwrap_or(0.0).clamp(0.0, 1.0) } else { 0.0 };
                pose.opacity[m] = op;
                let base_do = draw_orders.get(m).copied().unwrap_or(0) as f32;
                pose.draw_order[m] = if has_draw_order_overrides {
                    mesh_draw_orders.get(m).copied().filter(|v| v.is_finite()).unwrap_or(base_do)
                } else {
                    base_do
                };
                pose.multiply[m] = mul_colors.get(m).map_or(WHITE, |c| [c[0], c[1], c[2]]);
                pose.screen[m] = scr_colors.get(m).map_or(BLACK, |c| [c[0], c[1], c[2]]);

                let vc = vcounts.get(m).copied().unwrap_or(0).max(0) as usize;
                let dst = &mut pose.vertices[m];
                dst.resize(vc * 2, 0.0);
                if vc > 0 {
                    if let Some(&ptr) = vpos.get(m) {
                        if !ptr.is_null() {
                            let src = std::slice::from_raw_parts(ptr, vc);
                            for (k, &[x, y]) in src.iter().enumerate() {
                                dst[k * 2] = ox + ppu * x;
                                dst[k * 2 + 1] = oy - ppu * y;
                            }
                        }
                    }
                }
            }

            // Update part composite states (Core 5.3 offscreens).
            pose.part_draw_order.resize(part_count, 0.0);
            pose.part_opacity.resize(part_count, 1.0);
            pose.part_multiply.resize(part_count, WHITE);
            pose.part_screen.resize(part_count, BLACK);
            for (p, part) in rig.parts.iter().enumerate().take(part_count) {
                pose.part_opacity[p] = part.composite.opacity;
                pose.part_multiply[p] = part.composite.multiply;
                pose.part_screen[p] = part.composite.screen;
            }

            let offscreen_count = data.offscreen_owners.len();
            let off_opacities = if offscreen_count > 0 {
                api.get_offscreen_opacities.map_or(&[][..], |f| slice_or_empty(f(model), offscreen_count))
            } else {
                &[][..]
            };
            let off_mul = if offscreen_count > 0 {
                api.get_offscreen_multiply_colors.map_or(&[][..], |f| slice_or_empty(f(model), offscreen_count))
            } else {
                &[][..]
            };
            let off_scr = if offscreen_count > 0 {
                api.get_offscreen_screen_colors.map_or(&[][..], |f| slice_or_empty(f(model), offscreen_count))
            } else {
                &[][..]
            };
            for (o, &owner_part) in data.offscreen_owners.iter().enumerate() {
                if owner_part < part_count {
                    if let Some(&op) = off_opacities.get(o) {
                        pose.part_opacity[owner_part] = op.clamp(0.0, 1.0);
                    }
                    if let Some(c) = off_mul.get(o) {
                        pose.part_multiply[owner_part] = [c[0], c[1], c[2]];
                    }
                    if let Some(c) = off_scr.get(o) {
                        pose.part_screen[owner_part] = [c[0], c[1], c[2]];
                    }
                }
            }

            // Assemble render_order and render_commands using Cubism's exact render-order rank array.
            let total_units = mesh_count + offscreen_count;
            let ranks = if let Some(f) = api.get_render_orders {
                slice_or_empty(f(model), total_units)
            } else if let Some(f) = api.get_drawable_render_orders {
                slice_or_empty(f(model), mesh_count)
            } else {
                &[][..]
            };

            render_order.clear();
            render_commands.clear();

            if offscreen_count == 0 {
                self.root_items.clear();
                for m in 0..mesh_count {
                    let visible = dyn_flags.get(m).copied().unwrap_or(0) & CSM_IS_VISIBLE != 0;
                    if !visible || rig.meshes.get(m).map_or(true, |mesh| mesh.vertex_count() == 0) {
                        continue;
                    }
                    let rank = ranks.get(m).copied().unwrap_or(m as i32);
                    self.root_items.push((rank, RenderItem::Mesh(m)));
                }
                if has_draw_order_overrides {
                    sort_bucket_with_overrides(
                        &mut self.root_items,
                        &pose.draw_order,
                        draw_orders,
                        mesh_draw_orders,
                        rig,
                        &data.offscreen_owners,
                    );
                } else {
                    self.root_items.sort_by_key(|&(rank, _)| rank);
                }
                for &(_, item) in &self.root_items {
                    if let RenderItem::Mesh(m) = item {
                        render_order.push(m as u32);
                        render_commands.push(m as i32);
                    }
                }
            } else {
                self.root_items.clear();
                if self.offscreen_items.len() != offscreen_count {
                    self.offscreen_items.resize_with(offscreen_count, Vec::new);
                }
                for bucket in &mut self.offscreen_items {
                    bucket.clear();
                }
                for m in 0..mesh_count {
                    let visible = dyn_flags.get(m).copied().unwrap_or(0) & CSM_IS_VISIBLE != 0;
                    if !visible || rig.meshes.get(m).map_or(true, |mesh| mesh.vertex_count() == 0) {
                        continue;
                    }
                    let rank = ranks.get(m).copied().unwrap_or(m as i32);
                    match data.drawable_target_offscreen.get(m).copied().flatten() {
                        Some(o) if o < offscreen_count => self.offscreen_items[o].push((rank, RenderItem::Mesh(m))),
                        _ => self.root_items.push((rank, RenderItem::Mesh(m))),
                    }
                }
                for o in 0..offscreen_count {
                    let op = off_opacities.get(o).copied().unwrap_or(1.0);
                    if op <= 0.0 {
                        continue;
                    }
                    let rank = ranks.get(mesh_count + o).copied().unwrap_or((mesh_count + o) as i32);
                    match data.offscreen_parent_offscreen.get(o).copied().flatten() {
                        Some(parent_o) if parent_o < offscreen_count => {
                            self.offscreen_items[parent_o].push((rank, RenderItem::Offscreen(o)));
                        }
                        _ => self.root_items.push((rank, RenderItem::Offscreen(o))),
                    }
                }
                if has_draw_order_overrides {
                    sort_bucket_with_overrides(
                        &mut self.root_items,
                        &pose.draw_order,
                        draw_orders,
                        mesh_draw_orders,
                        rig,
                        &data.offscreen_owners,
                    );
                    for bucket in &mut self.offscreen_items {
                        sort_bucket_with_overrides(
                            bucket,
                            &pose.draw_order,
                            draw_orders,
                            mesh_draw_orders,
                            rig,
                            &data.offscreen_owners,
                        );
                    }
                } else {
                    self.root_items.sort_by_key(|&(rank, _)| rank);
                    for bucket in &mut self.offscreen_items {
                        bucket.sort_by_key(|&(rank, _)| rank);
                    }
                }
                emit_items(
                    &self.root_items,
                    &self.offscreen_items,
                    &data.offscreen_owners,
                    render_order,
                    render_commands,
                    0,
                );
            }

            (api.reset_drawable_dynamic_flags)(model);
        }
    }

    /// Evaluates the `csmModel` at `parameters` and `part_factors` (`pose * host * clip` per part), writing
    /// deformed canvas-pixel vertices, colors, opacities, draw orders and render commands into `pose` and
    /// `render_order` / `render_commands`.
    pub fn evaluate(
        &mut self,
        data: &CubismModelData,
        rig: &Rig,
        parameters: &[f32],
        part_factors: &[f32],
        mesh_draw_orders: &[f32],
        pose: &mut Pose,
        render_order: &mut Vec<u32>,
        render_commands: &mut Vec<i32>,
    ) {
        self.prepare_inputs(data, rig, parameters, part_factors);
        unsafe {
            (data.api.update_model)(self.model_ptr);
        }
        self.read_outputs(data, rig, mesh_draw_orders, pose, render_order, render_commands);
    }
}

/// First sorts `items` by Cubism's native `rank`. If any `RenderItem::Mesh(m)` in this bucket carries a finite
/// host draw order override, re-sorts the bucket by `(eval::order_key, rank)`, keeping any `Offscreen(o)`
/// bounded between the nearest preceding and following unoverridden meshes' base draw orders.
fn sort_bucket_with_overrides(
    items: &mut [(i32, RenderItem)],
    pose_draw_order: &[f32],
    base_draw_orders: &[i32],
    mesh_draw_orders: &[f32],
    rig: &Rig,
    owners: &[usize],
) {
    items.sort_by_key(|&(rank, _)| rank);
    let any_override = items.iter().any(|&(_, item)| {
        matches!(item, RenderItem::Mesh(m) if mesh_draw_orders.get(m).is_some_and(|v| v.is_finite()))
    });
    if !any_override {
        return;
    }
    let len = items.len();
    let mut prev_base = vec![f32::NEG_INFINITY; len];
    let mut last = f32::NEG_INFINITY;
    for (i, &(_, item)) in items.iter().enumerate() {
        prev_base[i] = last;
        if let RenderItem::Mesh(m) = item {
            if !mesh_draw_orders.get(m).is_some_and(|v| v.is_finite()) {
                last = base_draw_orders.get(m).copied().unwrap_or(0) as f32;
            }
        }
    }
    let mut next_base = vec![f32::INFINITY; len];
    let mut nxt = f32::INFINITY;
    for i in (0..len).rev() {
        next_base[i] = nxt;
        if let RenderItem::Mesh(m) = items[i].1 {
            if !mesh_draw_orders.get(m).is_some_and(|v| v.is_finite()) {
                nxt = base_draw_orders.get(m).copied().unwrap_or(0) as f32;
            }
        }
    }
    let mut keyed: Vec<(i64, i32, RenderItem)> = items
        .iter()
        .enumerate()
        .map(|(i, &(rank, item))| {
            let order = match item {
                RenderItem::Mesh(m) => pose_draw_order.get(m).copied().unwrap_or(0.0),
                RenderItem::Offscreen(o) => {
                    let raw = owners
                        .get(o)
                        .and_then(|&p| rig.parts.get(p))
                        .map_or(0.0, |pt| pt.draw_order as f32);
                    let lo = prev_base[i];
                    let hi = next_base[i];
                    if lo <= hi { raw.clamp(lo, hi) } else { lo }
                }
            };
            (crate::eval::order_key(order), rank, item)
        })
        .collect();
    keyed.sort_by_key(|&(k, rank, _)| (k, rank));
    for (dst, (_, rank, item)) in items.iter_mut().zip(keyed) {
        *dst = (rank, item);
    }
}

fn emit_items(
    items: &[(i32, RenderItem)],
    offscreen_items: &[Vec<(i32, RenderItem)>],
    owners: &[usize],
    render_order: &mut Vec<u32>,
    render_commands: &mut Vec<i32>,
    depth: usize,
) {
    if depth > 32 {
        return;
    }
    for &(_, item) in items {
        match item {
            RenderItem::Mesh(m) => {
                render_order.push(m as u32);
                render_commands.push(m as i32);
            }
            RenderItem::Offscreen(o) => {
                let part = owners[o];
                let mark = render_commands.len();
                render_commands.push(-2 - part as i32);
                emit_items(&offscreen_items[o], offscreen_items, owners, render_order, render_commands, depth + 1);
                if render_commands.len() == mark + 1 {
                    render_commands.pop();
                } else {
                    render_commands.push(crate::eval::RENDER_END_GROUP);
                }
            }
        }
    }
}

unsafe fn slice_or_empty<'a, T>(ptr: *const T, len: usize) -> &'a [T] {
    if ptr.is_null() || len == 0 {
        &[]
    } else {
        std::slice::from_raw_parts(ptr, len)
    }
}

unsafe fn cstr_at(ptrs: *const *const std::ffi::c_char, index: usize, count: usize, fallback_prefix: &str) -> String {
    if ptrs.is_null() || index >= count {
        return format!("{fallback_prefix}_{index}");
    }
    let p = *ptrs.add(index);
    if p.is_null() {
        format!("{fallback_prefix}_{index}")
    } else {
        CStr::from_ptr(p).to_string_lossy().into_owned()
    }
}

/// Loads a Cubism model (or zipped `.p2lrt`) from in-memory bytes (`MOC3` or `.zip`).
pub fn load_bytes(bytes: &[u8], verify_crc: bool) -> std::result::Result<(Rig, Option<CubismModelData>), String> {
    if bytes.starts_with(MOC3_MAGIC) {
        let (rig, data) = build_from_moc_and_manifest(bytes, None, None, None)?;
        return Ok((rig, Some(data)));
    }
    if bytes.starts_with(ZIP_MAGIC) {
        let bundle = Bundle::from_zip(bytes)?;
        return load_bundle(&bundle, verify_crc);
    }
    let trimmed = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
    if trimmed.iter().copied().find(|b| !matches!(b, b' ' | b'\t' | b'\r' | b'\n')) == Some(b'{') {
        return Err(
            "A .model3.json manifest references external .moc3 and texture files; load it with p2l_model_load_file / p2l_rig_load_file (or pack it as a .zip archive)."
                .to_string(),
        );
    }
    Err("Not a .p2lrt, .moc3 or .zip model".to_string())
}

/// Loads a `.p2lrt`, `.model3.json`, `.moc3`, `.zip` file or model directory from disk.
///
/// When given a `.moc3` file directly, resolves its companion `.model3.json` manifest (if one in the
/// same or parent directory references it) or auto-discovers sibling texture folders and companion
/// `.cdi3.json` / `.physics3.json` / `.pose3.json` / `.motion3.json` / `.exp3.json` assets.
pub fn load_file(path: &Path, verify_crc: bool) -> std::result::Result<(Rig, Option<CubismModelData>), String> {
    if path.is_file() {
        // Peek only the first 8 bytes to avoid reading large .moc3 files twice when resolving a sibling manifest.
        let mut magic = [0u8; 8];
        let mut magic_len = 0usize;
        {
            use std::io::Read;
            let mut f = std::fs::File::open(path)
                .map_err(|e| format!("Failed to read `{}`: {e}", path.display()))?;
            while magic_len < magic.len() {
                match f.read(&mut magic[magic_len..]) {
                    Ok(0) => break,
                    Ok(n) => magic_len += n,
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(format!("Failed to read `{}`: {e}", path.display())),
                }
            }
        }
        let head = &magic[..magic_len];
        if head.len() >= 8 && &head[..8] == b"P2LRT\0\0\0" {
            let bytes = std::fs::read(path).map_err(|e| format!("Failed to read `{}`: {e}", path.display()))?;
            let rig = finish_disk_p2lrt(Rig::read_with(&bytes, verify_crc).map_err(|e| e.0)?, path);
            return Ok((rig, None));
        }
        if head.starts_with(ZIP_MAGIC) {
            let bytes = std::fs::read(path).map_err(|e| format!("Failed to read `{}`: {e}", path.display()))?;
            return load_bytes(&bytes, verify_crc);
        }
        if head.starts_with(MOC3_MAGIC) {
            if let Some(manifest_path) = Bundle::find_manifest_for_moc(path) {
                let bundle = Bundle::from_disk(&manifest_path)?;
                return load_bundle(&bundle, verify_crc);
            }
            let bundle = Bundle::from_disk(path)?;
            return load_bundle(&bundle, verify_crc);
        }
    }
    let bundle = Bundle::from_disk(path)?;
    load_bundle(&bundle, verify_crc)
}

fn finish_disk_p2lrt(mut rig: Rig, file_path: &Path) -> Rig {
    if let Some(parent) = file_path.parent() {
        if let Ok(canon_parent) = std::fs::canonicalize(parent) {
            for tex in &mut rig.textures {
                if tex.kind == TextureKind::External && !tex.uri.is_empty() {
                    if let Ok(rel) = crate::cubism::archive::normalize_rel_path(&tex.uri) {
                        if !rel.is_empty() {
                            if let Ok(canon_tex) = std::fs::canonicalize(canon_parent.join(rel)) {
                                if canon_tex.starts_with(&canon_parent) {
                                    if let Ok(bytes) = std::fs::read(&canon_tex) {
                                        if let Some((w, h)) = png_dimensions(&bytes) {
                                            tex.width = w;
                                            tex.height = h;
                                            tex.kind = TextureKind::Png;
                                            tex.data = bytes;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    rig
}

fn load_bundle(bundle: &Bundle, verify_crc: bool) -> std::result::Result<(Rig, Option<CubismModelData>), String> {
    let (entry_path, entry_bytes) = bundle.primary_entry()?;
    if entry_bytes.len() >= 8 && &entry_bytes[..8] == b"P2LRT\0\0\0" {
        let rig = Rig::read_with(&entry_bytes, verify_crc).map_err(|e| e.0)?;
        return Ok((rig, None));
    }
    if entry_bytes.starts_with(MOC3_MAGIC) {
        let (rig, data) = build_from_moc_and_manifest(&entry_bytes, None, Some(bundle), Some(&entry_path))?;
        return Ok((rig, Some(data)));
    }
    let manifest = JsonValue::parse(&entry_bytes)
        .map_err(|e| format!("Invalid .model3.json `{entry_path}`: {e}"))?;
    let base_dir = parent_rel(&entry_path);
    let moc_rel = manifest
        .get("FileReferences")
        .and_then(|f| f.str_field("Moc"))
        .ok_or_else(|| format!("`{entry_path}` is missing FileReferences.Moc"))?;
    let moc_path = join_rel(base_dir, moc_rel)?;
    let moc_bytes = bundle
        .read(&moc_path)
        .ok_or_else(|| format!("Referenced Moc file `{moc_path}` was not found"))?;
    let (rig, data) = build_from_moc_and_manifest(&moc_bytes, Some((&manifest, base_dir)), Some(bundle), Some(&moc_path))?;
    Ok((rig, Some(data)))
}

pub(crate) fn decode_blend_word(packed: i32, const_flags: u8) -> (u8, u8) {
    if packed > 0 {
        let color = (packed & 0xFF) as u8;
        let alpha = ((packed >> 8) & 0xFF) as u8;
        (color.min(17), alpha.min(4))
    } else if const_flags & CSM_BLEND_ADDITIVE != 0 {
        (1, 0)
    } else if const_flags & CSM_BLEND_MULTIPLICATIVE != 0 {
        (2, 0)
    } else {
        (0, 0)
    }
}

fn build_from_moc_and_manifest(
    moc_bytes: &[u8],
    manifest_ctx: Option<(&JsonValue, &str)>,
    bundle: Option<&Bundle>,
    moc_entry_rel: Option<&str>,
) -> std::result::Result<(Rig, CubismModelData), String> {
    if moc_bytes.len() < 64 || !moc_bytes.starts_with(MOC3_MAGIC) {
        return Err("Invalid .moc3 file header".to_string());
    }
    let api = ensure_core()?;
    let moc_len_u32 = u32::try_from(moc_bytes.len()).map_err(|_| ".moc3 file exceeds 4 GiB".to_string())?;
    let raw_moc_version = moc_bytes[4] as u32;

    if let Some(latest_fn) = api.get_latest_moc_version {
        let latest = unsafe { latest_fn() };
        if latest > 0 && raw_moc_version > latest {
            return Err(format!(
                ".moc3 targets moc version {raw_moc_version}, which is newer than the installed Cubism Core (max version {latest}). Please install a newer Cubism SDK."
            ));
        }
    }

    let moc_buffer = AlignedBuffer::from_bytes(moc_bytes, ALIGN_OF_MOC)?;
    if let Some(check_fn) = api.has_moc_consistency {
        let consistent = unsafe { check_fn(moc_buffer.as_mut_ptr() as *mut c_void, moc_len_u32) };
        if consistent == 0 {
            return Err("csmHasMocConsistency rejected corrupt .moc3 data".to_string());
        }
    }

    let moc_ptr = unsafe { (api.revive_moc_in_place)(moc_buffer.as_mut_ptr() as *mut c_void, moc_len_u32) };
    if moc_ptr.is_null() {
        return Err("csmReviveMocInPlace failed (corrupt or unsupported .moc3 version)".to_string());
    }
    let moc_version = api
        .get_moc_version
        .map_or(raw_moc_version, |f| unsafe { f(moc_ptr, moc_len_u32) });

    let model_size = unsafe { (api.get_sizeof_model)(moc_ptr) } as usize;
    if model_size == 0 {
        return Err("csmGetSizeofModel returned 0".to_string());
    }
    let proto_buffer = AlignedBuffer::zeroed(model_size, ALIGN_OF_MODEL)?;
    let model = unsafe {
        (api.initialize_model_in_place)(moc_ptr, proto_buffer.as_mut_ptr() as *mut c_void, model_size as u32)
    };
    if model.is_null() {
        return Err("csmInitializeModelInPlace returned null".to_string());
    }

    unsafe {
        (api.update_model)(model);
    }

    let (canvas, origin_x, origin_y, ppu) = unsafe {
        let mut size_px = [0.0f32; 2];
        let mut origin_px = [0.0f32; 2];
        let mut ppu = 1.0f32;
        (api.read_canvas_info)(model, &mut size_px, &mut origin_px, &mut ppu);
        let ppu = if ppu.is_finite() && ppu > 0.0 { ppu } else { 1.0 };
        let w = if size_px[0] > 0.0 { size_px[0] } else { ppu * 2.0 };
        let h = if size_px[1] > 0.0 { size_px[1] } else { ppu * 2.0 };
        (
            Canvas {
                width: w,
                height: h,
                origin_x: origin_px[0],
                origin_y: -origin_px[1],
                pixels_per_unit: Some(ppu),
            },
            origin_px[0],
            origin_px[1],
            ppu,
        )
    };

    let (mut parameters, snaps) = read_parameters(&api, model);
    let param_by_id: HashMap<String, usize> = parameters
        .iter()
        .enumerate()
        .map(|(i, p)| (p.id.clone(), i))
        .collect();

    let (mut parts, default_part_opacities, offscreen_owners, offscreen_parent_offscreen, part_active_offscreen) =
        read_parts_and_offscreens(&api, model);
    let part_by_id: HashMap<String, usize> = parts.iter().enumerate().map(|(i, p)| (p.id.clone(), i)).collect();

    let (meshes, drawable_target_offscreen, max_tex_index) =
        read_meshes(&api, model, origin_x, origin_y, ppu, &mut parts, &part_active_offscreen);
    for part in &mut parts {
        part.composite.masked_by.retain(|&m| m < meshes.len());
    }
    let mesh_by_id: HashMap<String, usize> = meshes.iter().enumerate().map(|(i, m)| (m.id.clone(), i)).collect();

    // Build static fallback render tree (dynamic evaluation uses CubismInstance::evaluate).
    let render = RenderGroup {
        part: None,
        draw_order: 500,
        channels: Vec::new(),
        composite: None,
        children: (0..meshes.len()).map(RenderNode::Mesh).collect(),
    };

    let mut meta: Vec<(String, String)> = vec![
        ("format".to_string(), "cubism".to_string()),
        ("moc_version".to_string(), moc_version.to_string()),
    ];
    let mut assets = CompanionAssets::new(snaps.clone());

    if let (Some((manifest, base_dir)), Some(bundle)) = (manifest_ctx, bundle) {
        load_manifest_assets(
            manifest,
            base_dir,
            bundle,
            &mut parameters,
            &mut parts,
            &param_by_id,
            &part_by_id,
            &mesh_by_id,
            snaps,
            &mut assets,
        );
    } else if let Some(bundle) = bundle {
        discover_bare_moc_assets(
            bundle,
            moc_entry_rel,
            &mut parameters,
            &mut parts,
            &param_by_id,
            &part_by_id,
            &mesh_by_id,
            snaps,
            &mut assets,
        );
    }
    meta.extend(assets.layout_meta);

    // Ensure textures cover every page referenced by drawables even for standalone .moc3 files.
    if max_tex_index >= 0 {
        let needed = (max_tex_index as usize) + 1;
        while assets.textures.len() < needed {
            let idx = assets.textures.len();
            assets.textures.push(Texture {
                width: 0,
                height: 0,
                kind: TextureKind::External,
                data: Vec::new(),
                uri: format!("texture_{idx:02}.png"),
            });
        }
    }

    populate_standard_cubism_roles(&mut assets.roles, &param_by_id);
    if assets.hit_areas.is_empty() {
        populate_fallback_hit_areas(&mut assets.hit_areas, &meshes, &parts);
    }

    let initial_wind = assets.initial_wind;
    let clip_sounds = assets.clip_sounds;
    let layout = assets.layout;

    let rig = Rig {
        canvas,
        parameters,
        deformers: Vec::new(),
        bones: Vec::new(),
        parts,
        meshes,
        surface_slices: Vec::new(),
        glues: Vec::new(),
        render,
        textures: assets.textures,
        physics_fps: assets.physics_fps,
        physics_gravity: [assets.initial_gravity.0, assets.initial_gravity.1],
        physics_wind: [initial_wind.0, initial_wind.1],
        physics: assets.physics,
        clips: assets.clips,
        roles: assets.roles,
        gui: assets.gui,
        meta,
        extensions: Extensions::default(),
        expressions: assets.expressions,
        hit_areas: assets.hit_areas,
        user_data: assets.user_data,
        poses: assets.poses,
        pose_fade_in: assets.pose_fade_in,
        transform_order: Vec::new(),
    };

    let model_data = CubismModelData {
        api,
        moc_buffer,
        moc_ptr,
        model_size,
        moc_version,
        origin_x,
        origin_y,
        ppu,
        default_part_opacities,
        offscreen_owners,
        drawable_target_offscreen,
        offscreen_parent_offscreen,
        clip_sounds,
        layout,
        initial_wind,
    };

    Ok((rig, model_data))
}

fn read_parameters(api: &CubismCoreApi, model: *mut c_void) -> (Vec<Parameter>, Vec<(usize, Vec<f32>)>) {
    unsafe {
        let count = (api.get_parameter_count)(model).max(0) as usize;
        let ids = (api.get_parameter_ids)(model);
        let mins = slice_or_empty((api.get_parameter_minimum_values)(model), count);
        let maxs = slice_or_empty((api.get_parameter_maximum_values)(model), count);
        let defs = slice_or_empty((api.get_parameter_default_values)(model), count);
        let types = api.get_parameter_types.map_or(&[][..], |f| slice_or_empty(f(model), count));
        let repeats = api.get_parameter_repeats.map_or(&[][..], |f| slice_or_empty(f(model), count));
        let key_counts = api.get_parameter_key_counts.map_or(&[][..], |f| slice_or_empty(f(model), count));
        let key_values = api.get_parameter_key_values.map_or(&[][..], |f| slice_or_empty(f(model), count));

        let mut params = Vec::with_capacity(count);
        let mut snaps = Vec::new();
        for i in 0..count {
            let id = cstr_at(ids, i, count, "Param");
            let min = mins.get(i).copied().unwrap_or(-30.0);
            let max = maxs.get(i).copied().unwrap_or(30.0);
            let default = defs.get(i).copied().unwrap_or(0.0);
            let blend = types.get(i).copied().unwrap_or(0) == 1;
            let repeat = repeats.get(i).copied().unwrap_or(0) != 0;
            params.push(Parameter { id: id.clone(), name: id, min, max, default, blend, repeat });

            let kc = key_counts.get(i).copied().unwrap_or(0).max(0) as usize;
            if kc > 0 {
                if let Some(&kv_ptr) = key_values.get(i) {
                    if !kv_ptr.is_null() {
                        let mut vals = std::slice::from_raw_parts(kv_ptr, kc).to_vec();
                        vals.sort_by(|a, b| a.total_cmp(b));
                        vals.dedup();
                        snaps.push((i, vals));
                    }
                }
            }
        }
        (params, snaps)
    }
}

type PartsAndOffscreens = (
    Vec<Part>,
    Vec<f32>,
    Vec<usize>,
    Vec<Option<usize>>,
    Vec<Option<usize>>,
);

fn read_parts_and_offscreens(api: &CubismCoreApi, model: *mut c_void) -> PartsAndOffscreens {
    unsafe {
        let part_count = (api.get_part_count)(model).max(0) as usize;
        let part_ids = (api.get_part_ids)(model);
        let part_ops_ptr = (api.get_part_opacities)(model);
        let default_ops = if part_ops_ptr.is_null() || part_count == 0 {
            vec![1.0; part_count]
        } else {
            std::slice::from_raw_parts(part_ops_ptr, part_count).to_vec()
        };
        let raw_parents = api
            .get_part_parent_part_indices
            .and_then(|f| {
                let ptr = f(model);
                if ptr.is_null() {
                    None
                } else {
                    Some(std::slice::from_raw_parts(ptr, part_count).to_vec())
                }
            })
            .unwrap_or_else(|| vec![-1i32; part_count]);

        let mut parts: Vec<Part> = (0..part_count)
            .map(|p| {
                let id = cstr_at(part_ids, p, part_count, "Part");
                Part {
                    id: id.clone(),
                    name: id,
                    visible: default_ops.get(p).copied().unwrap_or(1.0) > 0.0,
                    sketch: false,
                    group_mode: 0,
                    draw_order: 500,
                    children: Vec::new(),
                    channels: Vec::new(),
                    composite: Composite {
                        blend: 0,
                        alpha_blend: 0,
                        masked_by: Vec::new(),
                        masked_by_parts: Vec::new(),
                        invert_mask: false,
                        opacity: 1.0,
                        multiply: WHITE,
                        screen: BLACK,
                    },
                    shapes: Vec::new(),
                }
            })
            .collect();

        for (p, &parent) in raw_parents.iter().enumerate() {
            if parent >= 0 && (parent as usize) < part_count && (parent as usize) != p {
                parts[parent as usize].children.push(Child::Part(p));
            }
        }

        let off_count = api.get_offscreen_count.map_or(0, |f| f(model).max(0) as usize);
        let mut owners = Vec::with_capacity(off_count);
        let mut direct_offscreen_of_part = vec![None; part_count];
        if off_count > 0 {
            let owner_indices = api
                .get_offscreen_owner_indices
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));
            let off_flags = api
                .get_offscreen_constant_flags
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));
            let off_blends = api
                .get_offscreen_blend_modes
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));
            let off_mask_counts = api
                .get_offscreen_mask_counts
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));
            let off_masks = api
                .get_offscreen_masks
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));
            let off_ops = api
                .get_offscreen_opacities
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));
            let off_mul = api
                .get_offscreen_multiply_colors
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));
            let off_scr = api
                .get_offscreen_screen_colors
                .map_or(&[][..], |f| slice_or_empty(f(model), off_count));

            for o in 0..off_count {
                let raw_owner = owner_indices.get(o).copied().unwrap_or(-1);
                let owner = if raw_owner >= 0 && (raw_owner as usize) < part_count {
                    raw_owner as usize
                } else {
                    0.min(part_count.saturating_sub(1))
                };
                owners.push(owner);
                if owner < part_count {
                    direct_offscreen_of_part[owner] = Some(o);
                    let cflags = off_flags.get(o).copied().unwrap_or(0);
                    let packed = off_blends.get(o).copied().unwrap_or(-1);
                    let (blend, alpha_blend) = decode_blend_word(packed, cflags);
                    let mc = off_mask_counts.get(o).copied().unwrap_or(0).max(0) as usize;
                    let mut masked_by = Vec::new();
                    if mc > 0 {
                        if let Some(&mptr) = off_masks.get(o) {
                            if !mptr.is_null() {
                                for &m in std::slice::from_raw_parts(mptr, mc) {
                                    if m >= 0 {
                                        masked_by.push(m as usize);
                                    }
                                }
                            }
                        }
                    }
                    parts[owner].group_mode = 2; // P2L_GROUP_ISOLATED
                    parts[owner].composite = Composite {
                        blend,
                        alpha_blend,
                        masked_by,
                        masked_by_parts: Vec::new(),
                        invert_mask: cflags & CSM_IS_INVERTED_MASK != 0,
                        opacity: off_ops.get(o).copied().unwrap_or(1.0).clamp(0.0, 1.0),
                        multiply: off_mul.get(o).map_or(WHITE, |c| [c[0], c[1], c[2]]),
                        screen: off_scr.get(o).map_or(BLACK, |c| [c[0], c[1], c[2]]),
                    };
                }
            }
        }
        // Also check csmGetPartOffscreenIndices when provided by Core 5.3.
        if off_count > 0 {
            if let Some(part_off_fn) = api.get_part_offscreen_indices {
                for (p, &off_idx) in slice_or_empty(part_off_fn(model), part_count).iter().enumerate() {
                    if off_idx >= 0 && (off_idx as usize) < off_count && direct_offscreen_of_part[p].is_none() {
                        direct_offscreen_of_part[p] = Some(off_idx as usize);
                    }
                }
            }
        }
        let nearest_offscreen = |start_part: i32| -> Option<usize> {
            let mut cur = start_part;
            let mut steps = 0;
            while cur >= 0 && (cur as usize) < part_count && steps <= part_count {
                if let Some(o) = direct_offscreen_of_part[cur as usize] {
                    return Some(o);
                }
                cur = raw_parents.get(cur as usize).copied().unwrap_or(-1);
                steps += 1;
            }
            None
        };
        let active_per_part: Vec<Option<usize>> = (0..part_count).map(|p| nearest_offscreen(p as i32)).collect();
        let parent_off: Vec<Option<usize>> = owners
            .iter()
            .map(|&owner| {
                if owner < part_count {
                    nearest_offscreen(raw_parents.get(owner).copied().unwrap_or(-1))
                } else {
                    None
                }
            })
            .collect();

        (parts, default_ops, owners, parent_off, active_per_part)
    }
}

fn read_meshes(
    api: &CubismCoreApi,
    model: *mut c_void,
    origin_x: f32,
    origin_y: f32,
    ppu: f32,
    parts: &mut [Part],
    part_active_offscreen: &[Option<usize>],
) -> (Vec<Mesh>, Vec<Option<usize>>, i32) {
    unsafe {
        let count = (api.get_drawable_count)(model).max(0) as usize;
        let ids = (api.get_drawable_ids)(model);
        let cflags = slice_or_empty((api.get_drawable_constant_flags)(model), count);
        let dflags = slice_or_empty((api.get_drawable_dynamic_flags)(model), count);
        let tex_indices = slice_or_empty((api.get_drawable_texture_indices)(model), count);
        let draw_orders = slice_or_empty((api.get_drawable_draw_orders)(model), count);
        let opacities = slice_or_empty((api.get_drawable_opacities)(model), count);
        let mask_counts = slice_or_empty((api.get_drawable_mask_counts)(model), count);
        let masks_ptrs = slice_or_empty((api.get_drawable_masks)(model), count);
        let vcounts = slice_or_empty((api.get_drawable_vertex_counts)(model), count);
        let vpos_ptrs = slice_or_empty((api.get_drawable_vertex_positions)(model), count);
        let vuv_ptrs = slice_or_empty((api.get_drawable_vertex_uvs)(model), count);
        let icounts = slice_or_empty((api.get_drawable_index_counts)(model), count);
        let idx_ptrs = slice_or_empty((api.get_drawable_indices)(model), count);
        let mul_colors = api
            .get_drawable_multiply_colors
            .map_or(&[][..], |f| slice_or_empty(f(model), count));
        let scr_colors = api
            .get_drawable_screen_colors
            .map_or(&[][..], |f| slice_or_empty(f(model), count));
        let parent_parts = api
            .get_drawable_parent_part_indices
            .map_or(&[][..], |f| slice_or_empty(f(model), count));
        let blend_words = api
            .get_drawable_blend_modes
            .map_or(&[][..], |f| slice_or_empty(f(model), count));

        let mut meshes = Vec::with_capacity(count);
        let mut target_offscreens = Vec::with_capacity(count);
        let mut max_tex: i32 = -1;

        for m in 0..count {
            let id = cstr_at(ids, m, count, "ArtMesh");
            let cf = cflags.get(m).copied().unwrap_or(0);
            let packed = blend_words.get(m).copied().unwrap_or(-1);
            let (blend, alpha_blend) = decode_blend_word(packed, cf);
            let culling = (cf & CSM_IS_DOUBLE_SIDED) == 0;
            let invert_mask = (cf & CSM_IS_INVERTED_MASK) != 0;
            let page = tex_indices.get(m).copied().unwrap_or(0);
            if page > max_tex {
                max_tex = page;
            }

            let mc = mask_counts.get(m).copied().unwrap_or(0).max(0) as usize;
            let mut masked_by = Vec::new();
            if mc > 0 {
                if let Some(&mptr) = masks_ptrs.get(m) {
                    if !mptr.is_null() {
                        for &mask_idx in std::slice::from_raw_parts(mptr, mc) {
                            if mask_idx >= 0 && (mask_idx as usize) < count {
                                masked_by.push(mask_idx as usize);
                            }
                        }
                    }
                }
            }

            let vc = vcounts.get(m).copied().unwrap_or(0).max(0) as usize;
            let ic = icounts.get(m).copied().unwrap_or(0).max(0) as usize;
            let mut positions = vec![0.0f32; vc * 2];
            let mut uvs = vec![0.0f32; vc * 2];
            let mut indices = Vec::with_capacity(ic);
            if vc > 0 {
                if let Some(&pptr) = vpos_ptrs.get(m) {
                    if !pptr.is_null() {
                        for (k, &[x, y]) in std::slice::from_raw_parts(pptr, vc).iter().enumerate() {
                            positions[k * 2] = origin_x + ppu * x;
                            positions[k * 2 + 1] = origin_y - ppu * y;
                        }
                    }
                }
                if let Some(&uptr) = vuv_ptrs.get(m) {
                    if !uptr.is_null() {
                        for (k, &[u, v]) in std::slice::from_raw_parts(uptr, vc).iter().enumerate() {
                            uvs[k * 2] = u;
                            uvs[k * 2 + 1] = 1.0 - v;
                        }
                    }
                }
            }
            if ic > 0 {
                if let Some(&iptr) = idx_ptrs.get(m) {
                    if !iptr.is_null() {
                        for &idx in std::slice::from_raw_parts(iptr, ic) {
                            if (idx as usize) < vc {
                                indices.push(idx as u32);
                            }
                        }
                    }
                }
            }

            let parent_part = parent_parts.get(m).copied().unwrap_or(-1);
            if parent_part >= 0 && (parent_part as usize) < parts.len() {
                parts[parent_part as usize].children.push(Child::Mesh(m));
                target_offscreens.push(part_active_offscreen[parent_part as usize]);
            } else {
                target_offscreens.push(None);
            }

            // Dynamic per-frame visibility is governed by live `csmGetDrawableDynamicFlags` (`CSM_IS_VISIBLE`)
            // inside `CubismInstance::read_outputs`; keep static `Mesh.visible = true` so meshes inactive at
            // the default pose become hit-testable as soon as motions, expressions or poses activate them.
            let _ = &dflags;
            let visible = true;
            meshes.push(Mesh {
                id: id.clone(),
                name: id,
                parent: None,
                blend,
                alpha_blend,
                masked_by,
                invert_mask,
                culling,
                visible,
                page,
                geometry: Some(Geometry { positions, uvs, indices }),
                offsets: None,
                channels: Vec::new(),
                draw_order: draw_orders.get(m).copied().unwrap_or(0) as f32,
                opacity: opacities.get(m).copied().unwrap_or(1.0).clamp(0.0, 1.0),
                multiply: mul_colors.get(m).map_or(WHITE, |c| [c[0], c[1], c[2]]),
                screen: scr_colors.get(m).map_or(BLACK, |c| [c[0], c[1], c[2]]),
                shapes: Vec::new(),
                influences: Vec::new(),
                slice_of: None,
                slice_shapes: Vec::new(),
            });
        }
        (meshes, target_offscreens, max_tex)
    }
}
