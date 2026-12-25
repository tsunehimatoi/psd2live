//! Unified Cubism `.moc3` + `.model3.json` loader and per-instance evaluator.
//!
//! Populates a standard [`Rig`] with the full union of Cubism data (parameters, parts, drawables/meshes,
//! Core 5.3 blend modes & offscreen isolated groups, `.physics3.json`, `.motion3.json`, `.exp3.json`,
//! `.pose3.json`, `.cdi3.json`, `.userdata3.json`, `Groups`, `HitAreas`, `Layout`, embedded PNG pages),
//! while driving geometric deformation and render-order evaluation through `Live2DCubismCore`.
//! MIT License.

use crate::cubism::archive::{join_rel, parent_rel, Bundle, MOC3_MAGIC, QDPREVIEW_MAGIC, ZIP_MAGIC};
use crate::cubism::core::{
    ensure_core, AlignedBuffer, CubismCoreApi, ALIGN_OF_MOC, ALIGN_OF_MODEL, CSM_BLEND_ADDITIVE,
    CSM_BLEND_MULTIPLICATIVE, CSM_IS_DOUBLE_SIDED, CSM_IS_INVERTED_MASK, CSM_IS_VISIBLE,
};
use crate::cubism::json::JsonValue;
use crate::eval::Pose;
use crate::expression::{Blend as ExprBlend, Expression};
use crate::pose::PoseGroup;
use crate::rig::*;
use std::collections::HashMap;
use std::ffi::{c_void, CStr, CString};
use std::path::Path;
use std::sync::Arc;

/// Returns whether [bytes] looks like a Cubism payload (`.moc3`, `QDPREVIEW`, `.zip`, or JSON `.model3.json`)
/// rather than a `.p2lrt` binary.
pub fn is_cubism_bytes(bytes: &[u8]) -> bool {
    if bytes.len() >= 8 && &bytes[..8] == b"P2LRT\0\0\0" {
        return false;
    }
    if bytes.starts_with(MOC3_MAGIC) || bytes.starts_with(QDPREVIEW_MAGIC) || bytes.starts_with(ZIP_MAGIC) {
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
    /// per part) into the underlying `csmModel` buffers ahead of `csmUpdateModel` (or
    /// `Live2DCubismCore.Model.update()` on WebAssembly).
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
    pub fn read_outputs(
        &mut self,
        data: &CubismModelData,
        rig: &Rig,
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
            for m in 0..mesh_count {
                let visible = dyn_flags.get(m).copied().unwrap_or(0) & CSM_IS_VISIBLE != 0;
                let op = if visible { opacities.get(m).copied().unwrap_or(0.0).clamp(0.0, 1.0) } else { 0.0 };
                pose.opacity[m] = op;
                pose.draw_order[m] = draw_orders.get(m).copied().unwrap_or(0) as f32;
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
                // Fast path for standard models without offscreens: bucket directly by rank 0..mesh_count.
                self.root_items.clear();
                for m in 0..mesh_count {
                    let visible = dyn_flags.get(m).copied().unwrap_or(0) & CSM_IS_VISIBLE != 0;
                    if !visible || rig.meshes.get(m).map_or(true, |mesh| mesh.vertex_count() == 0) {
                        continue;
                    }
                    let rank = ranks.get(m).copied().unwrap_or(m as i32);
                    self.root_items.push((rank, RenderItem::Mesh(m)));
                }
                self.root_items.sort_by_key(|&(rank, _)| rank);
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
                self.root_items.sort_by_key(|&(rank, _)| rank);
                for bucket in &mut self.offscreen_items {
                    bucket.sort_by_key(|&(rank, _)| rank);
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
                                    render_commands.push( crate::eval::RENDER_END_GROUP );
                                }
                            }
                        }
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
        pose: &mut Pose,
        render_order: &mut Vec<u32>,
        render_commands: &mut Vec<i32>,
    ) {
        self.prepare_inputs(data, rig, parameters, part_factors);
        unsafe {
            (data.api.update_model)(self.model_ptr);
        }
        self.read_outputs(data, rig, pose, render_order, render_commands);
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

fn c_string_clean(text: &str) -> CString {
    CString::new(text.replace('\0', "")).unwrap()
}

fn png_dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    if bytes.len() < 24 || &bytes[..8] != b"\x89PNG\r\n\x1a\n" || &bytes[12..16] != b"IHDR" {
        return None;
    }
    let w = u32::from_be_bytes([bytes[16], bytes[17], bytes[18], bytes[19]]);
    let h = u32::from_be_bytes([bytes[20], bytes[21], bytes[22], bytes[23]]);
    (w > 0 && h > 0).then_some((w, h))
}

/// Loads a Cubism model (or zipped `.p2lrt`) from in-memory bytes (`MOC3`, `QDPREVIEW`, or `.zip`).
pub fn load_bytes(bytes: &[u8], verify_crc: bool) -> std::result::Result<(Rig, Option<CubismModelData>), String> {
    if bytes.starts_with(MOC3_MAGIC) {
        let (rig, data) = build_from_moc_and_manifest(bytes, None, None, None)?;
        return Ok((rig, Some(data)));
    }
    if bytes.starts_with(QDPREVIEW_MAGIC) {
        let bundle = Bundle::from_qdpreview(bytes)?;
        return load_bundle(&bundle, verify_crc);
    }
    if bytes.starts_with(ZIP_MAGIC) {
        let bundle = Bundle::from_zip(bytes)?;
        return load_bundle(&bundle, verify_crc);
    }
    let trimmed = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
    if trimmed.iter().copied().find(|b| !matches!(b, b' ' | b'\t' | b'\r' | b'\n')) == Some(b'{') {
        return Err(
            "A .model3.json manifest references external .moc3 and texture files; load it with p2l_model_load_file / p2l_rig_load_file (or pack it as a .zip / QDPREVIEW bundle)."
                .to_string(),
        );
    }
    Err("Not a .p2lrt, .moc3, QDPREVIEW or .zip model".to_string())
}

/// Loads a `.p2lrt`, `.model3.json`, `.moc3`, `.zip`, `QDPREVIEW` file or model directory from disk.
///
/// When given a `.moc3` file directly, resolves its companion `.model3.json` manifest (if one in the
/// same or parent directory references it) or auto-discovers sibling texture folders (`<stem>.2048/`,
/// `textures/`, `texture_XX.png`) and `.cdi3.json` / `.physics3.json` / `.pose3.json` / `.motion3.json`
/// / `.exp3.json` companion assets.
pub fn load_file(path: &Path, verify_crc: bool) -> std::result::Result<(Rig, Option<CubismModelData>), String> {
    if path.is_file() {
        // Peek only the first 9 bytes to avoid reading large .moc3 files twice when resolving a sibling manifest.
        let mut magic = [0u8; 9];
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
        if head.starts_with(QDPREVIEW_MAGIC) || head.starts_with(ZIP_MAGIC) {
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
                ".moc3 targets moc version {raw_moc_version}, which is newer than the installed Live2DCubismCore (max version {latest}). Please install a newer Cubism SDK."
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

    // --- Parameters ---
    let (mut parameters, snaps) = unsafe {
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
    };
    let param_by_id: HashMap<String, usize> = parameters
        .iter()
        .enumerate()
        .map(|(i, p)| (p.id.clone(), i))
        .collect();

    // --- Parts & Core 5.3 Offscreens ---
    let (mut parts, default_part_opacities, part_parents, offscreen_owners, offscreen_parent_offscreen, part_active_offscreen) = unsafe {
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

        (parts, default_ops, raw_parents, owners, parent_off, active_per_part)
    };
    let _ = part_parents;
    let part_by_id: HashMap<String, usize> = parts.iter().enumerate().map(|(i, p)| (p.id.clone(), i)).collect();

    // --- Drawables / Meshes ---
    let (meshes, drawable_target_offscreen, max_tex_index) = unsafe {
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
    };
    // Ensure invalid mask indices on offscreens are filtered against meshes.len().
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

    let mut textures: Vec<Texture> = Vec::new();
    let mut physics_fps = 0.0f32;
    let mut physics: Vec<PhysicsGroup> = Vec::new();
    let mut initial_gravity = (0.0f32, -1.0f32);
    let mut initial_wind = (0.0f32, 0.0f32);
    let mut clips: Vec<Clip> = Vec::new();
    let mut clip_sounds: Vec<CString> = Vec::new();
    let mut roles: Vec<Role> = Vec::new();
    let mut gui: Option<Gui> = (!snaps.is_empty()).then(|| Gui { snaps: snaps.clone(), joysticks: Vec::new(), nodes: Vec::new() });
    let mut meta: Vec<(String, String)> = vec![
        ("format".to_string(), "cubism".to_string()),
        ("moc_version".to_string(), moc_version.to_string()),
    ];
    let mut expressions: Vec<Expression> = Vec::new();
    let mut hit_areas: Vec<(String, String, Vec<usize>)> = Vec::new();
    let mut user_data: Vec<(usize, String)> = Vec::new();
    let mut poses: Vec<PoseGroup> = Vec::new();
    let mut pose_fade_in = 0.5f32;
    let mut layout: Vec<(CString, f32)> = Vec::new();

    if let (Some((manifest, base_dir)), Some(bundle)) = (manifest_ctx, bundle) {
        if let Some(refs) = manifest.get("FileReferences") {
            // Textures
            if let Some(tex_arr) = refs.get("Textures").and_then(JsonValue::as_array) {
                for item in tex_arr {
                    if let Some(rel) = item.as_str() {
                        let loaded = join_rel(base_dir, rel)
                            .ok()
                            .and_then(|resolved| bundle.read(&resolved))
                            .and_then(|bytes| png_dimensions(&bytes).map(|(w, h)| (w, h, bytes)));
                        if let Some((w, h, bytes)) = loaded {
                            textures.push(Texture {
                                width: w,
                                height: h,
                                kind: TextureKind::Png,
                                data: bytes,
                                uri: rel.to_string(),
                            });
                        } else {
                            textures.push(Texture {
                                width: 0,
                                height: 0,
                                kind: TextureKind::External,
                                data: Vec::new(),
                                uri: rel.to_string(),
                            });
                        }
                    }
                }
            }

            // DisplayInfo (.cdi3.json)
            if let Some(cdi_rel) = refs.str_field("DisplayInfo") {
                if let Ok(path) = join_rel(base_dir, cdi_rel) {
                    if let Some(bytes) = bundle.read(&path) {
                        if let Ok(cdi) = JsonValue::parse(&bytes) {
                            gui = Some(parse_cdi3(&cdi, &mut parameters, &mut parts, &param_by_id, &part_by_id, snaps));
                        }
                    }
                }
            }

            // Physics (.physics3.json)
            if let Some(phys_rel) = refs.str_field("Physics") {
                if let Ok(path) = join_rel(base_dir, phys_rel) {
                    if let Some(bytes) = bundle.read(&path) {
                        if let Ok(phys_json) = JsonValue::parse(&bytes) {
                            let (fps, gravity, wind, groups) = parse_physics3(&phys_json, &param_by_id);
                            physics_fps = fps;
                            initial_gravity = gravity;
                            initial_wind = wind;
                            physics = groups;
                        }
                    }
                }
            }

            // Pose (.pose3.json)
            if let Some(pose_rel) = refs.str_field("Pose") {
                if let Ok(path) = join_rel(base_dir, pose_rel) {
                    if let Some(bytes) = bundle.read(&path) {
                        if let Ok(pose_json) = JsonValue::parse(&bytes) {
                            let (fade, parsed_poses) = parse_pose3(&pose_json, &part_by_id);
                            pose_fade_in = fade;
                            poses = parsed_poses;
                        }
                    }
                }
            }

            // UserData (.userdata3.json)
            if let Some(ud_rel) = refs.str_field("UserData") {
                if let Ok(path) = join_rel(base_dir, ud_rel) {
                    if let Some(bytes) = bundle.read(&path) {
                        if let Ok(ud_json) = JsonValue::parse(&bytes) {
                            user_data = parse_userdata3(&ud_json, &mesh_by_id);
                        }
                    }
                }
            }

            let moc_stem = refs
                .str_field("Moc")
                .map(|m| {
                    let base = m.rsplit(['/', '\\']).next().unwrap_or(m);
                    strip_case_insensitive_suffix(base, ".moc3").unwrap_or(base)
                })
                .unwrap_or("");

            // Expressions (.exp3.json)
            if let Some(exp_arr) = refs.get("Expressions").and_then(JsonValue::as_array) {
                let mut used_exp_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
                for (idx, entry) in exp_arr.iter().enumerate() {
                    let Some(file_rel) = entry.str_field("File") else { continue };
                    let raw_name = entry.str_field("Name").unwrap_or("");
                    if let Ok(path) = join_rel(base_dir, file_rel) {
                        if let Some(bytes) = bundle.read(&path) {
                            if let Ok(exp_json) = JsonValue::parse(&bytes) {
                                let base_id = clean_expression_id(raw_name, file_rel, moc_stem, idx);
                                let id = deduplicate_id(base_id, idx, &mut used_exp_ids);
                                let display_name = if !raw_name.is_empty() { raw_name } else { &id };
                                expressions.push(parse_exp3(&exp_json, &id, display_name, &param_by_id));
                            }
                        }
                    }
                }
            }

            // Motions (.motion3.json)
            if let Some(motions_obj) = refs.get("Motions").and_then(JsonValue::as_object) {
                let mut used_clip_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
                for (group_name, group_val) in motions_obj {
                    let Some(arr) = group_val.as_array() else { continue };
                    let group_len = arr.len();
                    for (entry_idx, entry) in arr.iter().enumerate() {
                        let Some(file_rel) = entry.str_field("File") else { continue };
                        let Ok(path) = join_rel(base_dir, file_rel) else { continue };
                        let Some(bytes) = bundle.read(&path) else { continue };
                        let Ok(motion_json) = JsonValue::parse(&bytes) else { continue };

                        let file_base = file_rel.rsplit(['/', '\\']).next().unwrap_or(file_rel);
                        let stem = strip_case_insensitive_suffix(file_base, ".motion3.json")
                            .or_else(|| strip_case_insensitive_suffix(file_base, ".json"))
                            .unwrap_or(file_base);
                        let explicit_name = entry.str_field("Name").filter(|n| !n.is_empty());
                        let base_id = if let Some(n) = explicit_name {
                            let n_base = n.rsplit(['/', '\\']).next().unwrap_or(n);
                            strip_case_insensitive_suffix(n_base, ".motion3.json")
                                .or_else(|| strip_case_insensitive_suffix(n_base, ".json"))
                                .unwrap_or(n)
                                .to_string()
                        } else if group_name.is_empty() {
                            stem.to_string()
                        } else if group_len == 1 {
                            group_name.clone()
                        } else {
                            format!("{group_name}_{entry_idx}")
                        };
                        let id = deduplicate_id(base_id, entry_idx, &mut used_clip_ids);
                        let display_name = explicit_name.unwrap_or(stem).to_string();
                        let fade_in_override = entry.f32_field("FadeInTime").filter(|&v| v >= 0.0);
                        let fade_out_override = entry.f32_field("FadeOutTime").filter(|&v| v >= 0.0);
                        let sound = entry.str_field("Sound").unwrap_or("");
                        let clip = parse_motion3(
                            &motion_json,
                            id,
                            display_name,
                            group_name.clone(),
                            fade_in_override,
                            fade_out_override,
                            &param_by_id,
                            &part_by_id,
                        );
                        clips.push(clip);
                        clip_sounds.push(c_string_clean(sound));
                    }
                }
            }
        }

        // Groups -> Roles
        if let Some(groups_arr) = manifest.get("Groups").and_then(JsonValue::as_array) {
            for g in groups_arr {
                let target = g.str_field("Target").unwrap_or("Parameter");
                if target != "Parameter" {
                    continue;
                }
                let Some(name) = g.str_field("Name") else { continue };
                let Some(ids) = g.get("Ids").and_then(JsonValue::as_array) else { continue };
                let indices: Vec<usize> = ids
                    .iter()
                    .filter_map(|v| v.as_str().and_then(|id| param_by_id.get(id).copied()))
                    .collect();
                if !indices.is_empty() {
                    add_or_merge_role(&mut roles, name, indices);
                }
            }
        }

        // HitAreas: `.model3.json` maps logical `Name` (e.g. "Head", "Body") to target ArtMesh `Id`.
        if let Some(hit_arr) = manifest.get("HitAreas").and_then(JsonValue::as_array) {
            for h in hit_arr {
                let raw_id = h.str_field("Id").unwrap_or("");
                let raw_name = h.str_field("Name").unwrap_or("");
                let (mesh_idx, logical_name) = if let Some(&m) = mesh_by_id.get(raw_id) {
                    let label = if !raw_name.is_empty() { raw_name } else { raw_id };
                    (Some(m), label)
                } else if let Some(&m) = mesh_by_id.get(raw_name) {
                    let label = if !raw_id.is_empty() { raw_id } else { raw_name };
                    (Some(m), label)
                } else {
                    (None, "")
                };
                if let Some(m) = mesh_idx {
                    if let Some(existing) = hit_areas.iter_mut().find(|(aid, _, _)| aid == logical_name) {
                        if !existing.2.contains(&m) {
                            existing.2.push(m);
                        }
                    } else {
                        hit_areas.push((logical_name.to_string(), logical_name.to_string(), vec![m]));
                    }
                }
            }
        }

        // Layout
        if let Some(layout_obj) = manifest.get("Layout").and_then(JsonValue::as_object) {
            for (k, v) in layout_obj {
                if let Some(num) = v.as_f32() {
                    meta.push((format!("layout.{k}"), num.to_string()));
                    layout.push((c_string_clean(k), num));
                }
            }
        }
    } else if let Some(bundle) = bundle {
        // Bare .moc3 opened without a .model3.json: auto-discover companion textures and Cubism JSON
        // sidecars (`.cdi3.json`, `.physics3.json`, `.pose3.json`, `.userdata3.json`, `.exp3.json`, `.motion3.json`)
        // inside the bundle / directory so bare .moc3 models render and animate seamlessly.
        let moc_rel = moc_entry_rel.unwrap_or("");
        let base_dir = parent_rel(moc_rel);
        let moc_file = moc_rel.rsplit('/').next().unwrap_or(moc_rel);
        let moc_stem = strip_case_insensitive_suffix(moc_file, ".moc3").unwrap_or(moc_file);
        let all_files = bundle.list_files();
        let scoped: Vec<String> = all_files
            .into_iter()
            .filter(|f| {
                if base_dir.is_empty() {
                    true
                } else {
                    f.starts_with(base_dir)
                        && f.as_bytes().get(base_dir.len()) == Some(&b'/')
                }
            })
            .collect();

        let moc_rel_lower = moc_rel.to_ascii_lowercase();
        let multi_model_dir = scoped.iter().any(|f| {
            let lower = f.to_ascii_lowercase();
            lower.ends_with(".model3.json")
                || (lower.ends_with(".moc3") && lower != moc_rel_lower)
        });

        // 1. Companion texture pages
        let discovered_tex_paths = discover_moc_textures(&scoped, base_dir, moc_stem, multi_model_dir);
        for rel in discovered_tex_paths {
            if let Some(bytes) = bundle.read(&rel) {
                let (w, h) = png_dimensions(&bytes).unwrap_or((0, 0));
                textures.push(Texture {
                    width: w,
                    height: h,
                    kind: TextureKind::Png,
                    data: bytes,
                    uri: rel,
                });
            }
        }

        // 2. DisplayInfo (.cdi3.json)
        if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".cdi3.json", multi_model_dir) {
            if let Some(bytes) = bundle.read(&path) {
                if let Ok(cdi) = JsonValue::parse(&bytes) {
                    gui = Some(parse_cdi3(&cdi, &mut parameters, &mut parts, &param_by_id, &part_by_id, snaps));
                }
            }
        }

        // 3. Physics (.physics3.json)
        if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".physics3.json", multi_model_dir) {
            if let Some(bytes) = bundle.read(&path) {
                if let Ok(phys_json) = JsonValue::parse(&bytes) {
                    let (fps, gravity, wind, groups) = parse_physics3(&phys_json, &param_by_id);
                    physics_fps = fps;
                    initial_gravity = gravity;
                    initial_wind = wind;
                    physics = groups;
                }
            }
        }

        // 4. Pose (.pose3.json)
        if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".pose3.json", multi_model_dir) {
            if let Some(bytes) = bundle.read(&path) {
                if let Ok(pose_json) = JsonValue::parse(&bytes) {
                    let (fade, parsed_poses) = parse_pose3(&pose_json, &part_by_id);
                    pose_fade_in = fade;
                    poses = parsed_poses;
                }
            }
        }

        // 5. UserData (.userdata3.json)
        if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".userdata3.json", multi_model_dir) {
            if let Some(bytes) = bundle.read(&path) {
                if let Ok(ud_json) = JsonValue::parse(&bytes) {
                    user_data = parse_userdata3(&ud_json, &mesh_by_id);
                }
            }
        }

        // 6. Expressions (*.exp3.json)
        let mut used_exp_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
        for (idx, path) in scoped
            .iter()
            .filter(|f| {
                if !f.to_ascii_lowercase().ends_with(".exp3.json") {
                    return false;
                }
                if !multi_model_dir {
                    return true;
                }
                let file_base = f.rsplit('/').next().unwrap_or(f);
                let stem = strip_case_insensitive_suffix(file_base, ".exp3.json").unwrap_or(file_base);
                stem_matches_moc(stem, moc_stem)
            })
            .enumerate()
        {
            if let Some(bytes) = bundle.read(path) {
                if let Ok(exp_json) = JsonValue::parse(&bytes) {
                    let base_id = clean_expression_id("", path, moc_stem, idx);
                    let id = deduplicate_id(base_id, idx, &mut used_exp_ids);
                    expressions.push(parse_exp3(&exp_json, &id, &id, &param_by_id));
                }
            }
        }

        // 7. Motions (*.motion3.json)
        let mut used_clip_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
        for (idx, path) in scoped
            .iter()
            .filter(|f| {
                if !f.to_ascii_lowercase().ends_with(".motion3.json") {
                    return false;
                }
                if !multi_model_dir {
                    return true;
                }
                let file_base = f.rsplit('/').next().unwrap_or(f);
                let stem = strip_case_insensitive_suffix(file_base, ".motion3.json").unwrap_or(file_base);
                stem_matches_moc(stem, moc_stem)
            })
            .enumerate()
        {
            if let Some(bytes) = bundle.read(path) {
                if let Ok(motion_json) = JsonValue::parse(&bytes) {
                    let file_base = path.rsplit('/').next().unwrap_or(path);
                    let stem = strip_case_insensitive_suffix(file_base, ".motion3.json")
                        .unwrap_or(file_base);
                    let group = if stem.to_ascii_lowercase().contains("idle")
                        || path.to_ascii_lowercase().contains("/idle/")
                    {
                        "Idle".to_string()
                    } else {
                        String::new()
                    };
                    let id = deduplicate_id(stem.to_string(), idx, &mut used_clip_ids);
                    let clip = parse_motion3(
                        &motion_json,
                        id,
                        stem.to_string(),
                        group,
                        None,
                        None,
                        &param_by_id,
                        &part_by_id,
                    );
                    clips.push(clip);
                    clip_sounds.push(c_string_clean(""));
                }
            }
        }
    }

    // Ensure textures cover every page referenced by drawables even for standalone .moc3 files.
    if max_tex_index >= 0 {
        let needed = (max_tex_index as usize) + 1;
        while textures.len() < needed {
            let idx = textures.len();
            textures.push(Texture {
                width: 0,
                height: 0,
                kind: TextureKind::External,
                data: Vec::new(),
                uri: format!("texture_{idx:02}.png"),
            });
        }
    }

    // Auto-bind standard Cubism parameter roles (AngleX/Y/Z, BodyAngleX, EyeBallX/Y, Breath, EyeBlink, LipSync)
    // whenever not already declared by .model3.json Groups, matching official Cubism LAppModel defaults.
    populate_standard_cubism_roles(&mut roles, &param_by_id);

    // Fallback semantic hit-area clustering for legacy .moc3 models that declare no HitAreas.
    if hit_areas.is_empty() {
        populate_fallback_hit_areas(&mut hit_areas, &meshes, &parts);
    }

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
        textures,
        physics_fps,
        physics_gravity: [initial_gravity.0, initial_gravity.1],
        physics_wind: [initial_wind.0, initial_wind.1],
        physics,
        clips,
        roles,
        gui,
        meta,
        extensions: Extensions::default(),
        expressions,
        hit_areas,
        user_data,
        poses,
        pose_fade_in,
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

fn add_or_merge_role(roles: &mut Vec<Role>, name: &str, indices: Vec<usize>) {
    if let Some(existing) = roles.iter_mut().find(|r| r.role == name) {
        for idx in indices {
            if !existing.parameters.contains(&idx) {
                existing.parameters.push(idx);
            }
        }
    } else {
        roles.push(Role { role: name.to_string(), parameters: indices });
    }
}

fn populate_standard_cubism_roles(roles: &mut Vec<Role>, param_by_id: &HashMap<String, usize>) {
    const DEFAULTS: &[(&str, &[&str])] = &[
        ("EyeBlink", &["ParamEyeLOpen", "ParamEyeROpen", "PARAM_EYE_L_OPEN", "PARAM_EYE_R_OPEN"]),
        ("LipSync", &["ParamMouthOpenY", "PARAM_MOUTH_OPEN_Y"]),
        ("Breath", &["ParamBreath", "PARAM_BREATH"]),
        ("AngleX", &["ParamAngleX", "PARAM_ANGLE_X"]),
        ("AngleY", &["ParamAngleY", "PARAM_ANGLE_Y"]),
        ("AngleZ", &["ParamAngleZ", "PARAM_ANGLE_Z"]),
        ("BodyAngleX", &["ParamBodyAngleX", "PARAM_BODY_ANGLE_X"]),
        ("EyeBallX", &["ParamEyeBallX", "PARAM_EYE_BALL_X"]),
        ("EyeBallY", &["ParamEyeBallY", "PARAM_EYE_BALL_Y"]),
    ];
    for &(role_name, candidates) in DEFAULTS {
        if roles.iter().any(|r| r.role == role_name) {
            continue;
        }
        let found: Vec<usize> = candidates
            .iter()
            .filter_map(|id| param_by_id.get(*id).copied())
            .collect();
        if !found.is_empty() {
            roles.push(Role { role: role_name.to_string(), parameters: found });
        }
    }
}

/// Clusters visible meshes into basic Head / Body / Hand hit areas when a legacy Cubism model defines none.
fn populate_fallback_hit_areas(
    hit_areas: &mut Vec<(String, String, Vec<usize>)>,
    meshes: &[Mesh],
    parts: &[Part],
) {
    let mut part_for_mesh: Vec<Option<&str>> = vec![None; meshes.len()];
    for part in parts {
        let label = if !part.name.is_empty() { part.name.as_str() } else { part.id.as_str() };
        for child in &part.children {
            if let Child::Mesh(m) = *child {
                if m < part_for_mesh.len() {
                    part_for_mesh[m] = Some(label);
                }
            }
        }
    }
    let mut head = Vec::new();
    let mut body = Vec::new();
    let mut hand = Vec::new();
    for (m, mesh) in meshes.iter().enumerate() {
        if !mesh.visible {
            continue;
        }
        let hay = format!(
            "{} {} {}",
            mesh.id.to_ascii_lowercase(),
            mesh.name.to_ascii_lowercase(),
            part_for_mesh[m].unwrap_or("").to_ascii_lowercase()
        );
        if hay.contains("hand") || hay.contains("arm") || hay.contains("finger") || hay.contains("手") || hay.contains("腕") {
            hand.push(m);
        } else if hay.contains("head") || hay.contains("face") || hay.contains("hair") || hay.contains("eye")
            || hay.contains("cheek") || hay.contains("ear") || hay.contains("顔") || hay.contains("頭") || hay.contains("髪")
        {
            head.push(m);
        } else if hay.contains("body") || hay.contains("chest") || hay.contains("bust") || hay.contains("cloth")
            || hay.contains("shirt") || hay.contains("skirt") || hay.contains("neck") || hay.contains("torso")
            || hay.contains("体") || hay.contains("服") || hay.contains("胸")
        {
            body.push(m);
        }
    }
    if !head.is_empty() {
        hit_areas.push(("HitAreaHead".to_string(), "Head".to_string(), head));
    }
    if !body.is_empty() {
        hit_areas.push(("HitAreaBody".to_string(), "Body".to_string(), body));
    }
    if !hand.is_empty() {
        hit_areas.push(("HitAreaHand".to_string(), "Hand".to_string(), hand));
    }
}

fn parse_cdi3(
    cdi: &JsonValue,
    parameters: &mut [Parameter],
    parts: &mut [Part],
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
    snaps: Vec<(usize, Vec<f32>)>,
) -> Gui {
    let mut group_order: Vec<(String, String)> = Vec::new();
    let mut group_members: HashMap<String, Vec<usize>> = HashMap::new();
    let mut ungrouped: Vec<usize> = Vec::new();

    if let Some(groups) = cdi.get("ParameterGroups").and_then(JsonValue::as_array) {
        for g in groups {
            if let Some(id) = g.str_field("Id") {
                let name = g.str_field("Name").filter(|s| !s.is_empty()).unwrap_or(id);
                group_order.push((id.to_string(), name.to_string()));
            }
        }
    }

    let mut seen_param = vec![false; parameters.len()];
    if let Some(params) = cdi.get("Parameters").and_then(JsonValue::as_array) {
        for entry in params {
            let Some(id) = entry.str_field("Id") else { continue };
            let Some(&p_idx) = param_by_id.get(id) else { continue };
            if let Some(name) = entry.str_field("Name").filter(|s| !s.is_empty()) {
                parameters[p_idx].name = name.to_string();
            }
            seen_param[p_idx] = true;
            let gid = entry.str_field("GroupId").unwrap_or("");
            if !gid.is_empty() && group_order.iter().any(|(g, _)| g == gid) {
                group_members.entry(gid.to_string()).or_default().push(p_idx);
            } else {
                ungrouped.push(p_idx);
            }
        }
    }
    for (p_idx, &seen) in seen_param.iter().enumerate() {
        if !seen {
            ungrouped.push(p_idx);
        }
    }

    if let Some(part_arr) = cdi.get("Parts").and_then(JsonValue::as_array) {
        for entry in part_arr {
            let Some(id) = entry.str_field("Id") else { continue };
            let Some(&part_idx) = part_by_id.get(id) else { continue };
            if let Some(name) = entry.str_field("Name").filter(|s| !s.is_empty()) {
                parts[part_idx].name = name.to_string();
            }
        }
    }

    let mut joysticks: Vec<(usize, usize)> = Vec::new();
    if let Some(comb) = cdi.get("CombinedParameters").and_then(JsonValue::as_array) {
        for pair in comb {
            if let Some(arr) = pair.as_array() {
                if arr.len() >= 2 {
                    if let (Some(a), Some(b)) = (
                        arr[0].as_str().and_then(|id| param_by_id.get(id).copied()),
                        arr[1].as_str().and_then(|id| param_by_id.get(id).copied()),
                    ) {
                        joysticks.push((a, b));
                    }
                }
            }
        }
    }

    let mut nodes: Vec<GuiNode> = Vec::new();
    for (gid, gname) in &group_order {
        let members = group_members.get(gid).map_or(&[][..], |v| &v[..]);
        nodes.push(GuiNode {
            parameter: None,
            id: gid.clone(),
            name: gname.clone(),
            open: true,
            label: GuiLabel::None,
            children: members.len(),
        });
        for &p_idx in members {
            nodes.push(GuiNode {
                parameter: Some(p_idx),
                id: parameters[p_idx].id.clone(),
                name: parameters[p_idx].name.clone(),
                open: true,
                label: GuiLabel::None,
                children: 0,
            });
        }
    }
    for p_idx in ungrouped {
        nodes.push(GuiNode {
            parameter: Some(p_idx),
            id: parameters[p_idx].id.clone(),
            name: parameters[p_idx].name.clone(),
            open: true,
            label: GuiLabel::None,
            children: 0,
        });
    }

    Gui { snaps, joysticks, nodes }
}

fn parse_physics3(phys: &JsonValue, param_by_id: &HashMap<String, usize>) -> (f32, (f32, f32), (f32, f32), Vec<PhysicsGroup>) {
    let mut fps = 0.0f32;
    let mut gravity = (0.0f32, -1.0f32);
    let mut wind = (0.0f32, 0.0f32);
    let mut names: HashMap<String, String> = HashMap::new();
    if let Some(meta) = phys.get("Meta") {
        fps = meta.f32_field("Fps").unwrap_or(0.0).max(0.0);
        if let Some(g) = meta.get("EffectiveForces").and_then(|e| e.get("Gravity")) {
            gravity = (g.f32_field("X").unwrap_or(0.0), g.f32_field("Y").unwrap_or(-1.0));
        }
        if let Some(w) = meta.get("EffectiveForces").and_then(|e| e.get("Wind")) {
            wind = (w.f32_field("X").unwrap_or(0.0), w.f32_field("Y").unwrap_or(0.0));
        }
        if let Some(dict) = meta.get("PhysicsDictionary").and_then(JsonValue::as_array) {
            for d in dict {
                if let (Some(id), Some(name)) = (d.str_field("Id"), d.str_field("Name")) {
                    names.insert(id.to_string(), name.to_string());
                }
            }
        }
    }

    let parse_input_source = |s: Option<&str>| -> PhysicsSource {
        match s {
            Some("Y") => PhysicsSource::Y,
            Some("Angle") => PhysicsSource::Angle,
            _ => PhysicsSource::X,
        }
    };
    let parse_output_source = |s: Option<&str>| -> PhysicsSource {
        match s {
            Some("X") => PhysicsSource::X,
            Some("Y") => PhysicsSource::Y,
            _ => PhysicsSource::Angle,
        }
    };

    let mut groups = Vec::new();
    if let Some(settings) = phys.get("PhysicsSettings").and_then(JsonValue::as_array) {
        for (idx, g) in settings.iter().enumerate() {
            let id = g.str_field("Id").map_or_else(|| format!("PhysicsSetting{}", idx + 1), str::to_string);
            let name = names.get(&id).cloned().unwrap_or_else(|| id.clone());

            let mut inputs = Vec::new();
            if let Some(in_arr) = g.get("Input").and_then(JsonValue::as_array) {
                for inp in in_arr {
                    let pid = inp.get("Source").and_then(|s| s.str_field("Id")).or_else(|| inp.str_field("Id"));
                    let Some(pid) = pid else { continue };
                    let Some(&parameter) = param_by_id.get(pid) else { continue };
                    inputs.push(PhysicsInput {
                        parameter,
                        weight: inp.f32_field("Weight").unwrap_or(0.0),
                        source: parse_input_source(inp.str_field("Type")),
                        reflect: inp.bool_field("Reflect").unwrap_or(false),
                    });
                }
            }

            let mut outputs = Vec::new();
            if let Some(out_arr) = g.get("Output").and_then(JsonValue::as_array) {
                for out in out_arr {
                    let pid = out.get("Destination").and_then(|d| d.str_field("Id")).or_else(|| out.str_field("Id"));
                    let Some(pid) = pid else { continue };
                    let Some(&parameter) = param_by_id.get(pid) else { continue };
                    outputs.push(PhysicsOutput {
                        parameter,
                        vertex: out.get("VertexIndex").and_then(JsonValue::as_usize).unwrap_or(1),
                        scale: out.f32_field("Scale").unwrap_or(1.0),
                        weight: out.f32_field("Weight").unwrap_or(0.0),
                        source: parse_output_source(out.str_field("Type")),
                        reflect: out.bool_field("Reflect").unwrap_or(false),
                    });
                }
            }

            let mut segments = Vec::new();
            if let Some(verts) = g.get("Vertices").and_then(JsonValue::as_array) {
                for v in verts.iter().skip(1) {
                    segments.push(PhysicsSegment {
                        length: v.f32_field("Radius").unwrap_or(0.0),
                        mobility: v.f32_field("Mobility").unwrap_or(1.0),
                        delay: v.f32_field("Delay").unwrap_or(1.0),
                        acceleration: v.f32_field("Acceleration").unwrap_or(1.0),
                    });
                }
            }

            let norm = g.get("Normalization");
            let pos = norm.and_then(|n| n.get("Position"));
            let ang = norm.and_then(|n| n.get("Angle"));
            let normalization = Normalization {
                position_min: pos.and_then(|p| p.f32_field("Minimum")).unwrap_or(0.0),
                position_default: pos.and_then(|p| p.f32_field("Default")).unwrap_or(0.0),
                position_max: pos.and_then(|p| p.f32_field("Maximum")).unwrap_or(0.0),
                angle_min: ang.and_then(|a| a.f32_field("Minimum")).unwrap_or(0.0),
                angle_default: ang.and_then(|a| a.f32_field("Default")).unwrap_or(0.0),
                angle_max: ang.and_then(|a| a.f32_field("Maximum")).unwrap_or(0.0),
            };

            groups.push(PhysicsGroup { id, name, inputs, outputs, segments, normalization });
        }
    }
    (fps, gravity, wind, groups)
}

fn parse_pose3(pose_json: &JsonValue, part_by_id: &HashMap<String, usize>) -> (f32, Vec<PoseGroup>) {
    let fade = pose_json.f32_field("FadeInTime").filter(|&f| f >= 0.0).unwrap_or(0.5);
    let mut groups = Vec::new();
    if let Some(arr) = pose_json.get("Groups").and_then(JsonValue::as_array) {
        for group_val in arr {
            let Some(entries_arr) = group_val.as_array() else { continue };
            let mut entries = Vec::new();
            for item in entries_arr {
                let Some(id) = item.str_field("Id") else { continue };
                let Some(&part_idx) = part_by_id.get(id) else { continue };
                let links = item
                    .get("Link")
                    .and_then(JsonValue::as_array)
                    .map(|larr| {
                        larr.iter()
                            .filter_map(|l| l.as_str().and_then(|lid| part_by_id.get(lid).copied()))
                            .collect()
                    })
                    .unwrap_or_default();
                entries.push((part_idx, links));
            }
            if !entries.is_empty() {
                groups.push(PoseGroup { entries });
            }
        }
    }
    (fade, groups)
}

fn parse_userdata3(ud_json: &JsonValue, mesh_by_id: &HashMap<String, usize>) -> Vec<(usize, String)> {
    let mut out = Vec::new();
    if let Some(arr) = ud_json.get("UserData").and_then(JsonValue::as_array) {
        for entry in arr {
            let target = entry.str_field("Target").unwrap_or("ArtMesh");
            if target != "ArtMesh" {
                continue;
            }
            let (Some(id), Some(val)) = (entry.str_field("Id"), entry.str_field("Value")) else { continue };
            if let Some(&mesh_idx) = mesh_by_id.get(id) {
                out.push((mesh_idx, val.to_string()));
            }
        }
    }
    out
}

fn parse_exp3(exp_json: &JsonValue, id: &str, name: &str, param_by_id: &HashMap<String, usize>) -> Expression {
    let fade_in = exp_json.f32_field("FadeInTime").filter(|&v| v >= 0.0).unwrap_or(1.0);
    let fade_out = exp_json.f32_field("FadeOutTime").filter(|&v| v >= 0.0).unwrap_or(1.0);
    let mut parameters = Vec::new();
    if let Some(arr) = exp_json.get("Parameters").and_then(JsonValue::as_array) {
        for item in arr {
            let Some(pid) = item.str_field("Id") else { continue };
            let Some(&p_idx) = param_by_id.get(pid) else { continue };
            let val = item.f32_field("Value").unwrap_or(0.0);
            let blend = match item.str_field("Blend").unwrap_or("Add") {
                "Multiply" => ExprBlend::Multiply,
                "Overwrite" => ExprBlend::Overwrite,
                _ => ExprBlend::Add,
            };
            parameters.push((p_idx, blend, val));
        }
    }
    Expression { id: id.to_string(), name: name.to_string(), fade_in, fade_out, parameters }
}

#[allow(clippy::too_many_arguments)]
fn parse_motion3(
    motion_json: &JsonValue,
    id: String,
    name: String,
    group: String,
    fade_in_override: Option<f32>,
    fade_out_override: Option<f32>,
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
) -> Clip {
    let meta = motion_json.get("Meta");
    let duration = meta.and_then(|m| m.f32_field("Duration")).unwrap_or(0.0).max(0.0);
    let fps = meta.and_then(|m| m.f32_field("Fps")).unwrap_or(30.0).max(1.0);
    let looping = meta.and_then(|m| m.bool_field("Loop")).unwrap_or(false);
    let fade_in = fade_in_override.or_else(|| meta.and_then(|m| m.f32_field("FadeInTime")).filter(|&v| v >= 0.0));
    let fade_out = fade_out_override.or_else(|| meta.and_then(|m| m.f32_field("FadeOutTime")).filter(|&v| v >= 0.0));

    let mut curves = Vec::new();
    let mut extras = ClipExtras::default();

    if let Some(curves_arr) = motion_json.get("Curves").and_then(JsonValue::as_array) {
        for c in curves_arr {
            let target = c.str_field("Target").unwrap_or("Parameter");
            let Some(cid) = c.str_field("Id") else { continue };
            let Some(seg_vals) = c.get("Segments").and_then(JsonValue::as_array) else { continue };
            let nums: Vec<f32> = seg_vals.iter().filter_map(JsonValue::as_f32).collect();
            let Some((start_time, start_value, segments)) = parse_motion_segments(&nums) else { continue };
            let c_fade_in = c.f32_field("FadeInTime").filter(|&v| v >= 0.0);
            let c_fade_out = c.f32_field("FadeOutTime").filter(|&v| v >= 0.0);

            match target {
                "Parameter" => {
                    let Some(&p_idx) = param_by_id.get(cid) else { continue };
                    let curve_index = curves.len();
                    curves.push(Curve { parameter: p_idx, start_time, start_value, segments });
                    if c_fade_in.is_some() || c_fade_out.is_some() {
                        extras.fades.push((curve_index, c_fade_in, c_fade_out));
                    }
                }
                "PartOpacity" => {
                    let Some(&part_idx) = part_by_id.get(cid) else { continue };
                    extras.curves.push(TargetCurve {
                        target: CurveTarget::PartOpacity(part_idx),
                        fade_in: c_fade_in,
                        fade_out: c_fade_out,
                        curve: Curve { parameter: 0, start_time, start_value, segments },
                    });
                }
                "Model" => {
                    let target_kind = match cid {
                        "Opacity" => Some(CurveTarget::ModelOpacity),
                        "EyeBlink" => Some(CurveTarget::EyeBlink),
                        "LipSync" => Some(CurveTarget::LipSync),
                        _ => None,
                    };
                    if let Some(tk) = target_kind {
                        extras.curves.push(TargetCurve {
                            target: tk,
                            fade_in: c_fade_in,
                            fade_out: c_fade_out,
                            curve: Curve { parameter: 0, start_time, start_value, segments },
                        });
                    }
                }
                _ => {}
            }
        }
    }

    if let Some(ud_arr) = motion_json.get("UserData").and_then(JsonValue::as_array) {
        for u in ud_arr {
            let time = u.f32_field("Time").unwrap_or(0.0);
            if let Some(val) = u.str_field("Value") {
                extras.events.push((time, val.to_string()));
            }
        }
        extras.events.sort_by(|a, b| a.0.total_cmp(&b.0));
    }

    Clip { id, name, group, duration, fps, looping, fade_in, fade_out, curves, extras }
}

fn parse_motion_segments(nums: &[f32]) -> Option<(f32, f32, Vec<Segment>)> {
    if nums.len() < 2 {
        return None;
    }
    let start_time = nums[0];
    let start_value = nums[1];
    let mut segments = Vec::new();
    let mut i = 2usize;
    while i < nums.len() {
        let kind = nums[i] as i32;
        match kind {
            0 if i + 2 < nums.len() => {
                segments.push(Segment::Linear { time: nums[i + 1], value: nums[i + 2] });
                i += 3;
            }
            1 if i + 6 < nums.len() => {
                segments.push(Segment::Bezier {
                    c1: (nums[i + 1], nums[i + 2]),
                    c2: (nums[i + 3], nums[i + 4]),
                    time: nums[i + 5],
                    value: nums[i + 6],
                });
                i += 7;
            }
            2 if i + 2 < nums.len() => {
                segments.push(Segment::Stepped { time: nums[i + 1], value: nums[i + 2] });
                i += 3;
            }
            3 if i + 2 < nums.len() => {
                segments.push(Segment::InverseStepped { time: nums[i + 1], value: nums[i + 2] });
                i += 3;
            }
            _ => break,
        }
    }
    Some((start_time, start_value, segments))
}

fn strip_case_insensitive_suffix<'a>(s: &'a str, suffix: &str) -> Option<&'a str> {
    let split = s.len().checked_sub(suffix.len())?;
    if s.as_bytes()[split..].eq_ignore_ascii_case(suffix.as_bytes()) {
        s.get(..split)
    } else {
        None
    }
}

pub(super) fn clean_expression_id(raw_name: &str, file_rel: &str, moc_stem: &str, idx: usize) -> String {
    if !raw_name.is_empty()
        && !raw_name.contains('/')
        && !raw_name.contains('\\')
        && strip_case_insensitive_suffix(raw_name, ".json").is_none()
    {
        return raw_name.to_string();
    }
    let source = if !raw_name.is_empty() { raw_name } else { file_rel };
    let base = source.rsplit(['/', '\\']).next().unwrap_or(source);
    let mut stem = strip_case_insensitive_suffix(base, ".exp3.json")
        .or_else(|| strip_case_insensitive_suffix(base, ".json"))
        .unwrap_or(base);
    if !moc_stem.is_empty()
        && stem.len() > moc_stem.len() + 1
        && stem.as_bytes()[..moc_stem.len()].eq_ignore_ascii_case(moc_stem.as_bytes())
        && stem.as_bytes()[moc_stem.len()] == b'.'
    {
        if let Some(rest) = stem.get(moc_stem.len() + 1..) {
            stem = rest;
        }
    }
    if stem.is_empty() {
        format!("exp_{idx}")
    } else {
        stem.to_string()
    }
}

fn deduplicate_id(candidate: String, idx: usize, used: &mut std::collections::HashSet<String>) -> String {
    if used.insert(candidate.clone()) {
        return candidate;
    }
    let mut n = idx;
    loop {
        let alt = format!("{candidate}_{n}");
        if used.insert(alt.clone()) {
            return alt;
        }
        n += 1;
    }
}

fn rel_from_base<'a>(path: &'a str, base_dir: &str) -> &'a str {
    if base_dir.is_empty() {
        path
    } else {
        path.strip_prefix(base_dir)
            .and_then(|s| s.strip_prefix('/'))
            .unwrap_or(path)
    }
}

fn stem_matches_moc(stem: &str, moc_stem: &str) -> bool {
    if moc_stem.is_empty() {
        return false;
    }
    let stem_lower = stem.to_ascii_lowercase();
    let moc_lower = moc_stem.to_ascii_lowercase();
    if stem_lower == moc_lower {
        return true;
    }
    stem_lower
        .strip_prefix(&moc_lower)
        .and_then(|rest| rest.chars().next())
        .is_some_and(|c| matches!(c, '.' | '_' | '-' | ' '))
}

fn pick_companion_json(
    scoped: &[String],
    base_dir: &str,
    moc_stem: &str,
    suffix: &str,
    restrict_to_stem: bool,
) -> Option<String> {
    let exact_name = format!("{moc_stem}{suffix}").to_ascii_lowercase();
    let mut best: Option<(u8, usize, String)> = None;
    for path in scoped {
        let lower = path.to_ascii_lowercase();
        if !lower.ends_with(suffix) {
            continue;
        }
        let rel = rel_from_base(path, base_dir);
        let depth = rel.matches('/').count();
        let fname = rel.rsplit('/').next().unwrap_or(rel).to_ascii_lowercase();
        if restrict_to_stem && (moc_stem.is_empty() || depth != 0 || fname != exact_name) {
            continue;
        }
        let rank = if depth == 0 && fname == exact_name {
            0
        } else if depth == 0 {
            1
        } else if fname == exact_name {
            2
        } else {
            3
        };
        let replace = match &best {
            None => true,
            Some((br, bd, bp)) => (rank, depth, path.as_str()) < (*br, *bd, bp.as_str()),
        };
        if replace {
            best = Some((rank, depth, path.clone()));
        }
    }
    best.map(|(_, _, p)| p)
}

pub(crate) fn texture_sort_key(rel_path: &str) -> (u32, String) {
    let fname = rel_path.rsplit('/').next().unwrap_or(rel_path);
    let stem = strip_case_insensitive_suffix(fname, ".png").unwrap_or(fname);
    // Extract trailing digits (e.g. `texture_00` -> 0, `texture_01` -> 1, `贴图01` -> 1) so pages align with drawable texture indices.
    let digit_start = stem.trim_end_matches(|c: char| c.is_ascii_digit()).len();
    let num = stem
        .get(digit_start..)
        .filter(|s| !s.is_empty())
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(u32::MAX);
    (num, rel_path.to_ascii_lowercase())
}

pub(crate) fn discover_moc_textures(
    scoped: &[String],
    base_dir: &str,
    moc_stem: &str,
    restrict_to_stem: bool,
) -> Vec<String> {
    use std::cmp::Reverse;
    use std::collections::BTreeMap;

    let stem_prefix = format!("{}.", moc_stem.to_ascii_lowercase());
    let mut tier0: BTreeMap<String, (u64, Vec<String>)> = BTreeMap::new(); // `<stem>.<digits>/*.png` grouped by dir
    let mut tier1: BTreeMap<String, Vec<String>> = BTreeMap::new(); // `textures/*.png`, `texture/*.png`, or `<any>/texture_*.png` grouped by dir
    let mut tier2: Vec<String> = Vec::new(); // direct sibling `*.png`

    for path in scoped {
        let lower = path.to_ascii_lowercase();
        if !lower.ends_with(".png") {
            continue;
        }
        let rel = rel_from_base(path, base_dir);
        let rel_lower = rel.to_ascii_lowercase();
        if let Some((first_dir, rest)) = rel_lower.split_once('/') {
            if !rest.contains('/') {
                if !moc_stem.is_empty() && first_dir.starts_with(&stem_prefix) {
                    let res_str = &first_dir[stem_prefix.len()..];
                    if !res_str.is_empty() && res_str.chars().all(|c| c.is_ascii_digit()) {
                        let res = res_str.parse::<u64>().unwrap_or(0);
                        tier0
                            .entry(first_dir.to_string())
                            .or_insert_with(|| (res, Vec::new()))
                            .1
                            .push(path.clone());
                        continue;
                    }
                }
                if restrict_to_stem {
                    let fname = rel.rsplit('/').next().unwrap_or(rel);
                    let fstem = strip_case_insensitive_suffix(fname, ".png").unwrap_or(fname);
                    if (first_dir == "textures" || first_dir == "texture")
                        && stem_matches_moc(fstem, moc_stem)
                    {
                        tier1
                            .entry(first_dir.to_string())
                            .or_default()
                            .push(path.clone());
                    }
                    continue;
                }
                if first_dir == "textures"
                    || first_dir == "texture"
                    || rest.starts_with("texture")
                {
                    tier1
                        .entry(first_dir.to_string())
                        .or_default()
                        .push(path.clone());
                    continue;
                }
            } else if !restrict_to_stem
                && rest.rsplit('/').next().is_some_and(|f| f.starts_with("texture"))
            {
                let rel_dir = parent_rel(&rel_lower).to_string();
                tier1.entry(rel_dir).or_default().push(path.clone());
                continue;
            }
        } else {
            if restrict_to_stem {
                let fstem = strip_case_insensitive_suffix(rel, ".png").unwrap_or(rel);
                if !stem_matches_moc(fstem, moc_stem) {
                    continue;
                }
            }
            tier2.push(path.clone());
        }
    }

    let mut chosen = if !tier0.is_empty() {
        tier0
            .into_iter()
            .min_by_key(|(dir, (res, _))| (Reverse(*res), dir.clone()))
            .map(|(_, (_, paths))| paths)
            .unwrap_or_default()
    } else if !tier1.is_empty() {
        tier1
            .into_iter()
            .min_by_key(|(dir, _)| {
                let name_rank: u8 = if dir == "textures" {
                    0
                } else if dir == "texture" {
                    1
                } else {
                    2
                };
                let depth = dir.matches('/').count();
                let res = dir
                    .rsplit('.')
                    .next()
                    .filter(|s| !s.is_empty() && s.chars().all(|c| c.is_ascii_digit()))
                    .and_then(|s| s.parse::<u64>().ok())
                    .unwrap_or(0);
                (name_rank, depth, Reverse(res), dir.clone())
            })
            .map(|(_, paths)| paths)
            .unwrap_or_default()
    } else {
        tier2
    };
    chosen.sort_by_key(|p| texture_sort_key(p));
    chosen
}
