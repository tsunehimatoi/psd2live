//! Reference cross-platform software `GpuBackend` (`P2L_GPU_BACKEND_SOFTWARE`).
//!
//! Executes the exact same `LowOp` stream as `MetalBackend` and `D3d12Backend` (mipmapped premultiplied
//! textures, sub-rectangle texture updates, cached meshes, nested offscreen blend layers, smooth mask
//! coverage union, 18×5 W3C/Porter-Duff/conjoint/disjoint compositing, backface culling, stencil ops for
//! even-odd fills / once-stroked polylines / quad clip rects, antialiased lines & ringed points, and
//! 2× SSAA downsampling). Used for headless pixel-conformance testing of the entire `p2l_gpu_*` C ABI
//! and Kotlin FFM renderers on all platforms, and as a zero-driver fallback.

use super::{
    CullMode, FrameScratch, GpuBackend, HwBlend, LowOp, MaskSampling, MeshShaderMode, MipLevel,
    PassTarget, StencilMode, TargetInfo, TriSource, BACKEND_SOFTWARE, FILTER_NEAREST,
    FILTER_TRILINEAR,
};
use crate::render::composite;
use crate::surface::project_mat3;
use std::collections::HashMap;
use std::ffi::CStr;

const ADAPTER_NAME: &CStr = c"PSD2Live Reference Software GPU";

#[derive(Clone)]
struct SwMip {
    width: u32,
    height: u32,
    /// Premultiplied RGBA floats `[r, g, b, a]` in `0.0..=1.0`, `width * height * 4`.
    rgba: Vec<f32>,
}

struct SwTexture {
    mips: Vec<SwMip>,
    filtering: i32,
}

#[derive(Default)]
struct SwMesh {
    positions: Vec<f32>,
    uvs: Vec<f32>,
    indices: Vec<u32>,
}

struct SwSurface {
    width: u32,
    height: u32,
    /// Premultiplied RGBA floats, `width * height * 4`.
    color: Vec<f32>,
    /// 8-bit stencil buffer, `width * height`.
    stencil: Vec<u8>,
}

impl SwSurface {
    fn new(width: u32, height: u32) -> Self {
        let n = (width as usize) * (height as usize);
        Self {
            width,
            height,
            color: vec![0.0; n * 4],
            stencil: vec![0; n],
        }
    }

    fn ensure(&mut self, width: u32, height: u32) {
        if self.width < width || self.height < height {
            let nw = self.width.max(width);
            let nh = self.height.max(height);
            *self = Self::new(nw, nh);
        }
    }

    fn clear_color_rect(&mut self, rect: [u32; 4]) {
        let [rx, ry, rw, rh] = rect;
        let x0 = (rx as usize).min(self.width as usize);
        let y0 = (ry as usize).min(self.height as usize);
        let x1 = ((rx + rw) as usize).min(self.width as usize);
        let y1 = ((ry + rh) as usize).min(self.height as usize);
        if x0 >= x1 || y0 >= y1 {
            return;
        }
        let stride = self.width as usize * 4;
        for y in y0..y1 {
            let row = y * stride;
            self.color[row + x0 * 4..row + x1 * 4].fill(0.0);
        }
    }

    fn clear_stencil_all(&mut self) {
        self.stencil.fill(0);
    }
}

pub struct SoftwareTarget {
    capacity_width: u32,
    capacity_height: u32,
    effective_scale: u32,
    draw_surface: SwSurface,
    /// Single-sampled premultiplied RGBA8 output (`capacity_width * capacity_height * 4`).
    resolved_rgba8: Vec<u8>,
}

pub struct SoftwareBackend {
    next_tex_id: u32,
    textures: HashMap<u32, SwTexture>,
    meshes: HashMap<u32, SwMesh>,
    layers: Vec<SwSurface>,
    mask_surface: SwSurface,
    snapshot_color: Vec<f32>,
    active_pass: PassTarget,
}

impl SoftwareBackend {
    pub fn new() -> Self {
        Self {
            next_tex_id: 1,
            textures: HashMap::new(),
            meshes: HashMap::new(),
            layers: Vec::new(),
            mask_surface: SwSurface::new(64, 64),
            snapshot_color: Vec::new(),
            active_pass: PassTarget::Root,
        }
    }

    fn ensure_layer(&mut self, depth: usize, w: u32, h: u32) {
        while self.layers.len() <= depth {
            self.layers.push(SwSurface::new(w, h));
        }
        self.layers[depth].ensure(w, h);
    }
}

fn bgra8_to_rgba_f32(bgra: &[u8], out: &mut [f32]) {
    let convert = |src_chunk: &[u8], dst_chunk: &mut [f32]| {
        let inv = 1.0f32 / 255.0f32;
        for (src, dst) in src_chunk.chunks_exact(4).zip(dst_chunk.chunks_exact_mut(4)) {
            dst[0] = src[2] as f32 * inv;
            dst[1] = src[1] as f32 * inv;
            dst[2] = src[0] as f32 * inv;
            dst[3] = src[3] as f32 * inv;
        }
    };
    let n = bgra.len().min(out.len()) & !3;
    #[cfg(not(target_arch = "wasm32"))]
    {
        let bands = std::thread::available_parallelism()
            .map_or(1, |n| n.get())
            .min(4);
        if bands > 1 && n >= 512 * 512 * 4 {
            let pixels_per_band = ((n / 4) + bands - 1) / bands;
            let band_len = pixels_per_band * 4;
            let mut iter = bgra[..n]
                .chunks(band_len)
                .zip(out[..n].chunks_mut(band_len));
            let first_band = iter.next();
            let rest_slots: Vec<(&[u8], std::sync::Mutex<Option<&mut [f32]>>)> = iter
                .map(|(src_band, dst_band)| (src_band, std::sync::Mutex::new(Some(dst_band))))
                .collect();
            std::thread::scope(|s| {
                for (src_band, slot) in &rest_slots {
                    let src_band = *src_band;
                    if std::thread::Builder::new()
                        .spawn_scoped(s, move || {
                            if let Some(dst_band) =
                                slot.lock().unwrap_or_else(|e| e.into_inner()).take()
                            {
                                convert(src_band, dst_band);
                            }
                        })
                        .is_err()
                    {
                        if let Some(dst_band) =
                            slot.lock().unwrap_or_else(|e| e.into_inner()).take()
                        {
                            convert(src_band, dst_band);
                        }
                    }
                }
                if let Some((src0, dst0)) = first_band {
                    convert(src0, dst0);
                }
            });
            return;
        }
    }
    convert(&bgra[..n], &mut out[..n]);
}

#[inline]
fn sample_mip_nearest(mip: &SwMip, u: f32, v: f32) -> [f32; 4] {
    let w = mip.width as i64;
    let h = mip.height as i64;
    if w <= 0 || h <= 0 {
        return [0.0; 4];
    }
    let x = ((u * w as f32).floor() as i64).clamp(0, w - 1) as usize;
    let y = ((v * h as f32).floor() as i64).clamp(0, h - 1) as usize;
    let off = (y * mip.width as usize + x) * 4;
    [mip.rgba[off], mip.rgba[off + 1], mip.rgba[off + 2], mip.rgba[off + 3]]
}

#[inline]
fn sample_mip_bilinear(mip: &SwMip, u: f32, v: f32) -> [f32; 4] {
    let (w, h) = (mip.width as usize, mip.height as usize);
    if w == 0 || h == 0 {
        return [0.0; 4];
    }
    let fx = (u * w as f32 - 0.5).clamp(0.0, (w - 1) as f32);
    let fy = (v * h as f32 - 0.5).clamp(0.0, (h - 1) as f32);
    let (x0, y0) = (fx as usize, fy as usize);
    let (x1, y1) = ((x0 + 1).min(w - 1), (y0 + 1).min(h - 1));
    let (tx, ty) = (fx - x0 as f32, fy - y0 as f32);
    let texel = |x: usize, y: usize| -> [f32; 4] {
        let off = (y * w + x) * 4;
        [mip.rgba[off], mip.rgba[off + 1], mip.rgba[off + 2], mip.rgba[off + 3]]
    };
    let (pa, pb, pd, pe) = (texel(x0, y0), texel(x1, y0), texel(x0, y1), texel(x1, y1));
    let omt = 1.0 - ty;
    let mut out = [0.0; 4];
    for c in 0..4 {
        out[c] = (pa[c] + (pb[c] - pa[c]) * tx) * omt + (pd[c] + (pe[c] - pd[c]) * tx) * ty;
    }
    out
}

#[inline]
fn sample_texture(tex: &SwTexture, u: f32, v: f32, lod: f32, nearest_mag: bool) -> [f32; 4] {
    let Some(m0) = tex.mips.first() else {
        return [0.0; 4];
    };
    if nearest_mag && lod <= 0.0 {
        return sample_mip_nearest(m0, u, v);
    }
    if tex.filtering == FILTER_NEAREST {
        return sample_mip_nearest(m0, u, v);
    }
    if tex.mips.len() <= 1 || tex.filtering < FILTER_TRILINEAR || lod <= 0.0 {
        return sample_mip_bilinear(m0, u, v);
    }
    let max_lod = (tex.mips.len() - 1) as f32;
    let clamped = lod.clamp(0.0, max_lod);
    let l0 = clamped.floor() as usize;
    let l1 = (l0 + 1).min(tex.mips.len() - 1);
    let frac = clamped - l0 as f32;
    let s0 = sample_mip_bilinear(&tex.mips[l0], u, v);
    if l0 == l1 || frac <= 1e-5 {
        return s0;
    }
    let s1 = sample_mip_bilinear(&tex.mips[l1], u, v);
    [
        s0[0] + (s1[0] - s0[0]) * frac,
        s0[1] + (s1[1] - s0[1]) * frac,
        s0[2] + (s1[2] - s0[2]) * frac,
        s0[3] + (s1[3] - s0[3]) * frac,
    ]
}

#[inline(always)]
fn inside_top_left(w: f32, dy: f32, dx: f32) -> bool {
    // `dy = start.y - end.y`, `dx = end.x - start.x` for CCW y-down triangles:
    // left edges go down (`dy < 0`), top horizontal edges go left (`dy == 0 && dx < 0`).
    w > 0.0 || (w == 0.0 && (dy < 0.0 || (dy == 0.0 && dx < 0.0)))
}

#[inline]
fn hw_blend_apply(blend: HwBlend, dst: &mut [f32], src: [f32; 4]) {
    let [sr, sg, sb, sa] = src;
    match blend {
        HwBlend::SourceOver => {
            let inv = 1.0 - sa;
            dst[0] = (sr + dst[0] * inv).clamp(0.0, 1.0);
            dst[1] = (sg + dst[1] * inv).clamp(0.0, 1.0);
            dst[2] = (sb + dst[2] * inv).clamp(0.0, 1.0);
            dst[3] = (sa + dst[3] * inv).clamp(0.0, 1.0);
        }
        HwBlend::CubismAdd => {
            dst[0] = (sr + dst[0]).clamp(0.0, 1.0);
            dst[1] = (sg + dst[1]).clamp(0.0, 1.0);
            dst[2] = (sb + dst[2]).clamp(0.0, 1.0);
        }
        HwBlend::CubismMultiply => {
            let inv = 1.0 - sa;
            dst[0] = (sr * dst[0] + dst[0] * inv).clamp(0.0, 1.0);
            dst[1] = (sg * dst[1] + dst[1] * inv).clamp(0.0, 1.0);
            dst[2] = (sb * dst[2] + dst[2] * inv).clamp(0.0, 1.0);
        }
    }
}

impl GpuBackend for SoftwareBackend {
    type Target = SoftwareTarget;

    fn backend_kind(&self) -> i32 {
        BACKEND_SOFTWARE
    }

    fn adapter_name_cstr(&self) -> &CStr {
        ADAPTER_NAME
    }

    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32> {
        let first = mips.first()?;
        if first.width == 0 || first.height == 0 {
            return None;
        }
        let mut sw_mips = Vec::with_capacity(mips.len());
        for m in mips {
            let len = (m.width as usize).checked_mul(m.height as usize)?.checked_mul(4)?;
            let mut rgba = vec![0.0f32; len];
            if m.bgra_premul.len() >= len {
                bgra8_to_rgba_f32(&m.bgra_premul[..len], &mut rgba);
            }
            sw_mips.push(SwMip { width: m.width, height: m.height, rgba });
        }
        let id = self.next_tex_id;
        self.next_tex_id = self.next_tex_id.checked_add(1)?;
        self.textures.insert(id, SwTexture { mips: sw_mips, filtering });
        Some(id)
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
        let Some(tex) = self.textures.get_mut(&tex_id) else { return false };
        let Some(m0) = tex.mips.first_mut() else { return false };
        if w == 0 || h == 0 || x + w > m0.width || y + h > m0.height {
            return false;
        }
        let needed = (w as usize) * (h as usize) * 4;
        if bgra_premul.len() < needed {
            return false;
        }
        let inv = 1.0f32 / 255.0f32;
        let tex_w = m0.width as usize;
        for row in 0..h as usize {
            let src_row = row * (w as usize) * 4;
            let dst_row = ((y as usize + row) * tex_w + x as usize) * 4;
            for col in 0..w as usize {
                let s = &bgra_premul[src_row + col * 4..src_row + col * 4 + 4];
                let d = &mut m0.rgba[dst_row + col * 4..dst_row + col * 4 + 4];
                d[0] = s[2] as f32 * inv;
                d[1] = s[1] as f32 * inv;
                d[2] = s[0] as f32 * inv;
                d[3] = s[3] as f32 * inv;
            }
        }
        true
    }

    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        let Some(tex) = self.textures.get_mut(&tex_id) else { return false };
        tex.filtering = filtering;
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
        let entry = self.meshes.entry(mesh_id).or_default();
        if let Some(p) = positions {
            entry.positions.clear();
            entry.positions.extend_from_slice(p);
        }
        if let Some(u) = uvs {
            entry.uvs.clear();
            entry.uvs.extend_from_slice(u);
        }
        if let Some(idx) = indices {
            entry.indices.clear();
            entry.indices.extend_from_slice(idx);
        }
        true
    }

    fn free_mesh(&mut self, mesh_id: u32) {
        self.meshes.remove(&mesh_id);
    }

    fn create_target(&mut self) -> Option<Self::Target> {
        Some(SoftwareTarget {
            capacity_width: 0,
            capacity_height: 0,
            effective_scale: 1,
            draw_surface: SwSurface::new(64, 64),
            resolved_rgba8: Vec::new(),
        })
    }

    fn ensure_target(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        _samples: u32,
        scale: u32,
    ) -> Option<TargetInfo> {
        let w = width.max(1);
        let h = height.max(1);
        let cap_w = ((w.max(target.capacity_width) + 63) / 64) * 64;
        let cap_h = ((h.max(target.capacity_height) + 63) / 64) * 64;
        let eff_scale = if scale >= 2 && cap_w <= 4096 && cap_h <= 4096 { 2 } else { 1 };
        target.capacity_width = cap_w;
        target.capacity_height = cap_h;
        target.effective_scale = eff_scale;
        target.draw_surface.ensure(cap_w * eff_scale, cap_h * eff_scale);
        let needed_bytes = (cap_w as usize) * (cap_h as usize) * 4;
        if target.resolved_rgba8.len() < needed_bytes {
            target.resolved_rgba8.resize(needed_bytes, 0);
        }
        Some(TargetInfo {
            native_texture: target.resolved_rgba8.as_ptr() as u64,
            capacity_width: cap_w,
            capacity_height: cap_h,
            native_format: 1,
            effective_samples: 1,
            effective_scale: eff_scale,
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
        let cap_w = target.capacity_width as usize;
        if w == 0 || h == 0 || w > cap_w || h > target.capacity_height as usize {
            return false;
        }
        if out_rgba_premul.len() < w * h * 4 {
            return false;
        }
        for y in 0..h {
            let src_off = y * cap_w * 4;
            let dst_off = y * w * 4;
            out_rgba_premul[dst_off..dst_off + w * 4]
                .copy_from_slice(&target.resolved_rgba8[src_off..src_off + w * 4]);
        }
        true
    }

    fn destroy_target(&mut self, _target: Self::Target) {}

    fn execute_frame(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        scratch: &FrameScratch,
        ops: &[LowOp],
    ) -> bool {
        if width == 0
            || height == 0
            || width > target.capacity_width
            || height > target.capacity_height
        {
            return false;
        }
        let scale = target.effective_scale.max(1);
        let (Some(draw_w), Some(draw_h)) = (width.checked_mul(scale), height.checked_mul(scale))
        else {
            return false;
        };
        target.draw_surface.ensure(draw_w, draw_h);
        self.mask_surface.ensure(draw_w, draw_h);
        self.active_pass = PassTarget::Root;

        for op in ops {
            match *op {
                LowOp::BeginPass { pass, clear_color, clear_stencil } => {
                    self.active_pass = pass;
                    match pass {
                        PassTarget::Root => {
                            if let Some(rect) = clear_color {
                                target.draw_surface.clear_color_rect(rect);
                            }
                            if clear_stencil {
                                target.draw_surface.clear_stencil_all();
                            }
                        }
                        PassTarget::Layer(d) => {
                            self.ensure_layer(d as usize, draw_w, draw_h);
                            let surf = &mut self.layers[d as usize];
                            if let Some(rect) = clear_color {
                                surf.clear_color_rect(rect);
                            }
                            if clear_stencil {
                                surf.clear_stencil_all();
                            }
                        }
                        PassTarget::Mask => {
                            if let Some(rect) = clear_color {
                                self.mask_surface.clear_color_rect(rect);
                            }
                            if clear_stencil {
                                self.mask_surface.clear_stencil_all();
                            }
                        }
                    }
                }
                LowOp::ClearStencil => match self.active_pass {
                    PassTarget::Root => target.draw_surface.clear_stencil_all(),
                    PassTarget::Layer(d) => {
                        if let Some(s) = self.layers.get_mut(d as usize) {
                            s.clear_stencil_all();
                        }
                    }
                    PassTarget::Mask => self.mask_surface.clear_stencil_all(),
                },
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
                    if let PassTarget::Layer(d) = self.active_pass {
                        self.ensure_layer(d as usize, draw_w, draw_h);
                    }
                    let Self {
                        textures,
                        meshes,
                        layers,
                        mask_surface,
                        active_pass,
                        ..
                    } = self;

                    let (positions, uvs, indices): (&[f32], &[f32], &[u32]) = match source {
                        TriSource::CachedMesh(id) => {
                            let Some(m) = meshes.get(&id) else { continue };
                            (&m.positions, &m.uvs, &m.indices)
                        }
                        TriSource::Inline {
                            pos_offset,
                            pos_len,
                            uv_offset,
                            uv_len,
                            idx_offset,
                            idx_len,
                        } => (
                            &scratch.floats[pos_offset..pos_offset + pos_len],
                            &scratch.floats[uv_offset..uv_offset + uv_len],
                            &scratch.indices[idx_offset..idx_offset + idx_len],
                        ),
                    };
                    let tex_opt = if texture_id != 0 {
                        textures.get(&texture_id)
                    } else {
                        None
                    };
                    let surf_tex_opt = if let MeshShaderMode::DynamicSurface { surface_tex, .. } = shader {
                        textures.get(&(surface_tex as u32))
                    } else {
                        None
                    };
                    if matches!(shader, MeshShaderMode::Textured | MeshShaderMode::MaskAlpha) && tex_opt.is_none() {
                        continue;
                    }
                    let [sx, tx, sy, ty] = transform;
                    let [sc_x, sc_y, sc_w, sc_h] = scissor;
                    let sc_x1 = (sc_x + sc_w).min(draw_w) as i64;
                    let sc_y1 = (sc_y + sc_h).min(draw_h) as i64;
                    let sc_x0 = sc_x.min(draw_w) as i64;
                    let sc_y0 = sc_y.min(draw_h) as i64;
                    if sc_x0 >= sc_x1 || sc_y0 >= sc_y1 {
                        continue;
                    }

                    let (dst_surf, mask_ref): (&mut SwSurface, Option<&SwSurface>) = match *active_pass {
                        PassTarget::Root => (&mut target.draw_surface, Some(&*mask_surface)),
                        PassTarget::Layer(d) => (&mut layers[d as usize], Some(&*mask_surface)),
                        PassTarget::Mask => (mask_surface, None),
                    };
                    let surf_stride = dst_surf.width as usize;
                    let mask_stride = mask_ref.map_or(0, |m| m.width as usize);

                    for tri in indices.chunks_exact(3) {
                        let (ia, ib, ic) = (tri[0] as usize, tri[1] as usize, tri[2] as usize);
                        if ia * 2 + 1 >= positions.len()
                            || ib * 2 + 1 >= positions.len()
                            || ic * 2 + 1 >= positions.len()
                        {
                            continue;
                        }
                        let (raw_ax, raw_ay) = (positions[ia * 2], positions[ia * 2 + 1]);
                        let (mut raw_bx, mut raw_by) = (positions[ib * 2], positions[ib * 2 + 1]);
                        let (mut raw_cx, mut raw_cy) = (positions[ic * 2], positions[ic * 2 + 1]);
                        let (ax, ay) = (sx * raw_ax + tx, sy * raw_ay + ty);
                        let (mut bx, mut by) = (sx * raw_bx + tx, sy * raw_by + ty);
                        let (mut cx, mut cy) = (sx * raw_cx + tx, sy * raw_cy + ty);
                        let mut area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
                        if area.abs() < 1e-12 || !area.is_finite() {
                            continue;
                        }
                        match cull {
                            CullMode::None => {}
                            CullMode::BackCcwFront => {
                                if area > 0.0 {
                                    continue;
                                }
                            }
                            CullMode::FrontCwFront => {
                                if area < 0.0 {
                                    continue;
                                }
                            }
                        }
                        let mut ib_eff = ib;
                        let mut ic_eff = ic;
                        // Canonicalize non-culled CW triangles to area < 0 so top-left edge tie-breaking is water-tight.
                        if area > 0.0 {
                            std::mem::swap(&mut bx, &mut cx);
                            std::mem::swap(&mut by, &mut cy);
                            std::mem::swap(&mut raw_bx, &mut raw_cx);
                            std::mem::swap(&mut raw_by, &mut raw_cy);
                            std::mem::swap(&mut ib_eff, &mut ic_eff);
                            area = -area;
                        }

                        let x0 = ((ax.min(bx).min(cx) - 0.5).floor() as i64).max(sc_x0);
                        let x1 = ((ax.max(bx).max(cx) - 0.5).ceil() as i64).min(sc_x1 - 1);
                        let y0 = ((ay.min(by).min(cy) - 0.5).floor() as i64).max(sc_y0);
                        let y1 = ((ay.max(by).max(cy) - 0.5).ceil() as i64).min(sc_y1 - 1);
                        if x0 > x1 || y0 > y1 {
                            continue;
                        }

                        let inv = 1.0 / area;
                        let (dy0, dx0) = (by - cy, cx - bx);
                        let (dy1, dx1) = (cy - ay, ax - cx);
                        let (dy2, dx2) = (ay - by, bx - ax);

                        let has_uvs = ia * 2 + 1 < uvs.len()
                            && ib_eff * 2 + 1 < uvs.len()
                            && ic_eff * 2 + 1 < uvs.len();
                        let (ua, va, ub, vb, uc, vc) = if has_uvs {
                            (
                                uvs[ia * 2],
                                uvs[ia * 2 + 1],
                                uvs[ib_eff * 2],
                                uvs[ib_eff * 2 + 1],
                                uvs[ic_eff * 2],
                                uvs[ic_eff * 2 + 1],
                            )
                        } else {
                            (0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
                        };

                        // Estimate mipmap LOD across triangle from screen-space UV gradients.
                        let lod = if let Some(tex) = tex_opt {
                            if tex.mips.len() > 1 && has_uvs {
                                let m0 = &tex.mips[0];
                                let dw0_dx = (cy - by) * inv;
                                let dw1_dx = (ay - cy) * inv;
                                let dw2_dx = -dw0_dx - dw1_dx;
                                let dw0_dy = (bx - cx) * inv;
                                let dw1_dy = (cx - ax) * inv;
                                let dw2_dy = -dw0_dy - dw1_dy;
                                let du_dx = (dw0_dx * ua + dw1_dx * ub + dw2_dx * uc) * m0.width as f32;
                                let dv_dx = (dw0_dx * va + dw1_dx * vb + dw2_dx * vc) * m0.height as f32;
                                let du_dy = (dw0_dy * ua + dw1_dy * ub + dw2_dy * uc) * m0.width as f32;
                                let dv_dy = (dw0_dy * va + dw1_dy * vb + dw2_dy * vc) * m0.height as f32;
                                let rho2 = (du_dx * du_dx + dv_dx * dv_dx)
                                    .max(du_dy * du_dy + dv_dy * dv_dy);
                                if rho2 > 1.0 {
                                    0.5 * rho2.log2()
                                } else {
                                    0.0
                                }
                            } else {
                                0.0
                            }
                        } else {
                            0.0
                        };

                        for y in y0..=y1 {
                            let py = y as f32 + 0.5;
                            let cy_py = cy - py;
                            let by_py = by - py;
                            let ay_py = ay - py;
                            let dst_row = y as usize * surf_stride;
                            let mask_row = y as usize * mask_stride;
                            for x in x0..=x1 {
                                let px = x as f32 + 0.5;
                                // Since area < 0, points inside have negative cross products; negate so inside >= 0.
                                let e0 = -((bx - px) * cy_py - by_py * (cx - px));
                                let e1 = -((cx - px) * ay_py - cy_py * (ax - px));
                                let e2 = -((ax - px) * by_py - ay_py * (bx - px));
                                if !inside_top_left(e0, dy0, dx0)
                                    || !inside_top_left(e1, dy1, dx1)
                                    || !inside_top_left(e2, dy2, dx2)
                                {
                                    continue;
                                }
                                let w0 = -e0 * inv;
                                let w1 = -e1 * inv;
                                let w2 = 1.0 - w0 - w1;
                                let p_idx = dst_row + x as usize;
                                match stencil {
                                    StencilMode::Disabled => {}
                                    StencilMode::WriteOne => {
                                        dst_surf.stencil[p_idx] = 1;
                                    }
                                    StencilMode::TestEqualOne => {
                                        if dst_surf.stencil[p_idx] != 1 {
                                            continue;
                                        }
                                    }
                                    StencilMode::InvertEvenOdd => {
                                        dst_surf.stencil[p_idx] ^= 0xff;
                                    }
                                    StencilMode::CoverEvenOddAndZero => {
                                        if dst_surf.stencil[p_idx] == 0 {
                                            continue;
                                        }
                                        dst_surf.stencil[p_idx] = 0;
                                    }
                                }
                                if !color_write {
                                    continue;
                                }

                                let u = w0 * ua + w1 * ub + w2 * uc;
                                let v = w0 * va + w1 * vb + w2 * vc;
                                let frag = match shader {
                                    MeshShaderMode::SolidColor(rgba) => rgba,
                                    MeshShaderMode::MaskAlpha => {
                                        let tex = tex_opt.unwrap();
                                        let a = sample_texture(tex, u, v, lod, nearest_mag)[3];
                                        if a <= 0.0 {
                                            continue;
                                        }
                                        [0.0, 0.0, 0.0, a]
                                    }
                                    MeshShaderMode::Textured => {
                                        let tex = tex_opt.unwrap();
                                        let s = sample_texture(tex, u, v, lod, nearest_mag);
                                        if s[3] <= 0.0 {
                                            continue;
                                        }
                                        let mut rgb = [
                                            s[0] * multiply[0],
                                            s[1] * multiply[1],
                                            s[2] * multiply[2],
                                        ];
                                        for k in 0..3 {
                                            rgb[k] += screen[k] * (s[3] - rgb[k]);
                                        }
                                        let mut scale_a = opacity;
                                        match mask {
                                            MaskSampling::None => {}
                                            MaskSampling::Normal => {
                                                let m = mask_ref.map_or(1.0, |ms| ms.color[(mask_row + x as usize) * 4 + 3]);
                                                scale_a *= m;
                                            }
                                            MaskSampling::Inverted => {
                                                let m = mask_ref.map_or(1.0, |ms| ms.color[(mask_row + x as usize) * 4 + 3]);
                                                scale_a *= 1.0 - m;
                                            }
                                        }
                                        if scale_a <= 0.0 {
                                            continue;
                                        }
                                        [
                                            rgb[0] * scale_a,
                                            rgb[1] * scale_a,
                                            rgb[2] * scale_a,
                                            s[3] * scale_a,
                                        ]
                                    }
                                    MeshShaderMode::DynamicSurface {
                                        homography_inv,
                                        flip_y,
                                        ..
                                    } => {
                                        let Some(art_tex) = tex_opt else { continue };
                                        let Some(ext_tex) = surf_tex_opt else { continue };
                                        let art_a =
                                            sample_texture(art_tex, u, v, lod, nearest_mag)[3];
                                        if art_a <= 0.001 {
                                            continue;
                                        }
                                        let cx_raw = w0 * raw_ax + w1 * raw_bx + w2 * raw_cx;
                                        let cy_raw = w0 * raw_ay + w1 * raw_by + w2 * raw_cy;
                                        let Some((su, mut sv)) =
                                            project_mat3(homography_inv, cx_raw, cy_raw)
                                        else {
                                            continue;
                                        };
                                        if flip_y {
                                            sv = 1.0 - sv;
                                        }
                                        let ext = sample_texture(
                                            ext_tex,
                                            su.clamp(0.0, 1.0),
                                            sv.clamp(0.0, 1.0),
                                            0.0,
                                            false,
                                        );
                                        if ext[3] <= 0.0 {
                                            continue;
                                        }
                                        let mut rgb = [
                                            ext[0] * multiply[0],
                                            ext[1] * multiply[1],
                                            ext[2] * multiply[2],
                                        ];
                                        for k in 0..3 {
                                            rgb[k] += screen[k] * (ext[3] - rgb[k]);
                                        }
                                        let mut scale_a = art_a * opacity;
                                        match mask {
                                            MaskSampling::None => {}
                                            MaskSampling::Normal => {
                                                let m = mask_ref.map_or(1.0, |ms| ms.color[(mask_row + x as usize) * 4 + 3]);
                                                scale_a *= m;
                                            }
                                            MaskSampling::Inverted => {
                                                let m = mask_ref.map_or(1.0, |ms| ms.color[(mask_row + x as usize) * 4 + 3]);
                                                scale_a *= 1.0 - m;
                                            }
                                        }
                                        if scale_a <= 0.0 {
                                            continue;
                                        }
                                        [
                                            rgb[0] * scale_a,
                                            rgb[1] * scale_a,
                                            rgb[2] * scale_a,
                                            ext[3] * scale_a,
                                        ]
                                    }
                                };
                                hw_blend_apply(
                                    blend,
                                    &mut dst_surf.color[p_idx * 4..p_idx * 4 + 4],
                                    frag,
                                );
                            }
                        }
                    }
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
                    self.active_pass = dst;
                    let [rx, ry, rw, rh] = scissor;
                    let x0 = (rx as usize).min(draw_w as usize);
                    let y0 = (ry as usize).min(draw_h as usize);
                    let x1 = ((rx + rw) as usize).min(draw_w as usize);
                    let y1 = ((ry + rh) as usize).min(draw_h as usize);
                    if x0 >= x1 || y0 >= y1 || src_depth as usize >= self.layers.len() {
                        continue;
                    }
                    let mask_stride = self.mask_surface.width as usize;
                    match dst {
                        PassTarget::Root => {
                            let src_layer = &self.layers[src_depth as usize];
                            let src_stride = src_layer.width as usize;
                            let dst_stride = target.draw_surface.width as usize;
                            for y in y0..y1 {
                                for x in x0..x1 {
                                    let s_off = (y * src_stride + x) * 4;
                                    let la = src_layer.color[s_off + 3];
                                    if la <= 0.0 {
                                        continue;
                                    }
                                    let mut k = opacity;
                                    match mask {
                                        MaskSampling::None => {}
                                        MaskSampling::Normal => {
                                            k *= self.mask_surface.color
                                                [(y * mask_stride + x) * 4 + 3];
                                        }
                                        MaskSampling::Inverted => {
                                            k *= 1.0
                                                - self.mask_surface.color
                                                    [(y * mask_stride + x) * 4 + 3];
                                        }
                                    }
                                    let a = la * k;
                                    if a <= 0.0 {
                                        continue;
                                    }
                                    let inv_la = 1.0 / la;
                                    let mut c = [0.0f32; 3];
                                    for i in 0..3 {
                                        c[i] = (src_layer.color[s_off + i] * inv_la)
                                            .clamp(0.0, 1.0)
                                            * multiply[i];
                                        c[i] += screen[i] - c[i] * screen[i];
                                    }
                                    let d_off = (y * dst_stride + x) * 4;
                                    composite(
                                        color_mode,
                                        alpha_mode,
                                        &mut target.draw_surface.color[d_off..d_off + 4],
                                        [c[0] * a, c[1] * a, c[2] * a, a],
                                    );
                                }
                            }
                        }
                        PassTarget::Layer(dst_d) => {
                            if dst_d == src_depth || dst_d as usize >= self.layers.len() {
                                continue;
                            }
                            // Copy source region into snapshot_color to satisfy disjoint mutable borrow.
                            let rect_w = x1 - x0;
                            let rect_h = y1 - y0;
                            self.snapshot_color.resize(rect_w * rect_h * 4, 0.0);
                            {
                                let src_layer = &self.layers[src_depth as usize];
                                let src_stride = src_layer.width as usize;
                                for ry_i in 0..rect_h {
                                    let s_off = ((y0 + ry_i) * src_stride + x0) * 4;
                                    let b_off = ry_i * rect_w * 4;
                                    self.snapshot_color[b_off..b_off + rect_w * 4].copy_from_slice(
                                        &src_layer.color[s_off..s_off + rect_w * 4],
                                    );
                                }
                            }
                            let dst_layer = &mut self.layers[dst_d as usize];
                            let dst_stride = dst_layer.width as usize;
                            for ry_i in 0..rect_h {
                                let y = y0 + ry_i;
                                for rx_i in 0..rect_w {
                                    let x = x0 + rx_i;
                                    let b_off = (ry_i * rect_w + rx_i) * 4;
                                    let la = self.snapshot_color[b_off + 3];
                                    if la <= 0.0 {
                                        continue;
                                    }
                                    let mut k = opacity;
                                    match mask {
                                        MaskSampling::None => {}
                                        MaskSampling::Normal => {
                                            k *= self.mask_surface.color
                                                [(y * mask_stride + x) * 4 + 3];
                                        }
                                        MaskSampling::Inverted => {
                                            k *= 1.0
                                                - self.mask_surface.color
                                                    [(y * mask_stride + x) * 4 + 3];
                                        }
                                    }
                                    let a = la * k;
                                    if a <= 0.0 {
                                        continue;
                                    }
                                    let inv_la = 1.0 / la;
                                    let mut c = [0.0f32; 3];
                                    for i in 0..3 {
                                        c[i] = (self.snapshot_color[b_off + i] * inv_la)
                                            .clamp(0.0, 1.0)
                                            * multiply[i];
                                        c[i] += screen[i] - c[i] * screen[i];
                                    }
                                    let d_off = (y * dst_stride + x) * 4;
                                    composite(
                                        color_mode,
                                        alpha_mode,
                                        &mut dst_layer.color[d_off..d_off + 4],
                                        [c[0] * a, c[1] * a, c[2] * a, a],
                                    );
                                }
                            }
                        }
                        PassTarget::Mask => {}
                    }
                }
                LowOp::DrawLines {
                    seg_offset,
                    seg_count,
                    transform,
                    width_px,
                    color_premul,
                    once_stencil,
                    scissor,
                } => {
                    let [sx, tx, sy, ty] = transform;
                    let [sc_x, sc_y, sc_w, sc_h] = scissor;
                    let sc_x0 = sc_x.min(draw_w) as i64;
                    let sc_y0 = sc_y.min(draw_h) as i64;
                    let sc_x1 = (sc_x + sc_w).min(draw_w) as i64;
                    let sc_y1 = (sc_y + sc_h).min(draw_h) as i64;
                    if sc_x0 >= sc_x1 || sc_y0 >= sc_y1 {
                        continue;
                    }
                    let dst_surf: &mut SwSurface = match self.active_pass {
                        PassTarget::Root => &mut target.draw_surface,
                        PassTarget::Layer(d) => {
                            self.ensure_layer(d as usize, draw_w, draw_h);
                            &mut self.layers[d as usize]
                        }
                        PassTarget::Mask => &mut self.mask_surface,
                    };
                    let stride = dst_surf.width as usize;
                    let reach = width_px * 0.5 + 1.0;
                    let segs = &scratch.floats[seg_offset..seg_offset + seg_count * 4];
                    for seg in segs.chunks_exact(4) {
                        let pa_x = sx * seg[0] + tx;
                        let pa_y = sy * seg[1] + ty;
                        let pb_x = sx * seg[2] + tx;
                        let pb_y = sy * seg[3] + ty;
                        let dx = pb_x - pa_x;
                        let dy = pb_y - pa_y;
                        let span = (dx * dx + dy * dy).sqrt().max(1e-4);
                        let (dir_x, dir_y) = (dx / span, dy / span);
                        let (nx, ny) = (-dir_y, dir_x);

                        let x0 = ((pa_x.min(pb_x) - reach - 1.0).floor() as i64).max(sc_x0);
                        let x1 = ((pa_x.max(pb_x) + reach + 1.0).ceil() as i64).min(sc_x1 - 1);
                        let y0 = ((pa_y.min(pb_y) - reach - 1.0).floor() as i64).max(sc_y0);
                        let y1 = ((pa_y.max(pb_y) + reach + 1.0).ceil() as i64).min(sc_y1 - 1);
                        if x0 > x1 || y0 > y1 {
                            continue;
                        }
                        for y in y0..=y1 {
                            let py = y as f32 + 0.5;
                            let row = y as usize * stride;
                            for x in x0..=x1 {
                                let px = x as f32 + 0.5;
                                let rx = px - pa_x;
                                let ry = py - pa_y;
                                let along = rx * dir_x + ry * dir_y;
                                if along < -0.5 || along > span + 0.5 {
                                    continue;
                                }
                                let across = (rx * nx + ry * ny).abs();
                                let cov = (width_px * 0.5 + 0.5 - across).clamp(0.0, 1.0);
                                if cov <= 0.0 || (once_stencil && cov < 0.5) {
                                    continue;
                                }
                                let p_idx = row + x as usize;
                                if once_stencil {
                                    if dst_surf.stencil[p_idx] != 0 {
                                        continue;
                                    }
                                    dst_surf.stencil[p_idx] = 1;
                                }
                                let frag = [
                                    color_premul[0] * cov,
                                    color_premul[1] * cov,
                                    color_premul[2] * cov,
                                    color_premul[3] * cov,
                                ];
                                hw_blend_apply(
                                    HwBlend::SourceOver,
                                    &mut dst_surf.color[p_idx * 4..p_idx * 4 + 4],
                                    frag,
                                );
                            }
                        }
                    }
                }
                LowOp::DrawPoints {
                    pt_offset,
                    pt_count,
                    transform,
                    radius_px,
                    ring_px,
                    fill_premul,
                    stroke_premul,
                    once_stencil,
                    scissor,
                } => {
                    let [sx, tx, sy, ty] = transform;
                    let [sc_x, sc_y, sc_w, sc_h] = scissor;
                    let sc_x0 = sc_x.min(draw_w) as i64;
                    let sc_y0 = sc_y.min(draw_h) as i64;
                    let sc_x1 = sc_x.saturating_add(sc_w).min(draw_w) as i64;
                    let sc_y1 = sc_y.saturating_add(sc_h).min(draw_h) as i64;
                    if sc_x0 >= sc_x1 || sc_y0 >= sc_y1 {
                        continue;
                    }
                    let dst_surf: &mut SwSurface = match self.active_pass {
                        PassTarget::Root => &mut target.draw_surface,
                        PassTarget::Layer(d) => {
                            self.ensure_layer(d as usize, draw_w, draw_h);
                            &mut self.layers[d as usize]
                        }
                        PassTarget::Mask => &mut self.mask_surface,
                    };
                    let stride = dst_surf.width as usize;
                    let extent = radius_px + 1.0;
                    let max_r = radius_px + 0.5;
                    let max_r2 = max_r * max_r;
                    let pts = &scratch.floats[pt_offset..pt_offset + pt_count * 2];
                    for pt in pts.chunks_exact(2) {
                        let pc_x = sx * pt[0] + tx;
                        let pc_y = sy * pt[1] + ty;
                        let x0 = ((pc_x - extent).floor() as i64).max(sc_x0);
                        let x1 = ((pc_x + extent).ceil() as i64).min(sc_x1 - 1);
                        let y0 = ((pc_y - extent).floor() as i64).max(sc_y0);
                        let y1 = ((pc_y + extent).ceil() as i64).min(sc_y1 - 1);
                        if x0 > x1 || y0 > y1 {
                            continue;
                        }
                        for y in y0..=y1 {
                            let dy = (y as f32 + 0.5) - pc_y;
                            let dy2 = dy * dy;
                            let row = y as usize * stride;
                            for x in x0..=x1 {
                                let dx = (x as f32 + 0.5) - pc_x;
                                let d2 = dx * dx + dy2;
                                if d2 >= max_r2 {
                                    continue;
                                }
                                let d = d2.sqrt();
                                let outside = (d - radius_px + 0.5).clamp(0.0, 1.0);
                                let cov = 1.0 - outside;
                                if cov <= 0.0 || (once_stencil && cov < 0.5) {
                                    continue;
                                }
                                let p_idx = row + x as usize;
                                if once_stencil {
                                    if dst_surf.stencil[p_idx] != 0 {
                                        continue;
                                    }
                                    dst_surf.stencil[p_idx] = 1;
                                }
                                let inside = if ring_px > 0.0 {
                                    (d - (radius_px - ring_px) + 0.5).clamp(0.0, 1.0)
                                } else {
                                    0.0
                                };
                                let mut frag = [0.0f32; 4];
                                for c in 0..4 {
                                    let mixed = fill_premul[c]
                                        + (stroke_premul[c] - fill_premul[c]) * inside;
                                    frag[c] = mixed * cov;
                                }
                                hw_blend_apply(
                                    HwBlend::SourceOver,
                                    &mut dst_surf.color[p_idx * 4..p_idx * 4 + 4],
                                    frag,
                                );
                            }
                        }
                    }
                }
            }
        }

        // Resolve or convert premultiplied float surface -> `target.resolved_rgba8` (`0..width x 0..height`).
        let w = width.max(1) as usize;
        let h = height.max(1) as usize;
        let cap_w = target.capacity_width as usize;
        let src_stride = target.draw_surface.width as usize;
        if scale == 2 {
            for y in 0..h {
                let r0 = (y * 2) * src_stride;
                let r1 = (y * 2 + 1) * src_stride;
                let dst_row = y * cap_w * 4;
                for x in 0..w {
                    let c00 = (r0 + x * 2) * 4;
                    let c10 = (r0 + x * 2 + 1) * 4;
                    let c01 = (r1 + x * 2) * 4;
                    let c11 = (r1 + x * 2 + 1) * 4;
                    let d = dst_row + x * 4;
                    for ch in 0..4 {
                        let avg = 0.25
                            * (target.draw_surface.color[c00 + ch]
                                + target.draw_surface.color[c10 + ch]
                                + target.draw_surface.color[c01 + ch]
                                + target.draw_surface.color[c11 + ch]);
                        target.resolved_rgba8[d + ch] = (avg.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
                    }
                }
            }
        } else {
            for y in 0..h {
                let src_row = y * src_stride * 4;
                let dst_row = y * cap_w * 4;
                crate::render::to_rgba8(
                    &target.draw_surface.color[src_row..src_row + w * 4],
                    false,
                    &mut target.resolved_rgba8[dst_row..dst_row + w * 4],
                );
            }
        }
        true
    }
}
