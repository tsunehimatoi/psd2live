//! Zero-import WebAssembly (`wasm32-unknown-unknown`) bridge for `cubism-host`.
//!
//! Keeps `p2l_runtime.wasm` free of any WebAssembly import requirements (so pure `.p2lrt` instantiation
//! via `new WebAssembly.Instance(module)` or `WebAssembly.instantiate(wasm, {})` needs zero imports),
//! while allowing `p2l.js` to drive `.moc3` / `QDPREVIEW` / `.zip` Cubism bundles in the browser whenever
//! the user supplies official `live2dcubismcore.min.js` (`globalThis.Live2DCubismCore`). MIT License.

use crate::cubism::archive::{join_rel, parent_rel, Bundle, MOC3_MAGIC, QDPREVIEW_MAGIC, ZIP_MAGIC};
use crate::cubism::core::{install_core_api, CubismCoreApi};
use crate::cubism::json::JsonValue;
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CString};
use std::ptr;
use std::sync::{Arc, Mutex, OnceLock};

struct WasmTemplate {
    canvas_size: [f32; 2],
    canvas_origin: [f32; 2],
    ppu: f32,

    _param_id_cstrs: Vec<CString>,
    param_id_ptrs: Vec<*const c_char>,
    param_types: Vec<i32>,
    param_min: Vec<f32>,
    param_max: Vec<f32>,
    param_def: Vec<f32>,
    param_repeats: Vec<i32>,

    _part_id_cstrs: Vec<CString>,
    part_id_ptrs: Vec<*const c_char>,
    part_default_opacities: Vec<f32>,
    part_parents: Vec<i32>,
    part_offscreens: Vec<i32>,

    _draw_id_cstrs: Vec<CString>,
    draw_id_ptrs: Vec<*const c_char>,
    draw_cflags: Vec<u8>,
    draw_tex: Vec<i32>,
    _draw_masks_vecs: Vec<Vec<i32>>,
    draw_mask_counts: Vec<i32>,
    draw_masks_ptrs: Vec<*const i32>,
    draw_vcounts: Vec<i32>,
    _draw_uv_vecs: Vec<Vec<[f32; 2]>>,
    draw_uv_ptrs: Vec<*const [f32; 2]>,
    draw_icounts: Vec<i32>,
    _draw_idx_vecs: Vec<Vec<u16>>,
    draw_idx_ptrs: Vec<*const u16>,
    draw_parent_parts: Vec<i32>,
    draw_blend_modes: Vec<i32>,

    off_owners: Vec<i32>,
    off_cflags: Vec<u8>,
    off_blend_modes: Vec<i32>,
    _off_masks_vecs: Vec<Vec<i32>>,
    off_mask_counts: Vec<i32>,
    off_masks_ptrs: Vec<*const i32>,

    // Initial dynamic frame values
    init_dyn_flags: Vec<u8>,
    init_draw_orders: Vec<i32>,
    init_render_orders: Vec<i32>,
    init_draw_opacities: Vec<f32>,
    init_mul_colors: Vec<[f32; 4]>,
    init_scr_colors: Vec<[f32; 4]>,
    init_off_opacities: Vec<f32>,
    init_off_mul: Vec<[f32; 4]>,
    init_off_scr: Vec<[f32; 4]>,
    init_positions_flat: Vec<f32>,
}

unsafe impl Send for WasmTemplate {}
unsafe impl Sync for WasmTemplate {}

struct WasmInstance {
    template_id: u32,
    template: Arc<WasmTemplate>,
    param_values: Vec<f32>,
    part_opacities: Vec<f32>,
    dyn_flags: Vec<u8>,
    draw_orders: Vec<i32>,
    render_orders: Vec<i32>,
    draw_opacities: Vec<f32>,
    mul_colors: Vec<[f32; 4]>,
    scr_colors: Vec<[f32; 4]>,
    off_opacities: Vec<f32>,
    off_mul: Vec<[f32; 4]>,
    off_scr: Vec<[f32; 4]>,
    /// Contiguous `[x0, y0, x1, y1, ...]` across all drawables in order `0..drawable_count`.
    positions_flat: Vec<f32>,
    position_ptrs: Vec<*const [f32; 2]>,
}

unsafe impl Send for WasmInstance {}
unsafe impl Sync for WasmInstance {}

#[derive(Default)]
struct WasmRegistry {
    core_version: u32,
    pending_template: Option<u32>,
    next_id: u32,
    templates: HashMap<u32, Arc<WasmTemplate>>,
    instances: HashMap<u32, Box<WasmInstance>>,
    temp_proto_instance: Option<u32>,
    last_instance: u32,
}

fn registry() -> &'static Mutex<WasmRegistry> {
    static REG: OnceLock<Mutex<WasmRegistry>> = OnceLock::new();
    REG.get_or_init(|| Mutex::new(WasmRegistry::default()))
}

#[cfg(test)]
pub(crate) fn registry_counts() -> (usize, usize, Option<u32>) {
    let reg = registry().lock().unwrap();
    (reg.templates.len(), reg.instances.len(), reg.pending_template)
}

struct BinaryCursor<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> BinaryCursor<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }
    fn remaining(&self) -> usize {
        self.data.len().saturating_sub(self.pos)
    }
    fn u8(&mut self) -> Option<u8> {
        let v = *self.data.get(self.pos)?;
        self.pos += 1;
        Some(v)
    }
    fn u16(&mut self) -> Option<u16> {
        let end = self.pos.checked_add(2)?;
        let s = self.data.get(self.pos..end)?;
        self.pos = end;
        Some(u16::from_le_bytes([s[0], s[1]]))
    }
    fn i32(&mut self) -> Option<i32> {
        let end = self.pos.checked_add(4)?;
        let s = self.data.get(self.pos..end)?;
        self.pos = end;
        Some(i32::from_le_bytes([s[0], s[1], s[2], s[3]]))
    }
    fn u32(&mut self) -> Option<u32> {
        self.i32().map(|v| v as u32)
    }
    fn f32(&mut self) -> Option<f32> {
        self.u32().map(f32::from_bits)
    }
    fn cstring(&mut self) -> Option<CString> {
        let len = self.u32()? as usize;
        let end = self.pos.checked_add(len)?;
        let s = self.data.get(self.pos..end)?;
        self.pos = end;
        let cleaned: Vec<u8> = s.iter().copied().filter(|&b| b != 0).collect();
        CString::new(cleaned).ok()
    }
}

fn extract_moc3_from_payload(bytes: &[u8]) -> Option<Vec<u8>> {
    if bytes.len() >= 8 && &bytes[..8] == b"P2LRT\0\0\0" {
        return None;
    }
    if bytes.starts_with(MOC3_MAGIC) {
        return Some(bytes.to_vec());
    }
    let bundle = if bytes.starts_with(QDPREVIEW_MAGIC) {
        Bundle::from_qdpreview(bytes).ok()?
    } else if bytes.starts_with(ZIP_MAGIC) {
        Bundle::from_zip(bytes).ok()?
    } else {
        return None;
    };
    let (entry_path, entry_bytes) = bundle.primary_entry().ok()?;
    if entry_bytes.len() >= 8 && &entry_bytes[..8] == b"P2LRT\0\0\0" {
        return None;
    }
    if entry_bytes.starts_with(MOC3_MAGIC) {
        return Some(entry_bytes);
    }
    let manifest = JsonValue::parse(&entry_bytes).ok()?;
    let base_dir = parent_rel(&entry_path);
    let moc_rel = manifest.get("FileReferences")?.str_field("Moc")?;
    let moc_path = join_rel(base_dir, moc_rel).ok()?;
    bundle.read(&moc_path)
}

/// Extracts `.moc3` bytes from a raw `.moc3`, `QDPREVIEW`, or `.zip` bundle into a `p2l_alloc` buffer.
/// Returns null (and writes `0` to `out_len`) if `bytes` is a `.p2lrt` payload or invalid.
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub unsafe extern "C" fn p2l_wasm_extract_moc3(
    bytes_ptr: *const u8,
    bytes_len: usize,
    out_len: *mut usize,
) -> *mut u8 {
    if !out_len.is_null() {
        *out_len = 0;
    }
    if bytes_ptr.is_null() || bytes_len == 0 {
        return ptr::null_mut();
    }
    let data = std::slice::from_raw_parts(bytes_ptr, bytes_len);
    let Some(moc) = extract_moc3_from_payload(data) else {
        return ptr::null_mut();
    };
    let buf = crate::ffi::p2l_alloc(moc.len());
    if buf.is_null() {
        return ptr::null_mut();
    }
    ptr::copy_nonoverlapping(moc.as_ptr(), buf, moc.len());
    if !out_len.is_null() {
        *out_len = moc.len();
    }
    buf
}

/// Registers a parsed `Live2DCubismCore.Model` static + initial-pose descriptor serialized by `p2l.js`
/// right before calling `p2l_rig_load` / `p2l_model_load`. Returns a non-zero template ID on success.
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub unsafe extern "C" fn p2l_wasm_register_moc3(
    desc_ptr: *const u8,
    desc_len: usize,
    core_ver: u32,
) -> u32 {
    if desc_ptr.is_null() || desc_len < 32 {
        return 0;
    }
    let bytes = std::slice::from_raw_parts(desc_ptr, desc_len);
    let Some(tpl) = decode_template(bytes) else {
        return 0;
    };
    install_core_api(wasm_core_api());
    let mut reg = registry().lock().unwrap();
    // Clean up any stale unclaimed template from an earlier aborted load so templates never leak.
    if let Some(prev_tid) = reg.pending_template.take() {
        if let Some(tpl_arc) = reg.templates.get(&prev_tid) {
            if Arc::strong_count(tpl_arc) <= 1 {
                reg.templates.remove(&prev_tid);
            }
        }
    }
    if core_ver != 0 {
        reg.core_version = core_ver;
    } else if reg.core_version == 0 {
        reg.core_version = 0x0500_0000;
    }
    reg.next_id = reg.next_id.wrapping_add(1).max(1);
    let id = reg.next_id;
    reg.templates.insert(id, Arc::new(tpl));
    reg.pending_template = Some(id);
    reg.temp_proto_instance = None;
    reg.last_instance = 0;
    id
}

/// Claims and returns the live `WasmInstance` ID created for the most recent `p2l_rig_load` / `p2l_rig_create`,
/// cleaning up the temporary prototype instance used during `build_from_moc_and_manifest`.
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub extern "C" fn p2l_wasm_last_instance() -> u32 {
    let mut reg = registry().lock().unwrap();
    let claimed = reg.last_instance;
    reg.last_instance = 0;
    if let Some(proto) = reg.temp_proto_instance.take() {
        if proto != claimed {
            reg.instances.remove(&proto);
        }
    }
    claimed
}

/// Writes 12 `u32` WASM memory pointers into `out_ptrs[0..12]` for direct zero-copy TypedArray sync in `p2l.js`:
/// `[param_values, part_opacities, dyn_flags, draw_orders, render_orders, draw_opacities,
///   mul_colors, scr_colors, off_opacities, off_mul, off_scr, positions_flat]`
/// and returns total vertex count across all drawables.
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub unsafe extern "C" fn p2l_wasm_instance_buffers(instance_id: u32, out_ptrs: *mut usize) -> usize {
    if out_ptrs.is_null() {
        return 0;
    }
    let mut reg = registry().lock().unwrap();
    let Some(inst) = reg.instances.get_mut(&instance_id) else {
        return 0;
    };
    let slice = std::slice::from_raw_parts_mut(out_ptrs, 12);
    slice[0] = inst.param_values.as_mut_ptr() as usize;
    slice[1] = inst.part_opacities.as_mut_ptr() as usize;
    slice[2] = inst.dyn_flags.as_mut_ptr() as usize;
    slice[3] = inst.draw_orders.as_mut_ptr() as usize;
    slice[4] = inst.render_orders.as_mut_ptr() as usize;
    slice[5] = inst.draw_opacities.as_mut_ptr() as usize;
    slice[6] = inst.mul_colors.as_mut_ptr() as usize;
    slice[7] = inst.scr_colors.as_mut_ptr() as usize;
    slice[8] = inst.off_opacities.as_mut_ptr() as usize;
    slice[9] = inst.off_mul.as_mut_ptr() as usize;
    slice[10] = inst.off_scr.as_mut_ptr() as usize;
    slice[11] = inst.positions_flat.as_mut_ptr() as usize;
    inst.positions_flat.len() / 2
}

/// Releases a registered WASM template (and any unclaimed prototype/pending instances created for it) when
/// no active `WasmInstance` remains bound to it. Safe to call after a failed `p2l_rig_load` or after
/// `p2l_wasm_free_instance`.
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub extern "C" fn p2l_wasm_free_template(template_id: u32) {
    if template_id == 0 {
        return;
    }
    let mut reg = registry().lock().unwrap();
    if reg.pending_template == Some(template_id) {
        reg.pending_template = None;
    }
    if let Some(proto) = reg.temp_proto_instance {
        if reg.instances.get(&proto).is_some_and(|i| i.template_id == template_id) {
            reg.instances.remove(&proto);
            reg.temp_proto_instance = None;
        }
    }
    let unclaimed = reg.last_instance;
    if unclaimed != 0 && reg.instances.get(&unclaimed).is_some_and(|i| i.template_id == template_id) {
        reg.instances.remove(&unclaimed);
        reg.last_instance = 0;
    }
    if let Some(tpl) = reg.templates.get(&template_id) {
        if Arc::strong_count(tpl) <= 1 {
            reg.templates.remove(&template_id);
        }
    }
}

/// Releases the WASM instance associated with `instance_id` without evicting the parent
/// template (templates remain valid for future `p2l_rig_create` handles until `p2l_wasm_free_template`).
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub extern "C" fn p2l_wasm_free_instance(instance_id: u32) {
    if instance_id == 0 {
        return;
    }
    let mut reg = registry().lock().unwrap_or_else(|e| e.into_inner());
    reg.instances.remove(&instance_id);
}

/// Phase 1 of the WebAssembly `cubism-host` frame loop: advances [stages] by [dt] seconds and writes
/// animated parameters and part opacities (`pose * host * clip`) into the `WasmInstance` input buffers.
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub unsafe extern "C" fn p2l_wasm_prepare_update(
    handle: *mut crate::ffi::Handle,
    dt: f32,
    stages: u32,
) {
    crate::ffi::wasm_prepare_update(handle, dt, stages);
}

/// Phase 2 of the WebAssembly `cubism-host` frame loop: commits deformed drawables, offscreens and render
/// commands produced by `Live2DCubismCore.Model.update()` into the rig pose without resetting animated
/// `p2l_parameter_current`, `Model` `Opacity` curves (`clip_opacity`), or clip part opacities.
#[cfg_attr(target_arch = "wasm32", no_mangle)]
pub unsafe extern "C" fn p2l_wasm_commit(handle: *mut crate::ffi::Handle) {
    crate::ffi::wasm_commit(handle);
}

fn decode_template(bytes: &[u8]) -> Option<WasmTemplate> {
    let mut c = BinaryCursor::new(bytes);
    let cw = c.f32()?;
    let ch = c.f32()?;
    let ox = c.f32()?;
    let oy = c.f32()?;
    let ppu = c.f32()?;

    let n_params = c.u32()? as usize;
    if n_params > c.remaining() / 24 {
        return None;
    }
    let mut param_id_cstrs = Vec::with_capacity(n_params);
    let mut param_types = Vec::with_capacity(n_params);
    let mut param_min = Vec::with_capacity(n_params);
    let mut param_max = Vec::with_capacity(n_params);
    let mut param_def = Vec::with_capacity(n_params);
    let mut param_repeats = Vec::with_capacity(n_params);
    for _ in 0..n_params {
        param_id_cstrs.push(c.cstring()?);
        param_types.push(c.i32()?);
        param_min.push(c.f32()?);
        param_max.push(c.f32()?);
        param_def.push(c.f32()?);
        param_repeats.push(c.i32()?);
    }
    let param_id_ptrs: Vec<*const c_char> = param_id_cstrs.iter().map(|s| s.as_ptr()).collect();

    let n_parts = c.u32()? as usize;
    if n_parts > c.remaining() / 16 {
        return None;
    }
    let mut part_id_cstrs = Vec::with_capacity(n_parts);
    let mut part_default_opacities = Vec::with_capacity(n_parts);
    let mut part_parents = Vec::with_capacity(n_parts);
    let mut part_offscreens = Vec::with_capacity(n_parts);
    for _ in 0..n_parts {
        part_id_cstrs.push(c.cstring()?);
        part_default_opacities.push(c.f32()?);
        part_parents.push(c.i32()?);
        part_offscreens.push(c.i32()?);
    }
    let part_id_ptrs: Vec<*const c_char> = part_id_cstrs.iter().map(|s| s.as_ptr()).collect();

    let n_draw = c.u32()? as usize;
    if n_draw > c.remaining() / 66 {
        return None;
    }
    let mut draw_id_cstrs = Vec::with_capacity(n_draw);
    let mut draw_cflags = Vec::with_capacity(n_draw);
    let mut draw_tex = Vec::with_capacity(n_draw);
    let mut draw_masks_vecs: Vec<Vec<i32>> = Vec::with_capacity(n_draw);
    let mut draw_mask_counts = Vec::with_capacity(n_draw);
    let mut draw_vcounts = Vec::with_capacity(n_draw);
    let mut draw_uv_vecs: Vec<Vec<[f32; 2]>> = Vec::with_capacity(n_draw);
    let mut draw_icounts = Vec::with_capacity(n_draw);
    let mut draw_idx_vecs: Vec<Vec<u16>> = Vec::with_capacity(n_draw);
    let mut draw_parent_parts = Vec::with_capacity(n_draw);
    let mut draw_blend_modes = Vec::with_capacity(n_draw);
    let mut init_dyn_flags = Vec::with_capacity(n_draw);
    let mut init_draw_orders = Vec::with_capacity(n_draw);
    let mut init_draw_opacities = Vec::with_capacity(n_draw);
    let mut init_mul_colors = Vec::with_capacity(n_draw);
    let mut init_scr_colors = Vec::with_capacity(n_draw);
    let mut total_verts = 0usize;

    for _ in 0..n_draw {
        draw_id_cstrs.push(c.cstring()?);
        draw_cflags.push(c.u8()?);
        init_dyn_flags.push(c.u8()?);
        draw_tex.push(c.i32()?);
        init_draw_orders.push(c.i32()?);
        init_draw_opacities.push(c.f32()?);
        draw_parent_parts.push(c.i32()?);
        draw_blend_modes.push(c.i32()?);
        init_mul_colors.push([c.f32()?, c.f32()?, c.f32()?, c.f32()?]);
        init_scr_colors.push([c.f32()?, c.f32()?, c.f32()?, c.f32()?]);

        let mc = c.u32()? as usize;
        if mc > c.remaining() / 4 || mc > i32::MAX as usize {
            return None;
        }
        draw_mask_counts.push(mc as i32);
        let mut masks = Vec::with_capacity(mc);
        for _ in 0..mc {
            masks.push(c.i32()?);
        }
        draw_masks_vecs.push(masks);

        let vc = c.u32()? as usize;
        if vc > c.remaining() / 8 || vc > i32::MAX as usize {
            return None;
        }
        draw_vcounts.push(vc as i32);
        total_verts = total_verts.checked_add(vc)?;
        let mut uvs = Vec::with_capacity(vc);
        for _ in 0..vc {
            uvs.push([c.f32()?, c.f32()?]);
        }
        draw_uv_vecs.push(uvs);

        let ic = c.u32()? as usize;
        if ic > c.remaining() / 2 || ic > i32::MAX as usize {
            return None;
        }
        draw_icounts.push(ic as i32);
        let mut idxs = Vec::with_capacity(ic);
        for _ in 0..ic {
            idxs.push(c.u16()?);
        }
        draw_idx_vecs.push(idxs);
    }

    let draw_id_ptrs: Vec<*const c_char> = draw_id_cstrs.iter().map(|s| s.as_ptr()).collect();
    let draw_masks_ptrs: Vec<*const i32> = draw_masks_vecs
        .iter()
        .map(|v| if v.is_empty() { ptr::null() } else { v.as_ptr() })
        .collect();
    let draw_uv_ptrs: Vec<*const [f32; 2]> = draw_uv_vecs
        .iter()
        .map(|v| if v.is_empty() { ptr::null() } else { v.as_ptr() })
        .collect();
    let draw_idx_ptrs: Vec<*const u16> = draw_idx_vecs
        .iter()
        .map(|v| if v.is_empty() { ptr::null() } else { v.as_ptr() })
        .collect();

    let total_floats = total_verts.checked_mul(2)?;
    if total_floats > c.remaining() / 4 {
        return None;
    }
    let mut init_positions_flat = Vec::with_capacity(total_floats);
    for _ in 0..total_floats {
        init_positions_flat.push(c.f32()?);
    }

    let n_off = c.u32()? as usize;
    if n_off > c.remaining() / 48 {
        return None;
    }
    let mut off_owners = Vec::with_capacity(n_off);
    let mut off_cflags = Vec::with_capacity(n_off);
    let mut off_blend_modes = Vec::with_capacity(n_off);
    let mut off_masks_vecs: Vec<Vec<i32>> = Vec::with_capacity(n_off);
    let mut off_mask_counts = Vec::with_capacity(n_off);
    let mut init_off_opacities = Vec::with_capacity(n_off);
    let mut init_off_mul = Vec::with_capacity(n_off);
    let mut init_off_scr = Vec::with_capacity(n_off);

    for _ in 0..n_off {
        off_owners.push(c.i32()?);
        off_cflags.push(c.u8()?);
        off_blend_modes.push(c.i32()?);
        init_off_opacities.push(c.f32()?);
        init_off_mul.push([c.f32()?, c.f32()?, c.f32()?, c.f32()?]);
        init_off_scr.push([c.f32()?, c.f32()?, c.f32()?, c.f32()?]);
        let mc = c.u32()? as usize;
        off_mask_counts.push(mc as i32);
        let mut masks = Vec::with_capacity(mc);
        for _ in 0..mc {
            masks.push(c.i32()?);
        }
        off_masks_vecs.push(masks);
    }
    let off_masks_ptrs: Vec<*const i32> = off_masks_vecs
        .iter()
        .map(|v| if v.is_empty() { ptr::null() } else { v.as_ptr() })
        .collect();

    let total_units = n_draw + n_off;
    let mut init_render_orders = Vec::with_capacity(total_units);
    for _ in 0..total_units {
        init_render_orders.push(c.i32()?);
    }

    Some(WasmTemplate {
        canvas_size: [cw, ch],
        canvas_origin: [ox, oy],
        ppu,
        _param_id_cstrs: param_id_cstrs,
        param_id_ptrs,
        param_types,
        param_min,
        param_max,
        param_def,
        param_repeats,
        _part_id_cstrs: part_id_cstrs,
        part_id_ptrs,
        part_default_opacities,
        part_parents,
        part_offscreens,
        _draw_id_cstrs: draw_id_cstrs,
        draw_id_ptrs,
        draw_cflags,
        draw_tex,
        _draw_masks_vecs: draw_masks_vecs,
        draw_mask_counts,
        draw_masks_ptrs,
        draw_vcounts,
        _draw_uv_vecs: draw_uv_vecs,
        draw_uv_ptrs,
        draw_icounts,
        _draw_idx_vecs: draw_idx_vecs,
        draw_idx_ptrs,
        draw_parent_parts,
        draw_blend_modes,
        off_owners,
        off_cflags,
        off_blend_modes,
        _off_masks_vecs: off_masks_vecs,
        off_mask_counts,
        off_masks_ptrs,
        init_dyn_flags,
        init_draw_orders,
        init_render_orders,
        init_draw_opacities,
        init_mul_colors,
        init_scr_colors,
        init_off_opacities,
        init_off_mul,
        init_off_scr,
        init_positions_flat,
    })
}

fn build_instance(template_id: u32, template: Arc<WasmTemplate>) -> Box<WasmInstance> {
    let mut positions_flat = template.init_positions_flat.clone();
    let mut position_ptrs = Vec::with_capacity(template.draw_vcounts.len());
    let mut cursor = 0usize;
    let base_ptr = positions_flat.as_mut_ptr();
    for &vc in &template.draw_vcounts {
        let count = vc.max(0) as usize;
        if count == 0 {
            position_ptrs.push(ptr::null());
        } else {
            position_ptrs.push(unsafe { base_ptr.add(cursor * 2) as *const [f32; 2] });
        }
        cursor += count;
    }
    Box::new(WasmInstance {
        template_id,
        param_values: template.param_def.clone(),
        part_opacities: template.part_default_opacities.clone(),
        dyn_flags: template.init_dyn_flags.clone(),
        draw_orders: template.init_draw_orders.clone(),
        render_orders: template.init_render_orders.clone(),
        draw_opacities: template.init_draw_opacities.clone(),
        mul_colors: template.init_mul_colors.clone(),
        scr_colors: template.init_scr_colors.clone(),
        off_opacities: template.init_off_opacities.clone(),
        off_mul: template.init_off_mul.clone(),
        off_scr: template.init_off_scr.clone(),
        positions_flat,
        position_ptrs,
        template,
    })
}

unsafe fn inst_id(model: *const c_void) -> u32 {
    if model.is_null() {
        0
    } else {
        ptr::read_unaligned(model as *const u32)
    }
}

fn with_inst<R>(model: *const c_void, default: R, f: impl FnOnce(&mut WasmInstance) -> R) -> R {
    let id = unsafe { inst_id(model) };
    if id == 0 {
        return default;
    }
    let mut reg = registry().lock().unwrap();
    reg.instances.get_mut(&id).map_or(default, |inst| f(inst))
}

unsafe extern "system" fn csm_get_version() -> u32 {
    registry().lock().unwrap().core_version
}

unsafe extern "system" fn csm_revive_moc_in_place(address: *mut c_void, size: u32) -> *mut c_void {
    if address.is_null() || size < 64 {
        return ptr::null_mut();
    }
    let mut reg = registry().lock().unwrap();
    let Some(tid) = reg.pending_template.take() else {
        return ptr::null_mut();
    };
    tid as usize as *mut c_void
}

unsafe extern "system" fn csm_get_sizeof_model(_moc: *const c_void) -> u32 {
    16
}

unsafe extern "system" fn csm_initialize_model_in_place(
    moc: *const c_void,
    address: *mut c_void,
    size: u32,
) -> *mut c_void {
    if moc.is_null() || address.is_null() || size < 4 {
        return ptr::null_mut();
    }
    let tid = moc as usize as u32;
    let mut reg = registry().lock().unwrap();
    let Some(tpl) = reg.templates.get(&tid).cloned() else {
        return ptr::null_mut();
    };
    reg.next_id = reg.next_id.wrapping_add(1).max(1);
    let iid = reg.next_id;
    reg.instances.insert(iid, build_instance(tid, tpl));
    if reg.temp_proto_instance.is_none() {
        reg.temp_proto_instance = Some(iid);
    }
    reg.last_instance = iid;
    ptr::write_unaligned(address as *mut u32, iid);
    address
}

unsafe extern "system" fn csm_update_model(_model: *mut c_void) {}

unsafe extern "system" fn csm_read_canvas_info(
    model: *const c_void,
    out_size: *mut [f32; 2],
    out_origin: *mut [f32; 2],
    out_ppu: *mut f32,
) {
    with_inst(model, (), |inst| {
        if !out_size.is_null() {
            *out_size = inst.template.canvas_size;
        }
        if !out_origin.is_null() {
            *out_origin = inst.template.canvas_origin;
        }
        if !out_ppu.is_null() {
            *out_ppu = inst.template.ppu;
        }
    });
}

unsafe extern "system" fn csm_get_parameter_count(m: *const c_void) -> i32 {
    with_inst(m, 0, |i| i.template.param_id_ptrs.len() as i32)
}
unsafe extern "system" fn csm_get_parameter_ids(m: *const c_void) -> *const *const c_char {
    with_inst(m, ptr::null(), |i| i.template.param_id_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_parameter_types(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.param_types.as_ptr())
}
unsafe extern "system" fn csm_get_parameter_min(m: *const c_void) -> *const f32 {
    with_inst(m, ptr::null(), |i| i.template.param_min.as_ptr())
}
unsafe extern "system" fn csm_get_parameter_max(m: *const c_void) -> *const f32 {
    with_inst(m, ptr::null(), |i| i.template.param_max.as_ptr())
}
unsafe extern "system" fn csm_get_parameter_def(m: *const c_void) -> *const f32 {
    with_inst(m, ptr::null(), |i| i.template.param_def.as_ptr())
}
unsafe extern "system" fn csm_get_parameter_val(m: *mut c_void) -> *mut f32 {
    with_inst(m, ptr::null_mut(), |i| i.param_values.as_mut_ptr())
}
unsafe extern "system" fn csm_get_parameter_repeats(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.param_repeats.as_ptr())
}

unsafe extern "system" fn csm_get_part_count(m: *const c_void) -> i32 {
    with_inst(m, 0, |i| i.template.part_id_ptrs.len() as i32)
}
unsafe extern "system" fn csm_get_part_ids(m: *const c_void) -> *const *const c_char {
    with_inst(m, ptr::null(), |i| i.template.part_id_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_part_opacities(m: *mut c_void) -> *mut f32 {
    with_inst(m, ptr::null_mut(), |i| i.part_opacities.as_mut_ptr())
}
unsafe extern "system" fn csm_get_part_parents(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.part_parents.as_ptr())
}
unsafe extern "system" fn csm_get_part_offscreens(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.part_offscreens.as_ptr())
}

unsafe extern "system" fn csm_get_drawable_count(m: *const c_void) -> i32 {
    with_inst(m, 0, |i| i.template.draw_id_ptrs.len() as i32)
}
unsafe extern "system" fn csm_get_drawable_ids(m: *const c_void) -> *const *const c_char {
    with_inst(m, ptr::null(), |i| i.template.draw_id_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_cflags(m: *const c_void) -> *const u8 {
    with_inst(m, ptr::null(), |i| i.template.draw_cflags.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_dflags(m: *const c_void) -> *const u8 {
    with_inst(m, ptr::null(), |i| i.dyn_flags.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_tex(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.draw_tex.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_draw_orders(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.draw_orders.as_ptr())
}
unsafe extern "system" fn csm_get_render_orders(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.render_orders.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_opacities(m: *const c_void) -> *const f32 {
    with_inst(m, ptr::null(), |i| i.draw_opacities.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_mask_counts(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.draw_mask_counts.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_masks(m: *const c_void) -> *const *const i32 {
    with_inst(m, ptr::null(), |i| i.template.draw_masks_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_vcounts(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.draw_vcounts.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_vpos(m: *const c_void) -> *const *const [f32; 2] {
    with_inst(m, ptr::null(), |i| i.position_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_vuvs(m: *const c_void) -> *const *const [f32; 2] {
    with_inst(m, ptr::null(), |i| i.template.draw_uv_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_icounts(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.draw_icounts.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_indices(m: *const c_void) -> *const *const u16 {
    with_inst(m, ptr::null(), |i| i.template.draw_idx_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_mul(m: *const c_void) -> *const [f32; 4] {
    with_inst(m, ptr::null(), |i| i.mul_colors.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_scr(m: *const c_void) -> *const [f32; 4] {
    with_inst(m, ptr::null(), |i| i.scr_colors.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_parents(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.draw_parent_parts.as_ptr())
}
unsafe extern "system" fn csm_get_drawable_blends(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.draw_blend_modes.as_ptr())
}
unsafe extern "system" fn csm_reset_drawable_dflags(_m: *mut c_void) {}

unsafe extern "system" fn csm_get_offscreen_count(m: *const c_void) -> i32 {
    with_inst(m, 0, |i| i.template.off_owners.len() as i32)
}
unsafe extern "system" fn csm_get_offscreen_owners(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.off_owners.as_ptr())
}
unsafe extern "system" fn csm_get_offscreen_cflags(m: *const c_void) -> *const u8 {
    with_inst(m, ptr::null(), |i| i.template.off_cflags.as_ptr())
}
unsafe extern "system" fn csm_get_offscreen_blends(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.off_blend_modes.as_ptr())
}
unsafe extern "system" fn csm_get_offscreen_mask_counts(m: *const c_void) -> *const i32 {
    with_inst(m, ptr::null(), |i| i.template.off_mask_counts.as_ptr())
}
unsafe extern "system" fn csm_get_offscreen_masks(m: *const c_void) -> *const *const i32 {
    with_inst(m, ptr::null(), |i| i.template.off_masks_ptrs.as_ptr())
}
unsafe extern "system" fn csm_get_offscreen_opacities(m: *const c_void) -> *const f32 {
    with_inst(m, ptr::null(), |i| i.off_opacities.as_ptr())
}
unsafe extern "system" fn csm_get_offscreen_mul(m: *const c_void) -> *const [f32; 4] {
    with_inst(m, ptr::null(), |i| i.off_mul.as_ptr())
}
unsafe extern "system" fn csm_get_offscreen_scr(m: *const c_void) -> *const [f32; 4] {
    with_inst(m, ptr::null(), |i| i.off_scr.as_ptr())
}

fn wasm_core_api() -> Arc<CubismCoreApi> {
    Arc::new(CubismCoreApi::custom(
        csm_get_version,
        csm_revive_moc_in_place,
        csm_get_sizeof_model,
        csm_initialize_model_in_place,
        csm_update_model,
        csm_read_canvas_info,
        csm_get_parameter_count,
        csm_get_parameter_ids,
        Some(csm_get_parameter_types),
        csm_get_parameter_min,
        csm_get_parameter_max,
        csm_get_parameter_def,
        csm_get_parameter_val,
        Some(csm_get_parameter_repeats),
        csm_get_part_count,
        csm_get_part_ids,
        csm_get_part_opacities,
        Some(csm_get_part_parents),
        Some(csm_get_part_offscreens),
        csm_get_drawable_count,
        csm_get_drawable_ids,
        csm_get_drawable_cflags,
        csm_get_drawable_dflags,
        csm_get_drawable_tex,
        csm_get_drawable_draw_orders,
        Some(csm_get_render_orders),
        csm_get_drawable_opacities,
        csm_get_drawable_mask_counts,
        csm_get_drawable_masks,
        csm_get_drawable_vcounts,
        csm_get_drawable_vpos,
        csm_get_drawable_vuvs,
        csm_get_drawable_icounts,
        csm_get_drawable_indices,
        Some(csm_get_drawable_mul),
        Some(csm_get_drawable_scr),
        Some(csm_get_drawable_parents),
        Some(csm_get_drawable_blends),
        csm_reset_drawable_dflags,
        Some(csm_get_offscreen_count),
        Some(csm_get_offscreen_owners),
        Some(csm_get_offscreen_cflags),
        Some(csm_get_offscreen_blends),
        Some(csm_get_offscreen_mask_counts),
        Some(csm_get_offscreen_masks),
        Some(csm_get_offscreen_opacities),
        Some(csm_get_offscreen_mul),
        Some(csm_get_offscreen_scr),
    ))
}
