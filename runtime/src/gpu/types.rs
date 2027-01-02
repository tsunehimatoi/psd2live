//! Shared GPU C ABI constants, backend-agnostic frame IR, pixel/mip helpers, and binary scene decoder.

#[cfg(p2l_has_gpu_backend)]
use crate::render::Affine;
use std::ffi::{c_char, c_void};

// Public C ABI constants (`include/p2l_runtime.h`).
pub const BACKEND_NONE: i32 = 0;
pub const BACKEND_SOFTWARE: i32 = 1;
pub const BACKEND_METAL: i32 = 2;
pub const BACKEND_D3D12: i32 = 3;
pub const BACKEND_OPENGL: i32 = 4;
pub const BACKEND_D3D11: i32 = 5;
pub const BACKEND_VULKAN: i32 = 6;

pub type GlGetProcAddress =
    unsafe extern "C" fn(symbol: *const c_char, user: *mut c_void) -> *const c_void;

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct VulkanInit {
    pub struct_size: u32,
    pub graphics_queue_family: u32,
    pub instance: u64,
    pub physical_device: u64,
    pub device: u64,
    pub graphics_queue: u64,
    pub get_instance_proc_addr: *const c_void,
}

pub const PIXEL_BGRA8_PREMUL: i32 = 0;
pub const PIXEL_RGBA8_PREMUL: i32 = 1;
pub const PIXEL_RGBA8_STRAIGHT: i32 = 2;
pub const PIXEL_BGRA8_STRAIGHT: i32 = 3;

pub const FILTER_NEAREST: i32 = 0;
pub const FILTER_BILINEAR: i32 = 1;
pub const FILTER_TRILINEAR: i32 = 2;
pub const FILTER_ANISO_4X: i32 = 4;
pub const FILTER_ANISO_8X: i32 = 8;
pub const FILTER_ANISO_16X: i32 = 16;

// Binary scene command stream opcodes (`p2l_gpu_draw_canvas_scene`, 32-bit word aligned).
pub const CMD_DRAW_LEAF: u32 = 1;
pub const CMD_BEGIN_GROUP: u32 = 2;
pub const CMD_END_GROUP: u32 = 3;
pub const CMD_TEXTURE_QUAD: u32 = 8;

pub const LEAF_FLAG_INVERT_MASK: u32 = 1;
pub const LEAF_FLAG_CULL_BACKFACES: u32 = 2;
pub const LEAF_FLAG_NEAREST_MAG: u32 = 4;
pub const LEAF_FLAG_HAS_TINT: u32 = 8;

pub const GROUP_FLAG_INVERT_MASK: u32 = 1;
pub const QUAD_FLAG_NEAREST_MAG: u32 = 1;

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug)]
pub(crate) struct MipLevel<'a> {
    pub width: u32,
    pub height: u32,
    pub bgra_premul: &'a [u8],
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct TargetInfo {
    pub native_texture: u64,
    pub capacity_width: u32,
    pub capacity_height: u32,
    pub native_format: i32,
    #[allow(dead_code)]
    pub effective_samples: u32,
    #[cfg_attr(not(p2l_has_gpu_backend), allow(dead_code))]
    pub effective_scale: u32,
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum PassTarget {
    Root,
    Layer(u32),
    Mask,
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug)]
pub(crate) enum TriSource {
    CachedMesh(u32),
    Inline {
        pos_offset: usize,
        pos_len: usize,
        uv_offset: usize,
        uv_len: usize,
        idx_offset: usize,
        idx_len: usize,
    },
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug)]
pub(crate) enum MeshShaderMode {
    Textured,
    SolidColor([f32; 4]),
    MaskAlpha,
    DynamicSurface {
        surface_tex: u64,
        homography_inv: [f32; 9],
        flip_y: bool,
    },
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum HwBlend {
    SourceOver,
    CubismAdd,
    CubismMultiply,
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum MaskSampling {
    None,
    Normal,
    Inverted,
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum CullMode {
    None,
    BackCcwFront,
    FrontCwFront,
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum StencilMode {
    Disabled,
    WriteOne,
    TestEqualOne,
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug)]
pub(crate) enum LowOp {
    BeginPass {
        pass: PassTarget,
        clear_color: Option<[u32; 4]>,
        clear_stencil: bool,
    },
    ClearStencil,
    DrawTriangles {
        source: TriSource,
        transform: [f32; 4],
        texture_id: u32,
        shader: MeshShaderMode,
        blend: HwBlend,
        multiply: [f32; 3],
        screen: [f32; 3],
        opacity: f32,
        mask: MaskSampling,
        cull: CullMode,
        nearest_mag: bool,
        stencil: StencilMode,
        color_write: bool,
        scissor: [u32; 4],
    },
    CompositeLayer {
        src_depth: u32,
        dst: PassTarget,
        scissor: [u32; 4],
        color_mode: u8,
        alpha_mode: u8,
        opacity: f32,
        multiply: [f32; 3],
        screen: [f32; 3],
        mask: MaskSampling,
    },
}

#[cfg(p2l_has_gpu_backend)]
#[derive(Default)]
pub(crate) struct FrameScratch {
    pub floats: Vec<f32>,
    pub indices: Vec<u32>,
}

#[cfg(p2l_has_gpu_backend)]
impl FrameScratch {
    pub(super) fn clear(&mut self) {
        self.floats.clear();
        self.indices.clear();
    }

    pub(super) fn push_floats(&mut self, slice: &[f32]) -> (usize, usize) {
        let start = self.floats.len();
        self.floats.extend_from_slice(slice);
        (start, slice.len())
    }

    pub(super) fn push_indices(&mut self, slice: &[u32]) -> (usize, usize) {
        let start = self.indices.len();
        self.indices.extend_from_slice(slice);
        (start, slice.len())
    }

    /// Copies a mesh's canvas positions as `view` has backends read them.
    pub(super) fn push_positions(&mut self, positions: &[f32], view: &RigView) -> (usize, usize) {
        let (start, len) = self.push_floats(positions);
        if view.places_vertices {
            view.map.apply_all(&mut self.floats[start..]);
        }
        (start, len)
    }
}

/// How a rig's frame maps canvas pixels to target pixels. Backends scale and offset vertices but cannot turn them, so
/// for a view that rotates or skews, the vertices are placed in target pixels while they are copied into the frame,
/// and backends leave them where they are.
#[cfg(p2l_has_gpu_backend)]
#[derive(Clone, Copy, Debug)]
pub(super) struct RigView {
    pub(super) map: Affine,
    pub(super) places_vertices: bool,
    /// What backends apply to the copied vertices: `[scale_x, offset_x, scale_y, offset_y]`.
    pub(super) backend_transform: [f32; 4],
}

#[cfg(p2l_has_gpu_backend)]
impl RigView {
    /// `map` gives image pixels; the target has `supersampling` pixels for each of them on both axes.
    pub(super) fn new(map: Affine, supersampling: f32) -> Self {
        let s = supersampling;
        let map = Affine { a: map.a * s, b: map.b * s, c: map.c * s, d: map.d * s, tx: map.tx * s, ty: map.ty * s };
        let places_vertices = map.b != 0.0 || map.c != 0.0;
        Self {
            map,
            places_vertices,
            backend_transform: if places_vertices { [1.0, 0.0, 1.0, 0.0] } else { [map.a, map.tx, map.d, map.ty] },
        }
    }
}

/// A canvas scene's `[scale_x, offset_x, scale_y, offset_y]` as a matrix.
#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn scene_map([a, tx, d, ty]: [f32; 4]) -> Affine {
    Affine { a, b: 0.0, c: 0.0, d, tx, ty }
}

#[cfg(p2l_has_gpu_backend)]
pub(crate) trait GpuBackend {
    type Target;
    fn backend_kind(&self) -> i32;
    fn adapter_name_cstr(&self) -> &std::ffi::CStr;
    fn upload_texture(&mut self, mips: &[MipLevel<'_>], filtering: i32) -> Option<u32>;
    fn update_texture(
        &mut self,
        tex_id: u32,
        x: u32,
        y: u32,
        w: u32,
        h: u32,
        bgra_premul: &[u8],
    ) -> bool;
    fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool;
    fn free_texture(&mut self, tex_id: u32);
    fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool;
    fn free_mesh(&mut self, mesh_id: u32);
    fn create_target(&mut self) -> Option<Self::Target>;
    fn ensure_target(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        samples: u32,
        scale: u32,
    ) -> Option<TargetInfo>;
    fn notify_target_state(&mut self, _target: &mut Self::Target, _native_state: u32) {}
    fn read_target_pixels(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        out_rgba_premul: &mut [u8],
    ) -> bool;
    fn destroy_target(&mut self, target: Self::Target);
    fn execute_frame(
        &mut self,
        target: &mut Self::Target,
        width: u32,
        height: u32,
        scratch: &FrameScratch,
        ops: &[LowOp],
    ) -> bool;
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn is_fixed_function(color_mode: u8, alpha_mode: u8) -> bool {
    color_mode == 1 || color_mode == 2 || (color_mode == 0 && alpha_mode == 0)
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn hw_blend_for(color_mode: u8) -> HwBlend {
    match color_mode {
        1 => HwBlend::CubismAdd,
        2 => HwBlend::CubismMultiply,
        _ => HwBlend::SourceOver,
    }
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn sanitize_color_mode(m: i32) -> u8 {
    if (0..=17).contains(&m) {
        m as u8
    } else {
        0
    }
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn sanitize_alpha_mode(m: i32) -> u8 {
    if (0..=4).contains(&m) {
        m as u8
    } else {
        0
    }
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn cull_for_transform(cull_backfaces: bool, map: Affine) -> CullMode {
    // `p2l_render` works this out for itself: the tests compare with it, and shared code would hide its own mistakes.
    if !cull_backfaces {
        CullMode::None
    } else if map.a * map.d - map.b * map.c < 0.0 {
        CullMode::FrontCwFront
    } else {
        CullMode::BackCcwFront
    }
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn union_rect(a: Option<[u32; 4]>, b: Option<[u32; 4]>) -> Option<[u32; 4]> {
    match (a, b) {
        (None, x) | (x, None) => x,
        (Some([ax, ay, aw, ah]), Some([bx, by, bw, bh])) => {
            let x0 = ax.min(bx);
            let y0 = ay.min(by);
            let x1 = (ax + aw).max(bx + bw);
            let y1 = (ay + ah).max(by + bh);
            Some([x0, y0, x1 - x0, y1 - y0])
        }
    }
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn intersect_rect(a: [u32; 4], b: [u32; 4]) -> Option<[u32; 4]> {
    let x0 = a[0].max(b[0]);
    let y0 = a[1].max(b[1]);
    let x1 = (a[0] + a[2]).min(b[0] + b[2]);
    let y1 = (a[1] + a[3]).min(b[1] + b[3]);
    if x1 <= x0 || y1 <= y0 {
        None
    } else {
        Some([x0, y0, x1 - x0, y1 - y0])
    }
}

/// Whether `inner` lies entirely inside `outer`, both `[x, y, width, height]`.
#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn contains_rect(outer: [u32; 4], inner: [u32; 4]) -> bool {
    intersect_rect(outer, inner) == Some(inner)
}

#[cfg(p2l_has_gpu_backend)]
#[inline]
pub(super) fn project_bounds_to_scissor(
    bounds: [f32; 4],
    map: Affine,
    draw_w: u32,
    draw_h: u32,
) -> Option<[u32; 4]> {
    let [min_x, min_y, max_x, max_y] = bounds;
    if !min_x.is_finite() || !min_y.is_finite() || !max_x.is_finite() || !max_y.is_finite() {
        return None;
    }
    // The extremes over all four corners, any of which can hold them once turned: x and y add to them independently.
    let span = |kx: f32, ky: f32, offset: f32| {
        let (x0, x1, y0, y1) = (kx * min_x, kx * max_x, ky * min_y, ky * max_y);
        (x0.min(x1) + y0.min(y1) + offset, x0.max(x1) + y0.max(y1) + offset)
    };
    let (x_min, x_max) = span(map.a, map.b, map.tx);
    let (y_min, y_max) = span(map.c, map.d, map.ty);
    // Coordinates past the range of i64 end up at its limits, where the margin must not wrap around.
    let left = (x_min.floor() as i64).saturating_sub(2).clamp(0, draw_w as i64) as u32;
    let top = (y_min.floor() as i64).saturating_sub(2).clamp(0, draw_h as i64) as u32;
    let right = (x_max.ceil() as i64).saturating_add(2).clamp(0, draw_w as i64) as u32;
    let bottom = (y_max.ceil() as i64).saturating_add(2).clamp(0, draw_h as i64) as u32;
    if right <= left || bottom <= top {
        None
    } else {
        Some([left, top, right - left, bottom - top])
    }
}

/// What a pass clears before it draws inside `rect`, both `[x, y, width, height]`: one pixel more on every side of a
/// layer or a mask, which still hold what earlier parts left there. With MSAA, Mesa's llvmpipe (25.2 does, 26.2 does not)
/// lets half the samples through in the row above a scissor and in the column left of it, and would show those remains.
#[cfg(all(any(feature = "gpu-opengl", feature = "gpu-vulkan"), not(target_arch = "wasm32")))]
pub(super) fn area_to_clear(
    pass: PassTarget,
    [x, y, width, height]: [u32; 4],
    draw_w: u32,
    draw_h: u32,
) -> Option<[u32; 4]> {
    let margin = u32::from(pass != PassTarget::Root);
    let (left, top) = (x.saturating_sub(margin), y.saturating_sub(margin));
    let right = x.saturating_add(width).saturating_add(margin).min(draw_w);
    let bottom = y.saturating_add(height).saturating_add(margin).min(draw_h);
    (width > 0 && height > 0 && left < right && top < bottom)
        .then(|| [left, top, right - left, bottom - top])
}

#[cfg(p2l_has_gpu_backend)]
pub(super) fn convert_to_bgra8_premul<'a>(
    pixels: &'a [u8],
    pixel_count: usize,
    format: i32,
    scratch: &'a mut Vec<u8>,
) -> &'a [u8] {
    let byte_len = pixel_count * 4;
    if format == PIXEL_BGRA8_PREMUL {
        return &pixels[..byte_len];
    }
    scratch.resize(byte_len, 0);
    match format {
        PIXEL_RGBA8_PREMUL => {
            for (src, dst) in pixels[..byte_len]
                .chunks_exact(4)
                .zip(scratch.chunks_exact_mut(4))
            {
                dst[0] = src[2];
                dst[1] = src[1];
                dst[2] = src[0];
                dst[3] = src[3];
            }
        }
        PIXEL_RGBA8_STRAIGHT => {
            for (src, dst) in pixels[..byte_len]
                .chunks_exact(4)
                .zip(scratch.chunks_exact_mut(4))
            {
                let a = src[3] as u32;
                if a == 0 {
                    dst.copy_from_slice(&[0, 0, 0, 0]);
                } else if a == 255 {
                    dst[0] = src[2];
                    dst[1] = src[1];
                    dst[2] = src[0];
                    dst[3] = 255;
                } else {
                    dst[0] = (((src[2] as u32) * a + 127) / 255) as u8;
                    dst[1] = (((src[1] as u32) * a + 127) / 255) as u8;
                    dst[2] = (((src[0] as u32) * a + 127) / 255) as u8;
                    dst[3] = a as u8;
                }
            }
        }
        _ => {
            // PIXEL_BGRA8_STRAIGHT
            for (src, dst) in pixels[..byte_len]
                .chunks_exact(4)
                .zip(scratch.chunks_exact_mut(4))
            {
                let a = src[3] as u32;
                if a == 0 {
                    dst.copy_from_slice(&[0, 0, 0, 0]);
                } else if a == 255 {
                    dst.copy_from_slice(src);
                } else {
                    dst[0] = (((src[0] as u32) * a + 127) / 255) as u8;
                    dst[1] = (((src[1] as u32) * a + 127) / 255) as u8;
                    dst[2] = (((src[2] as u32) * a + 127) / 255) as u8;
                    dst[3] = a as u8;
                }
            }
        }
    }
    scratch.as_slice()
}

/// Generates a 2×2 premultiplied box-filter mipmap chain starting from `level0_bgra` (`w0 × h0`)
/// into `mip_arena`, returning `(width, height, start_offset, byte_len)` for levels `1..N`.
#[cfg(p2l_has_gpu_backend)]
pub(super) fn build_mip_pyramid_into(
    level0_bgra: &[u8],
    w0: u32,
    h0: u32,
    mip_arena: &mut Vec<u8>,
    out_ranges: &mut Vec<(u32, u32, usize, usize)>,
) {
    mip_arena.clear();
    out_ranges.clear();
    if w0 <= 1 && h0 <= 1 {
        return;
    }
    // Pre-reserve 1/3 + slack of L0 so `mip_arena` never reallocates mid-loop.
    let reserve_bytes = (w0 as usize) * (h0 as usize) * 2 + 4096;
    if mip_arena.capacity() < reserve_bytes {
        mip_arena.reserve(reserve_bytes - mip_arena.capacity());
    }

    let mut prev_w = w0 as usize;
    let mut prev_h = h0 as usize;
    let mut prev_in_arena: Option<(usize, usize)> = None;

    while prev_w > 1 || prev_h > 1 {
        let nw = (prev_w / 2).max(1);
        let nh = (prev_h / 2).max(1);
        let dst_start = mip_arena.len();
        let dst_len = nw * nh * 4;
        mip_arena.resize(dst_start + dst_len, 0);

        let (prev_slice_storage, dst_slice) = mip_arena.split_at_mut(dst_start);
        let src_buf: &[u8] = match prev_in_arena {
            Some((p_start, p_len)) => &prev_slice_storage[p_start..p_start + p_len],
            None => level0_bgra,
        };
        let dst_buf = &mut dst_slice[..dst_len];

        if prev_w == nw * 2 && prev_h == nh * 2 {
            // Fast auto-vectorized 2x2 box-filter path for even/power-of-two dimensions (zero bounds checks).
            let src_stride = prev_w * 4;
            let dst_stride = nw * 4;
            let downsample_band = |dst_band: &mut [u8], y_start: usize| {
                for (dy, dst_row) in dst_band.chunks_exact_mut(dst_stride).enumerate() {
                    let y = y_start + dy;
                    let r0 = &src_buf[(y * 2) * src_stride..(y * 2 + 1) * src_stride];
                    let r1 = &src_buf[(y * 2 + 1) * src_stride..(y * 2 + 2) * src_stride];
                    for ((out, p0), p1) in dst_row
                        .chunks_exact_mut(4)
                        .zip(r0.chunks_exact(8))
                        .zip(r1.chunks_exact(8))
                    {
                        out[0] = ((p0[0] as u16 + p0[4] as u16 + p1[0] as u16 + p1[4] as u16 + 2) >> 2) as u8;
                        out[1] = ((p0[1] as u16 + p0[5] as u16 + p1[1] as u16 + p1[5] as u16 + 2) >> 2) as u8;
                        out[2] = ((p0[2] as u16 + p0[6] as u16 + p1[2] as u16 + p1[6] as u16 + 2) >> 2) as u8;
                        out[3] = ((p0[3] as u16 + p0[7] as u16 + p1[3] as u16 + p1[7] as u16 + 2) >> 2) as u8;
                    }
                }
            };
            #[cfg(not(target_arch = "wasm32"))]
            {
                let bands = std::thread::available_parallelism()
                    .map_or(1, |n| n.get())
                    .min(4);
                if bands > 1 && nw * nh >= 512 * 512 && nh >= 8 {
                    let rows_per_band = (nh + bands - 1) / bands;
                    let bytes_per_band = rows_per_band * dst_stride;
                    let mut iter = dst_buf.chunks_mut(bytes_per_band);
                    let first_band = iter.next();
                    let rest_slots: Vec<(usize, std::sync::Mutex<Option<&mut [u8]>>)> = iter
                        .enumerate()
                        .map(|(i, band)| {
                            ((i + 1) * rows_per_band, std::sync::Mutex::new(Some(band)))
                        })
                        .collect();
                    std::thread::scope(|s| {
                        for (y_start, slot) in &rest_slots {
                            let y_start = *y_start;
                            if std::thread::Builder::new()
                                .spawn_scoped(s, move || {
                                    if let Some(band) =
                                        slot.lock().unwrap_or_else(|e| e.into_inner()).take()
                                    {
                                        downsample_band(band, y_start);
                                    }
                                })
                                .is_err()
                            {
                                if let Some(band) =
                                    slot.lock().unwrap_or_else(|e| e.into_inner()).take()
                                {
                                    downsample_band(band, y_start);
                                }
                            }
                        }
                        if let Some(band0) = first_band {
                            downsample_band(band0, 0);
                        }
                    });
                } else {
                    downsample_band(dst_buf, 0);
                }
            }
            #[cfg(target_arch = "wasm32")]
            {
                downsample_band(dst_buf, 0);
            }
        } else {
            for y in 0..nh {
                let sy0 = (y * 2).min(prev_h - 1);
                let sy1 = (y * 2 + 1).min(prev_h - 1);
                let row0 = &src_buf[sy0 * prev_w * 4..(sy0 + 1) * prev_w * 4];
                let row1 = &src_buf[sy1 * prev_w * 4..(sy1 + 1) * prev_w * 4];
                let dst_row = &mut dst_buf[y * nw * 4..(y + 1) * nw * 4];
                for x in 0..nw {
                    let sx0 = (x * 2).min(prev_w - 1) * 4;
                    let sx1 = (x * 2 + 1).min(prev_w - 1) * 4;
                    let out = &mut dst_row[x * 4..x * 4 + 4];
                    for c in 0..4 {
                        let s = row0[sx0 + c] as u16
                            + row0[sx1 + c] as u16
                            + row1[sx0 + c] as u16
                            + row1[sx1 + c] as u16;
                        out[c] = ((s + 2) >> 2) as u8;
                    }
                }
            }
        }
        out_ranges.push((nw as u32, nh as u32, dst_start, dst_len));
        prev_in_arena = Some((dst_start, dst_len));
        prev_w = nw;
        prev_h = nh;
    }
}

#[cfg(p2l_has_gpu_backend)]
pub(super) enum SceneCmd<'a> {
    DrawLeaf {
        mesh_id: u32,
        texture_id: u32,
        blend_mode: u32,
        alpha_mode: u32,
        flags: u32,
        opacity: f32,
        multiply: [f32; 3],
        screen: [f32; 3],
        tint: Option<[f32; 4]>,
        masks: Vec<(u32, u32)>,
    },
    BeginGroup {
        blend_mode: u32,
        alpha_mode: u32,
        flags: u32,
        opacity: f32,
        multiply: [f32; 3],
        screen: [f32; 3],
        masks: Vec<(u32, u32)>,
    },
    EndGroup,
    TextureQuad {
        texture_id: u32,
        flags: u32,
        alpha: f32,
        corners: [f32; 8],
        uvs: [f32; 8],
        clips: &'a [f32],
    },
}

#[cfg(p2l_has_gpu_backend)]
pub(super) fn decode_scene_commands<'a>(words: &'a [u32]) -> Option<Vec<SceneCmd<'a>>> {
    let mut out = Vec::new();
    let mut cur = 0usize;

    macro_rules! next_u32 {
        () => {{
            let v = *words.get(cur)?;
            cur += 1;
            v
        }};
    }
    macro_rules! next_f32 {
        () => {
            f32::from_bits(next_u32!())
        };
    }
    macro_rules! next_f32_slice {
        ($count:expr) => {{
            let n: usize = $count;
            let end = cur.checked_add(n)?;
            let slice_u32 = words.get(cur..end)?;
            cur = end;
            unsafe { std::slice::from_raw_parts(slice_u32.as_ptr() as *const f32, n) }
        }};
    }

    while cur < words.len() {
        let op = next_u32!();
        match op {
            CMD_DRAW_LEAF => {
                let mesh_id = next_u32!();
                let texture_id = next_u32!();
                let blend_mode = next_u32!();
                let alpha_mode = next_u32!();
                let flags = next_u32!();
                let opacity = next_f32!();
                let multiply = [next_f32!(), next_f32!(), next_f32!()];
                let screen = [next_f32!(), next_f32!(), next_f32!()];
                let tint = if (flags & LEAF_FLAG_HAS_TINT) != 0 {
                    Some([next_f32!(), next_f32!(), next_f32!(), next_f32!()])
                } else {
                    None
                };
                let mask_count = next_u32!() as usize;
                if cur.checked_add(mask_count.checked_mul(2)?)? > words.len() {
                    return None;
                }
                let mut masks = Vec::with_capacity(mask_count);
                for _ in 0..mask_count {
                    masks.push((next_u32!(), next_u32!()));
                }
                out.push(SceneCmd::DrawLeaf {
                    mesh_id,
                    texture_id,
                    blend_mode,
                    alpha_mode,
                    flags,
                    opacity,
                    multiply,
                    screen,
                    tint,
                    masks,
                });
            }
            CMD_BEGIN_GROUP => {
                let blend_mode = next_u32!();
                let alpha_mode = next_u32!();
                let flags = next_u32!();
                let opacity = next_f32!();
                let multiply = [next_f32!(), next_f32!(), next_f32!()];
                let screen = [next_f32!(), next_f32!(), next_f32!()];
                let mask_count = next_u32!() as usize;
                if cur.checked_add(mask_count.checked_mul(2)?)? > words.len() {
                    return None;
                }
                let mut masks = Vec::with_capacity(mask_count);
                for _ in 0..mask_count {
                    masks.push((next_u32!(), next_u32!()));
                }
                out.push(SceneCmd::BeginGroup {
                    blend_mode,
                    alpha_mode,
                    flags,
                    opacity,
                    multiply,
                    screen,
                    masks,
                });
            }
            CMD_END_GROUP => {
                out.push(SceneCmd::EndGroup);
            }
            CMD_TEXTURE_QUAD => {
                let texture_id = next_u32!();
                let flags = next_u32!();
                let alpha = next_f32!();
                let mut corners = [0.0f32; 8];
                for slot in &mut corners {
                    *slot = next_f32!();
                }
                let mut uvs = [0.0f32; 8];
                for slot in &mut uvs {
                    *slot = next_f32!();
                }
                let clip_count = next_u32!() as usize;
                let clips = next_f32_slice!(clip_count.checked_mul(4)?);
                out.push(SceneCmd::TextureQuad {
                    texture_id,
                    flags,
                    alpha,
                    corners,
                    uvs,
                    clips,
                });
            }
            _ => return None,
        }
    }
    Some(out)
}
