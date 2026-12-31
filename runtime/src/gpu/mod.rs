//! Unified multi-platform 2D GPU rendering subsystem (`p2l_gpu_*`, ABI 1.8).
//!
//! Shares the host's native device/context (`id<MTLDevice>` + `id<MTLCommandQueue>` on macOS/iOS
//! Metal; `ID3D12Device*` + `ID3D12CommandQueue*` on Windows Direct3D 12; `ID3D11Device*` +
//! `ID3D11DeviceContext*` on Windows Direct3D 11; OpenGL 3.3 Core / OpenGL ES 3.0; Vulkan 1.1+),
//! alongside a bit-accurate cross-platform reference `SoftwareBackend` (`P2L_GPU_BACKEND_SOFTWARE`)
//! for headless conformance testing and driverless fallback.

#![cfg_attr(
    not(any(feature = "editor-canvas", feature = "skiko-interop", test)),
    allow(dead_code)
)]

pub mod software;

#[cfg(any(target_os = "macos", target_os = "ios"))]
pub mod metal;

#[cfg(target_os = "windows")]
pub mod d3d12;

#[cfg(target_os = "windows")]
pub mod d3d11;

#[cfg(not(target_arch = "wasm32"))]
pub mod opengl;

#[cfg(not(target_arch = "wasm32"))]
pub mod vulkan;

#[cfg(all(test, not(target_arch = "wasm32")))]
mod driver_turn;

use crate::eval::{render_group_part, RENDER_END_GROUP};
use crate::ffi::Handle;
use crate::rig::TextureKind;
use std::collections::HashMap;
#[cfg(target_arch = "wasm32")]
use std::ffi::c_char;
use std::ffi::{c_void, CStr};

// Public C ABI constants (`include/p2l_runtime.h`).
pub const BACKEND_NONE: i32 = 0;
pub const BACKEND_SOFTWARE: i32 = 1;
pub const BACKEND_METAL: i32 = 2;
pub const BACKEND_D3D12: i32 = 3;
pub const BACKEND_OPENGL: i32 = 4;
pub const BACKEND_D3D11: i32 = 5;
pub const BACKEND_VULKAN: i32 = 6;

#[cfg(not(target_arch = "wasm32"))]
pub use opengl::GlGetProcAddress;

#[cfg(target_arch = "wasm32")]
pub type GlGetProcAddress =
    unsafe extern "C" fn(symbol: *const c_char, user: *mut c_void) -> *const c_void;

#[cfg(not(target_arch = "wasm32"))]
pub use vulkan::VulkanInit;

#[cfg(target_arch = "wasm32")]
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
pub const CMD_LINE_BATCH: u32 = 4;
pub const CMD_POINT_BATCH: u32 = 5;
pub const CMD_POLYLINE_BATCH: u32 = 6;
pub const CMD_FILL_BATCH: u32 = 7;
pub const CMD_TEXTURE_QUAD: u32 = 8;

pub const LEAF_FLAG_INVERT_MASK: u32 = 1;
pub const LEAF_FLAG_CULL_BACKFACES: u32 = 2;
pub const LEAF_FLAG_NEAREST_MAG: u32 = 4;
pub const LEAF_FLAG_HAS_TINT: u32 = 8;

pub const GROUP_FLAG_INVERT_MASK: u32 = 1;
pub const QUAD_FLAG_NEAREST_MAG: u32 = 1;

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
    pub effective_scale: u32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum PassTarget {
    Root,
    Layer(u32),
    Mask,
}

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

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum HwBlend {
    SourceOver,
    CubismAdd,
    CubismMultiply,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum MaskSampling {
    None,
    Normal,
    Inverted,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum CullMode {
    None,
    BackCcwFront,
    FrontCwFront,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum StencilMode {
    Disabled,
    WriteOne,
    TestEqualOne,
    InvertEvenOdd,
    CoverEvenOddAndZero,
}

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
    DrawLines {
        seg_offset: usize,
        seg_count: usize,
        transform: [f32; 4],
        width_px: f32,
        color_premul: [f32; 4],
        once_stencil: bool,
        scissor: [u32; 4],
    },
    DrawPoints {
        pt_offset: usize,
        pt_count: usize,
        transform: [f32; 4],
        radius_px: f32,
        ring_px: f32,
        fill_premul: [f32; 4],
        stroke_premul: [f32; 4],
        once_stencil: bool,
        scissor: [u32; 4],
    },
}

#[derive(Default)]
pub(crate) struct FrameScratch {
    pub floats: Vec<f32>,
    pub indices: Vec<u32>,
}

impl FrameScratch {
    fn clear(&mut self) {
        self.floats.clear();
        self.indices.clear();
    }

    fn push_floats(&mut self, slice: &[f32]) -> (usize, usize) {
        let start = self.floats.len();
        self.floats.extend_from_slice(slice);
        (start, slice.len())
    }

    fn push_indices(&mut self, slice: &[u32]) -> (usize, usize) {
        let start = self.indices.len();
        self.indices.extend_from_slice(slice);
        (start, slice.len())
    }
}

pub(crate) trait GpuBackend {
    type Target;
    fn backend_kind(&self) -> i32;
    fn adapter_name_cstr(&self) -> &CStr;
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

#[inline]
fn is_fixed_function(color_mode: u8, alpha_mode: u8) -> bool {
    color_mode == 1 || color_mode == 2 || (color_mode == 0 && alpha_mode == 0)
}

#[inline]
fn hw_blend_for(color_mode: u8) -> HwBlend {
    match color_mode {
        1 => HwBlend::CubismAdd,
        2 => HwBlend::CubismMultiply,
        _ => HwBlend::SourceOver,
    }
}

#[inline]
fn sanitize_color_mode(m: i32) -> u8 {
    if (0..=17).contains(&m) {
        m as u8
    } else {
        0
    }
}

#[inline]
fn sanitize_alpha_mode(m: i32) -> u8 {
    if (0..=4).contains(&m) {
        m as u8
    } else {
        0
    }
}

#[inline]
fn argb_to_premul_rgba(argb: u32) -> [f32; 4] {
    let a = ((argb >> 24) & 0xff) as f32 / 255.0;
    let r = ((argb >> 16) & 0xff) as f32 / 255.0;
    let g = ((argb >> 8) & 0xff) as f32 / 255.0;
    let b = (argb & 0xff) as f32 / 255.0;
    [r * a, g * a, b * a, a]
}

#[inline]
fn cull_for_transform(cull_backfaces: bool, transform: [f32; 4]) -> CullMode {
    if !cull_backfaces {
        CullMode::None
    } else if transform[0] * transform[2] < 0.0 {
        CullMode::FrontCwFront
    } else {
        CullMode::BackCcwFront
    }
}

#[inline]
fn union_rect(a: Option<[u32; 4]>, b: Option<[u32; 4]>) -> Option<[u32; 4]> {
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

#[inline]
fn intersect_rect(a: [u32; 4], b: [u32; 4]) -> Option<[u32; 4]> {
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
#[inline]
fn contains_rect(outer: [u32; 4], inner: [u32; 4]) -> bool {
    intersect_rect(outer, inner) == Some(inner)
}

#[inline]
fn project_bounds_to_scissor(
    bounds: [f32; 4],
    transform: [f32; 4],
    draw_w: u32,
    draw_h: u32,
) -> Option<[u32; 4]> {
    let [min_x, min_y, max_x, max_y] = bounds;
    if !min_x.is_finite() || !min_y.is_finite() || !max_x.is_finite() || !max_y.is_finite() {
        return None;
    }
    let px0 = transform[0] * min_x + transform[1];
    let px1 = transform[0] * max_x + transform[1];
    let py0 = transform[2] * min_y + transform[3];
    let py1 = transform[2] * max_y + transform[3];
    let left = (px0.min(px1).floor() as i64 - 2).clamp(0, draw_w as i64) as u32;
    let top = (py0.min(py1).floor() as i64 - 2).clamp(0, draw_h as i64) as u32;
    let right = (px0.max(px1).ceil() as i64 + 2).clamp(0, draw_w as i64) as u32;
    let bottom = (py0.max(py1).ceil() as i64 + 2).clamp(0, draw_h as i64) as u32;
    if right <= left || bottom <= top {
        None
    } else {
        Some([left, top, right - left, bottom - top])
    }
}

fn convert_to_bgra8_premul<'a>(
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
fn build_mip_pyramid_into(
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

pub(crate) struct GpuEngine<B: GpuBackend> {
    pub backend: B,
    pixel_scratch: Vec<u8>,
    mip_arena: Vec<u8>,
    mip_ranges: Vec<(u32, u32, usize, usize)>,
    mesh_bounds: HashMap<u32, [f32; 4]>,
    frame_scratch: FrameScratch,
    ops: Vec<LowOp>,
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

    /// Pathway A: Zero-copy direct GPU rendering of an evaluated `P2lRig` (`ffi::Handle`).
    #[allow(clippy::too_many_arguments)]
    pub fn draw_rig(
        &mut self,
        target: &mut B::Target,
        target_scale: u32,
        handle: &Handle,
        page_textures: &[u32],
        width: u32,
        height: u32,
        scale: f32,
        offset_x: f32,
        offset_y: f32,
    ) -> bool {
        let ssaa = target_scale.max(1);
        let (Some(draw_w), Some(draw_h)) =
            (width.max(1).checked_mul(ssaa), height.max(1).checked_mul(ssaa))
        else {
            return false;
        };
        let full_scissor = [0, 0, draw_w, draw_h];
        let s_f = ssaa as f32;
        let view_tr = [scale * s_f, offset_x * s_f, scale * s_f, offset_y * s_f];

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
            view_tr,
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
        view_tr: [f32; 4],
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
                    view_tr,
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
                    view_tr,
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
        view_tr: [f32; 4],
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
                        acc = union_rect(acc, project_bounds_to_scissor(b, view_tr, draw_w, draw_h));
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
        view_tr: [f32; 4],
    ) -> bool {
        let mut key = Vec::with_capacity(mask_meshes.len());
        for &mid in mask_meshes {
            let m = mid as usize;
            let Some(mesh) = handle.model.rig.meshes.get(m) else { continue };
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
            let (po, pl) = self.frame_scratch.push_floats(pos);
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
                transform: view_tr,
                texture_id: tid,
                shader: MeshShaderMode::MaskAlpha,
                blend: HwBlend::SourceOver,
                multiply: [1.0; 3],
                screen: [0.0; 3],
                opacity: 1.0,
                mask: MaskSampling::None,
                cull: cull_for_transform(mesh.culling, view_tr),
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
        view_tr: [f32; 4],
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
        let Some(mesh_sc) = project_bounds_to_scissor(bounds, view_tr, draw_w, draw_h) else {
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
                let corners = crate::surface::surface_canvas_corners(
                    &handle.model.rig,
                    &handle.evaluator.pose,
                    surf,
                )?;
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

        let (po, pl) = self.frame_scratch.push_floats(pos);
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
                self.emit_rig_mask_pass(handle, pages, &mask_ids, surface, scissor, view_tr);
            }
            self.ops.push(LowOp::DrawTriangles {
                source: tri_src,
                transform: view_tr,
                texture_id: tid,
                shader,
                blend: hw_blend_for(color_mode),
                multiply,
                screen,
                opacity,
                mask: mask_sampling,
                cull: cull_for_transform(mesh.culling, view_tr),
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
                    view_tr,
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
                transform: view_tr,
                texture_id: tid,
                shader,
                blend: HwBlend::SourceOver,
                multiply,
                screen,
                opacity,
                mask: mask_sampling,
                cull: cull_for_transform(mesh.culling, view_tr),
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
        view_tr: [f32; 4],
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
                view_tr,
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
                view_tr,
                draw_w,
                draw_h,
            );
            return;
        }

        let Some(raw_sc) =
            Self::rig_span_scissor(handle, cmds, from, to, view_tr, draw_w, draw_h)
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
            view_tr,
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
                view_tr,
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

        let mut stencil_dirty_for_overlays = false;
        self.lower_scene_span(
            &decoded,
            &group_ends,
            0,
            decoded.len(),
            PassTarget::Root,
            0,
            full_scissor,
            view_tr,
            s_f,
            draw_w,
            draw_h,
            &mut stencil_dirty_for_overlays,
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
                        acc = union_rect(acc, project_bounds_to_scissor(b, view_tr, draw_w, draw_h));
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
        ssaa_f: f32,
        draw_w: u32,
        draw_h: u32,
        stencil_dirty: &mut bool,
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
                        .and_then(|&b| project_bounds_to_scissor(b, view_tr, draw_w, draw_h))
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
                            cull: cull_for_transform(cull_back, view_tr),
                            nearest_mag,
                            stencil: StencilMode::Disabled,
                            color_write: true,
                            scissor,
                        });
                        if let Some(tint_rgba) = tint {
                            // Hover wash draws over the mesh; when masked, attenuate by mask coverage or clip!
                            // Note: SolidColor ignores maskTex; if masked, only apply inside leaf_sc (or unmasked).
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
                                cull: cull_for_transform(cull_back, view_tr),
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
                            cull: cull_for_transform(cull_back, view_tr),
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
                                cull: cull_for_transform(cull_back, view_tr),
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
                    let mut child_stencil_dirty = false;
                    self.lower_scene_span(
                        cmds,
                        ends,
                        child_from,
                        end,
                        PassTarget::Layer(depth),
                        depth + 1,
                        scissor,
                        view_tr,
                        ssaa_f,
                        draw_w,
                        draw_h,
                        &mut child_stencil_dirty,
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
                SceneCmd::LineBatch {
                    argb,
                    width,
                    segments,
                } => {
                    i += 1;
                    let seg_count = segments.len() / 4;
                    if seg_count == 0 {
                        continue;
                    }
                    let (so, _) = self.frame_scratch.push_floats(segments);
                    self.ops.push(LowOp::DrawLines {
                        seg_offset: so,
                        seg_count,
                        transform: view_tr,
                        width_px: width * ssaa_f,
                        color_premul: argb_to_premul_rgba(argb),
                        once_stencil: false,
                        scissor: active_scissor,
                    });
                }
                SceneCmd::PointBatch {
                    fill_argb,
                    stroke_argb,
                    radius,
                    ring,
                    centers,
                } => {
                    i += 1;
                    let pt_count = centers.len() / 2;
                    if pt_count == 0 {
                        continue;
                    }
                    let (po, _) = self.frame_scratch.push_floats(centers);
                    self.ops.push(LowOp::DrawPoints {
                        pt_offset: po,
                        pt_count,
                        transform: view_tr,
                        radius_px: radius * ssaa_f,
                        ring_px: ring * ssaa_f,
                        fill_premul: argb_to_premul_rgba(fill_argb),
                        stroke_premul: argb_to_premul_rgba(stroke_argb),
                        once_stencil: false,
                        scissor: active_scissor,
                    });
                }
                SceneCmd::PolylineBatch {
                    argb,
                    width,
                    closed,
                    points,
                } => {
                    i += 1;
                    let n = points.len() / 2;
                    if n < 2 {
                        continue;
                    }
                    let seg_count = if closed { n } else { n - 1 };
                    let seg_start = self.frame_scratch.floats.len();
                    self.frame_scratch.floats.reserve(seg_count * 4);
                    for s in 0..seg_count {
                        let j = (s + 1) % n;
                        self.frame_scratch.floats.push(points[s * 2]);
                        self.frame_scratch.floats.push(points[s * 2 + 1]);
                        self.frame_scratch.floats.push(points[j * 2]);
                        self.frame_scratch.floats.push(points[j * 2 + 1]);
                    }
                    let (po, _) = self.frame_scratch.push_floats(points);
                    let col = argb_to_premul_rgba(argb);
                    let w_px = width * ssaa_f;
                    self.ops.push(LowOp::ClearStencil);
                    *stencil_dirty = true;
                    self.ops.push(LowOp::DrawLines {
                        seg_offset: seg_start,
                        seg_count,
                        transform: view_tr,
                        width_px: w_px,
                        color_premul: col,
                        once_stencil: true,
                        scissor: active_scissor,
                    });
                    self.ops.push(LowOp::DrawPoints {
                        pt_offset: po,
                        pt_count: n,
                        transform: view_tr,
                        radius_px: w_px * 0.5,
                        ring_px: 0.0,
                        fill_premul: col,
                        stroke_premul: col,
                        once_stencil: true,
                        scissor: active_scissor,
                    });
                }
                SceneCmd::FillBatch {
                    argb,
                    ref contours,
                } => {
                    i += 1;
                    let mut min_x = f32::INFINITY;
                    let mut min_y = f32::INFINITY;
                    let mut max_x = f32::NEG_INFINITY;
                    let mut max_y = f32::NEG_INFINITY;
                    let fan_pos_start = self.frame_scratch.floats.len();
                    let fan_idx_start = self.frame_scratch.indices.len();
                    let mut base_v = 0u32;
                    for contour in contours {
                        let v_count = contour.len() / 2;
                        if v_count < 3 {
                            continue;
                        }
                        self.frame_scratch.floats.extend_from_slice(contour);
                        for xy in contour.chunks_exact(2) {
                            min_x = min_x.min(xy[0]);
                            max_x = max_x.max(xy[0]);
                            min_y = min_y.min(xy[1]);
                            max_y = max_y.max(xy[1]);
                        }
                        for k in 1..(v_count as u32 - 1) {
                            self.frame_scratch.indices.push(base_v);
                            self.frame_scratch.indices.push(base_v + k);
                            self.frame_scratch.indices.push(base_v + k + 1);
                        }
                        base_v += v_count as u32;
                    }
                    let fan_pos_len = self.frame_scratch.floats.len() - fan_pos_start;
                    let fan_idx_len = self.frame_scratch.indices.len() - fan_idx_start;
                    if fan_idx_len == 0 {
                        continue;
                    }
                    if *stencil_dirty {
                        self.ops.push(LowOp::ClearStencil);
                        *stencil_dirty = false;
                    }
                    self.ops.push(LowOp::DrawTriangles {
                        source: TriSource::Inline {
                            pos_offset: fan_pos_start,
                            pos_len: fan_pos_len,
                            uv_offset: fan_pos_start,
                            uv_len: 0,
                            idx_offset: fan_idx_start,
                            idx_len: fan_idx_len,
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
                        stencil: StencilMode::InvertEvenOdd,
                        color_write: false,
                        scissor: active_scissor,
                    });
                    let cover_quad = [min_x, min_y, max_x, min_y, min_x, max_y, max_x, max_y];
                    let cover_idx = [0u32, 1, 2, 1, 3, 2];
                    let (cpo, cpl) = self.frame_scratch.push_floats(&cover_quad);
                    let (cio, cil) = self.frame_scratch.push_indices(&cover_idx);
                    self.ops.push(LowOp::DrawTriangles {
                        source: TriSource::Inline {
                            pos_offset: cpo,
                            pos_len: cpl,
                            uv_offset: cpo,
                            uv_len: 0,
                            idx_offset: cio,
                            idx_len: cil,
                        },
                        transform: view_tr,
                        texture_id: 0,
                        shader: MeshShaderMode::SolidColor(argb_to_premul_rgba(argb)),
                        blend: HwBlend::SourceOver,
                        multiply: [1.0; 3],
                        screen: [0.0; 3],
                        opacity: 1.0,
                        mask: MaskSampling::None,
                        cull: CullMode::None,
                        nearest_mag: false,
                        stencil: StencilMode::CoverEvenOddAndZero,
                        color_write: true,
                        scissor: active_scissor,
                    });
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
                        *stencil_dirty = true;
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

enum SceneCmd<'a> {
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
    LineBatch {
        argb: u32,
        width: f32,
        segments: &'a [f32],
    },
    PointBatch {
        fill_argb: u32,
        stroke_argb: u32,
        radius: f32,
        ring: f32,
        centers: &'a [f32],
    },
    PolylineBatch {
        argb: u32,
        width: f32,
        closed: bool,
        points: &'a [f32],
    },
    FillBatch {
        argb: u32,
        contours: Vec<&'a [f32]>,
    },
    TextureQuad {
        texture_id: u32,
        flags: u32,
        alpha: f32,
        corners: [f32; 8],
        uvs: [f32; 8],
        clips: &'a [f32],
    },
}

fn decode_scene_commands<'a>(words: &'a [u32]) -> Option<Vec<SceneCmd<'a>>> {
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
            CMD_LINE_BATCH => {
                let argb = next_u32!();
                let width = next_f32!();
                let seg_count = next_u32!() as usize;
                let segments = next_f32_slice!(seg_count.checked_mul(4)?);
                out.push(SceneCmd::LineBatch {
                    argb,
                    width,
                    segments,
                });
            }
            CMD_POINT_BATCH => {
                let fill_argb = next_u32!();
                let stroke_argb = next_u32!();
                let radius = next_f32!();
                let ring = next_f32!();
                let pt_count = next_u32!() as usize;
                let centers = next_f32_slice!(pt_count.checked_mul(2)?);
                out.push(SceneCmd::PointBatch {
                    fill_argb,
                    stroke_argb,
                    radius,
                    ring,
                    centers,
                });
            }
            CMD_POLYLINE_BATCH => {
                let argb = next_u32!();
                let width = next_f32!();
                let closed = next_u32!() != 0;
                let pt_count = next_u32!() as usize;
                let points = next_f32_slice!(pt_count.checked_mul(2)?);
                out.push(SceneCmd::PolylineBatch {
                    argb,
                    width,
                    closed,
                    points,
                });
            }
            CMD_FILL_BATCH => {
                let argb = next_u32!();
                let contour_count = next_u32!() as usize;
                if contour_count > words.len() - cur {
                    return None;
                }
                let mut contours = Vec::with_capacity(contour_count);
                for _ in 0..contour_count {
                    let v_count = next_u32!() as usize;
                    let pts = next_f32_slice!(v_count.checked_mul(2)?);
                    contours.push(pts);
                }
                out.push(SceneCmd::FillBatch { argb, contours });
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

// --- Public FFI opaque wrappers ---

pub(crate) enum EngineVariant {
    Software(GpuEngine<software::SoftwareBackend>),
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    Metal(GpuEngine<metal::MetalBackend>),
    #[cfg(target_os = "windows")]
    D3d12(GpuEngine<d3d12::D3d12Backend>),
    #[cfg(target_os = "windows")]
    D3d11(GpuEngine<d3d11::D3d11Backend>),
    #[cfg(not(target_arch = "wasm32"))]
    OpenGl(GpuEngine<opengl::OpenGlBackend>),
    #[cfg(not(target_arch = "wasm32"))]
    Vulkan(GpuEngine<vulkan::VulkanBackend>),
}

pub(crate) enum TargetVariant {
    Software {
        inner: software::SoftwareTarget,
        scale: u32,
    },
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    Metal {
        inner: metal::MetalTarget,
        scale: u32,
    },
    #[cfg(target_os = "windows")]
    D3d12 {
        inner: d3d12::D3d12Target,
        scale: u32,
    },
    #[cfg(target_os = "windows")]
    D3d11 {
        inner: d3d11::D3d11Target,
        scale: u32,
    },
    #[cfg(not(target_arch = "wasm32"))]
    OpenGl {
        inner: opengl::OpenGlTarget,
        scale: u32,
    },
    #[cfg(not(target_arch = "wasm32"))]
    Vulkan {
        inner: vulkan::VulkanTarget,
        scale: u32,
    },
}

pub struct GpuDevice {
    pub(crate) engine: EngineVariant,
}

pub struct GpuRenderTarget {
    pub(crate) target: TargetVariant,
}

impl GpuDevice {
    pub fn new_software() -> Self {
        Self {
            engine: EngineVariant::Software(GpuEngine::new(software::SoftwareBackend::new())),
        }
    }

    #[cfg(any(target_os = "macos", target_os = "ios"))]
    pub fn new_metal(device: u64, queue: u64) -> Result<Self, String> {
        let backend = metal::MetalBackend::new(device, queue)?;
        Ok(Self {
            engine: EngineVariant::Metal(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(any(target_os = "macos", target_os = "ios")))]
    pub fn new_metal(_device: u64, _queue: u64) -> Result<Self, String> {
        Err("Metal GPU backend is only available on macOS and iOS".to_string())
    }

    #[cfg(target_os = "windows")]
    pub fn new_d3d12(device: u64, queue: u64) -> Result<Self, String> {
        let backend = d3d12::D3d12Backend::new(device, queue)?;
        Ok(Self {
            engine: EngineVariant::D3d12(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(target_os = "windows"))]
    pub fn new_d3d12(_device: u64, _queue: u64) -> Result<Self, String> {
        Err("Direct3D 12 GPU backend is only available on Windows".to_string())
    }

    #[cfg(not(target_arch = "wasm32"))]
    pub fn new_opengl(
        loader: Option<GlGetProcAddress>,
        user: *mut c_void,
        is_gles: bool,
    ) -> Result<Self, String> {
        let backend = opengl::OpenGlBackend::new(loader, user, is_gles)?;
        Ok(Self {
            engine: EngineVariant::OpenGl(GpuEngine::new(backend)),
        })
    }

    #[cfg(target_arch = "wasm32")]
    pub fn new_opengl(
        _loader: Option<GlGetProcAddress>,
        _user: *mut c_void,
        _is_gles: bool,
    ) -> Result<Self, String> {
        Err("OpenGL GPU backend is not available on wasm32".to_string())
    }

    #[cfg(not(target_arch = "wasm32"))]
    pub fn new_opengl_current(is_gles: bool) -> Result<Self, String> {
        let backend = opengl::OpenGlBackend::new_current(is_gles)?;
        Ok(Self {
            engine: EngineVariant::OpenGl(GpuEngine::new(backend)),
        })
    }

    #[cfg(target_arch = "wasm32")]
    pub fn new_opengl_current(_is_gles: bool) -> Result<Self, String> {
        Err("OpenGL GPU backend is not available on wasm32".to_string())
    }

    #[cfg(target_os = "windows")]
    pub fn new_d3d11(device: u64, context: u64) -> Result<Self, String> {
        let backend = d3d11::D3d11Backend::new(device, context)?;
        Ok(Self {
            engine: EngineVariant::D3d11(GpuEngine::new(backend)),
        })
    }

    #[cfg(not(target_os = "windows"))]
    pub fn new_d3d11(_device: u64, _context: u64) -> Result<Self, String> {
        Err("Direct3D 11 GPU backend is only available on Windows".to_string())
    }

    #[cfg(not(target_arch = "wasm32"))]
    pub fn new_vulkan(init: Option<&VulkanInit>) -> Result<Self, String> {
        let backend = vulkan::VulkanBackend::new(init)?;
        Ok(Self {
            engine: EngineVariant::Vulkan(GpuEngine::new(backend)),
        })
    }

    #[cfg(target_arch = "wasm32")]
    pub fn new_vulkan(_init: Option<&VulkanInit>) -> Result<Self, String> {
        Err("Vulkan GPU backend is not available on wasm32".to_string())
    }

    pub fn backend_kind(&self) -> i32 {
        match &self.engine {
            EngineVariant::Software(e) => e.backend.backend_kind(),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => e.backend.backend_kind(),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => e.backend.backend_kind(),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => e.backend.backend_kind(),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => e.backend.backend_kind(),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => e.backend.backend_kind(),
        }
    }

    pub fn adapter_name_cstr(&self) -> &CStr {
        match &self.engine {
            EngineVariant::Software(e) => e.backend.adapter_name_cstr(),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => e.backend.adapter_name_cstr(),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => e.backend.adapter_name_cstr(),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => e.backend.adapter_name_cstr(),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => e.backend.adapter_name_cstr(),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => e.backend.adapter_name_cstr(),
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
        match &mut self.engine {
            EngineVariant::Software(e) => {
                e.upload_texture(pixels, width, height, format, mipmaps, filtering)
            }
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => {
                e.upload_texture(pixels, width, height, format, mipmaps, filtering)
            }
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => {
                e.upload_texture(pixels, width, height, format, mipmaps, filtering)
            }
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => {
                e.upload_texture(pixels, width, height, format, mipmaps, filtering)
            }
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => {
                e.upload_texture(pixels, width, height, format, mipmaps, filtering)
            }
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => {
                e.upload_texture(pixels, width, height, format, mipmaps, filtering)
            }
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
        match &mut self.engine {
            EngineVariant::Software(e) => e.update_texture(tex_id, x, y, w, h, pixels, format),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => e.update_texture(tex_id, x, y, w, h, pixels, format),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => e.update_texture(tex_id, x, y, w, h, pixels, format),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => e.update_texture(tex_id, x, y, w, h, pixels, format),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => e.update_texture(tex_id, x, y, w, h, pixels, format),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => e.update_texture(tex_id, x, y, w, h, pixels, format),
        }
    }

    pub fn set_texture_filtering(&mut self, tex_id: u32, filtering: i32) -> bool {
        match &mut self.engine {
            EngineVariant::Software(e) => e.backend.set_texture_filtering(tex_id, filtering),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => e.backend.set_texture_filtering(tex_id, filtering),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => e.backend.set_texture_filtering(tex_id, filtering),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => e.backend.set_texture_filtering(tex_id, filtering),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => e.backend.set_texture_filtering(tex_id, filtering),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => e.backend.set_texture_filtering(tex_id, filtering),
        }
    }

    pub fn free_texture(&mut self, tex_id: u32) {
        match &mut self.engine {
            EngineVariant::Software(e) => e.backend.free_texture(tex_id),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => e.backend.free_texture(tex_id),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => e.backend.free_texture(tex_id),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => e.backend.free_texture(tex_id),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => e.backend.free_texture(tex_id),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => e.backend.free_texture(tex_id),
        }
    }

    #[cfg(any(feature = "editor-canvas", test))]
    pub fn sync_mesh(
        &mut self,
        mesh_id: u32,
        positions: Option<&[f32]>,
        uvs: Option<&[f32]>,
        indices: Option<&[u32]>,
    ) -> bool {
        match &mut self.engine {
            EngineVariant::Software(e) => e.sync_mesh(mesh_id, positions, uvs, indices),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => e.sync_mesh(mesh_id, positions, uvs, indices),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => e.sync_mesh(mesh_id, positions, uvs, indices),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => e.sync_mesh(mesh_id, positions, uvs, indices),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => e.sync_mesh(mesh_id, positions, uvs, indices),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => e.sync_mesh(mesh_id, positions, uvs, indices),
        }
    }

    #[cfg(any(feature = "editor-canvas", test))]
    pub fn free_mesh(&mut self, mesh_id: u32) {
        match &mut self.engine {
            EngineVariant::Software(e) => e.free_mesh(mesh_id),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => e.free_mesh(mesh_id),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => e.free_mesh(mesh_id),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => e.free_mesh(mesh_id),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => e.free_mesh(mesh_id),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => e.free_mesh(mesh_id),
        }
    }

    pub fn create_target(&mut self) -> Option<GpuRenderTarget> {
        match &mut self.engine {
            EngineVariant::Software(e) => Some(GpuRenderTarget {
                target: TargetVariant::Software {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            EngineVariant::Metal(e) => Some(GpuRenderTarget {
                target: TargetVariant::Metal {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d12(e) => Some(GpuRenderTarget {
                target: TargetVariant::D3d12 {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(target_os = "windows")]
            EngineVariant::D3d11(e) => Some(GpuRenderTarget {
                target: TargetVariant::D3d11 {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::OpenGl(e) => Some(GpuRenderTarget {
                target: TargetVariant::OpenGl {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
            #[cfg(not(target_arch = "wasm32"))]
            EngineVariant::Vulkan(e) => Some(GpuRenderTarget {
                target: TargetVariant::Vulkan {
                    inner: e.backend.create_target()?,
                    scale: 1,
                },
            }),
        }
    }

    pub(crate) fn ensure_target(
        &mut self,
        target: &mut GpuRenderTarget,
        width: u32,
        height: u32,
        samples: u32,
        scale: u32,
    ) -> Option<TargetInfo> {
        match (&mut self.engine, &mut target.target) {
            (EngineVariant::Software(e), TargetVariant::Software { inner, scale: sc }) => {
                let info = e.backend.ensure_target(inner, width, height, samples, scale)?;
                *sc = info.effective_scale;
                Some(info)
            }
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            (EngineVariant::Metal(e), TargetVariant::Metal { inner, scale: sc }) => {
                let info = e.backend.ensure_target(inner, width, height, samples, scale)?;
                *sc = info.effective_scale;
                Some(info)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d12(e), TargetVariant::D3d12 { inner, scale: sc }) => {
                let info = e.backend.ensure_target(inner, width, height, samples, scale)?;
                *sc = info.effective_scale;
                Some(info)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d11(e), TargetVariant::D3d11 { inner, scale: sc }) => {
                let info = e.backend.ensure_target(inner, width, height, samples, scale)?;
                *sc = info.effective_scale;
                Some(info)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::OpenGl(e), TargetVariant::OpenGl { inner, scale: sc }) => {
                let info = e.backend.ensure_target(inner, width, height, samples, scale)?;
                *sc = info.effective_scale;
                Some(info)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::Vulkan(e), TargetVariant::Vulkan { inner, scale: sc }) => {
                let info = e.backend.ensure_target(inner, width, height, samples, scale)?;
                *sc = info.effective_scale;
                Some(info)
            }
            #[allow(unreachable_patterns)]
            _ => None,
        }
    }

    #[cfg(any(feature = "skiko-interop", test))]
    pub fn target_gl_framebuffer(target: &GpuRenderTarget) -> u32 {
        match &target.target {
            #[cfg(not(target_arch = "wasm32"))]
            TargetVariant::OpenGl { inner, .. } => inner.resolve_fbo_id(),
            _ => 0,
        }
    }

    pub fn notify_target_state(&mut self, target: &mut GpuRenderTarget, native_state: u32) {
        match (&mut self.engine, &mut target.target) {
            (EngineVariant::Software(e), TargetVariant::Software { inner, .. }) => {
                e.backend.notify_target_state(inner, native_state);
            }
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            (EngineVariant::Metal(e), TargetVariant::Metal { inner, .. }) => {
                e.backend.notify_target_state(inner, native_state);
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d12(e), TargetVariant::D3d12 { inner, .. }) => {
                e.backend.notify_target_state(inner, native_state);
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d11(e), TargetVariant::D3d11 { inner, .. }) => {
                e.backend.notify_target_state(inner, native_state);
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::OpenGl(e), TargetVariant::OpenGl { inner, .. }) => {
                e.backend.notify_target_state(inner, native_state);
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::Vulkan(e), TargetVariant::Vulkan { inner, .. }) => {
                e.backend.notify_target_state(inner, native_state);
            }
            #[allow(unreachable_patterns)]
            _ => {}
        }
    }

    pub fn read_target_pixels(
        &mut self,
        target: &mut GpuRenderTarget,
        width: u32,
        height: u32,
        out_rgba_premul: &mut [u8],
    ) -> bool {
        match (&mut self.engine, &mut target.target) {
            (EngineVariant::Software(e), TargetVariant::Software { inner, .. }) => {
                e.backend.read_target_pixels(inner, width, height, out_rgba_premul)
            }
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            (EngineVariant::Metal(e), TargetVariant::Metal { inner, .. }) => {
                e.backend.read_target_pixels(inner, width, height, out_rgba_premul)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d12(e), TargetVariant::D3d12 { inner, .. }) => {
                e.backend.read_target_pixels(inner, width, height, out_rgba_premul)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d11(e), TargetVariant::D3d11 { inner, .. }) => {
                e.backend.read_target_pixels(inner, width, height, out_rgba_premul)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::OpenGl(e), TargetVariant::OpenGl { inner, .. }) => {
                e.backend.read_target_pixels(inner, width, height, out_rgba_premul)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::Vulkan(e), TargetVariant::Vulkan { inner, .. }) => {
                e.backend.read_target_pixels(inner, width, height, out_rgba_premul)
            }
            #[allow(unreachable_patterns)]
            _ => false,
        }
    }

    pub fn destroy_target(&mut self, target: GpuRenderTarget) {
        match (&mut self.engine, target.target) {
            (EngineVariant::Software(e), TargetVariant::Software { inner, .. }) => {
                e.backend.destroy_target(inner)
            }
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            (EngineVariant::Metal(e), TargetVariant::Metal { inner, .. }) => {
                e.backend.destroy_target(inner)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d12(e), TargetVariant::D3d12 { inner, .. }) => {
                e.backend.destroy_target(inner)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d11(e), TargetVariant::D3d11 { inner, .. }) => {
                e.backend.destroy_target(inner)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::OpenGl(e), TargetVariant::OpenGl { inner, .. }) => {
                e.backend.destroy_target(inner)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::Vulkan(e), TargetVariant::Vulkan { inner, .. }) => {
                e.backend.destroy_target(inner)
            }
            #[allow(unreachable_patterns)]
            _ => {}
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn draw_rig(
        &mut self,
        target: &mut GpuRenderTarget,
        handle: &Handle,
        page_textures: &[u32],
        width: u32,
        height: u32,
        scale: f32,
        offset_x: f32,
        offset_y: f32,
    ) -> bool {
        match (&mut self.engine, &mut target.target) {
            (EngineVariant::Software(e), TargetVariant::Software { inner, scale: ts }) => {
                e.draw_rig(inner, *ts, handle, page_textures, width, height, scale, offset_x, offset_y)
            }
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            (EngineVariant::Metal(e), TargetVariant::Metal { inner, scale: ts }) => {
                e.draw_rig(inner, *ts, handle, page_textures, width, height, scale, offset_x, offset_y)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d12(e), TargetVariant::D3d12 { inner, scale: ts }) => {
                e.draw_rig(inner, *ts, handle, page_textures, width, height, scale, offset_x, offset_y)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d11(e), TargetVariant::D3d11 { inner, scale: ts }) => {
                e.draw_rig(inner, *ts, handle, page_textures, width, height, scale, offset_x, offset_y)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::OpenGl(e), TargetVariant::OpenGl { inner, scale: ts }) => {
                e.draw_rig(inner, *ts, handle, page_textures, width, height, scale, offset_x, offset_y)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::Vulkan(e), TargetVariant::Vulkan { inner, scale: ts }) => {
                e.draw_rig(inner, *ts, handle, page_textures, width, height, scale, offset_x, offset_y)
            }
            #[allow(unreachable_patterns)]
            _ => false,
        }
    }

    #[cfg(any(feature = "editor-canvas", test))]
    pub fn draw_canvas_scene(
        &mut self,
        target: &mut GpuRenderTarget,
        width: u32,
        height: u32,
        pixel_transform_4: [f32; 4],
        commands_words: &[u32],
    ) -> bool {
        match (&mut self.engine, &mut target.target) {
            (EngineVariant::Software(e), TargetVariant::Software { inner, scale: ts }) => {
                e.draw_canvas_scene(inner, *ts, width, height, pixel_transform_4, commands_words)
            }
            #[cfg(any(target_os = "macos", target_os = "ios"))]
            (EngineVariant::Metal(e), TargetVariant::Metal { inner, scale: ts }) => {
                e.draw_canvas_scene(inner, *ts, width, height, pixel_transform_4, commands_words)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d12(e), TargetVariant::D3d12 { inner, scale: ts }) => {
                e.draw_canvas_scene(inner, *ts, width, height, pixel_transform_4, commands_words)
            }
            #[cfg(target_os = "windows")]
            (EngineVariant::D3d11(e), TargetVariant::D3d11 { inner, scale: ts }) => {
                e.draw_canvas_scene(inner, *ts, width, height, pixel_transform_4, commands_words)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::OpenGl(e), TargetVariant::OpenGl { inner, scale: ts }) => {
                e.draw_canvas_scene(inner, *ts, width, height, pixel_transform_4, commands_words)
            }
            #[cfg(not(target_arch = "wasm32"))]
            (EngineVariant::Vulkan(e), TargetVariant::Vulkan { inner, scale: ts }) => {
                e.draw_canvas_scene(inner, *ts, width, height, pixel_transform_4, commands_words)
            }
            #[allow(unreachable_patterns)]
            _ => false,
        }
    }
}

#[cfg(any(feature = "skiko-interop", test))]
pub fn probe_skiko_metal(
    metal_device_obj: u64,
    out_device: &mut u64,
    out_queue: &mut u64,
) -> bool {
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    {
        metal::probe_skiko_metal(metal_device_obj, out_device, out_queue)
    }
    #[cfg(not(any(target_os = "macos", target_os = "ios")))]
    {
        let _ = (metal_device_obj, out_device, out_queue);
        false
    }
}

#[cfg(any(feature = "skiko-interop", test))]
pub fn probe_skiko_d3d12(
    directx_device_ptr: u64,
    expected_hwnd: u64,
    out_device: &mut u64,
    out_queue: &mut u64,
) -> bool {
    #[cfg(target_os = "windows")]
    {
        d3d12::probe_skiko_d3d12(directx_device_ptr, expected_hwnd, out_device, out_queue)
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = (directx_device_ptr, expected_hwnd, out_device, out_queue);
        false
    }
}

#[cfg(any(feature = "skiko-interop", test))]
pub fn enable_skiko_d3d12_tearing(directx_device_ptr: u64, expected_hwnd: u64) -> bool {
    #[cfg(target_os = "windows")]
    {
        d3d12::enable_skiko_d3d12_tearing(directx_device_ptr, expected_hwnd)
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = (directx_device_ptr, expected_hwnd);
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Draws an isolated group at half opacity around `grouped` and checks that `draw_rig` covers `covered` pixels as
    /// `p2l_render` does. Mesh 1 is a surface slice showing all of a hidden 40x40 host; mesh 2 is a plain 20x20 mesh
    /// apart from it.
    fn check_group_with_a_slice(grouped: &[usize], covered: usize) {
        use crate::rig::*;
        const SIDE: u32 = 100;
        let quad = |id: &str, x: f32, y: f32, size: f32| {
            let mut m = crate::tests::mesh(id, None, vec![]);
            m.page = 0;
            m.geometry = Some(Geometry {
                positions: vec![x, y, x + size, y, x, y + size, x + size, y + size],
                uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
                indices: vec![0, 2, 1, 1, 2, 3],
            });
            m
        };
        let mut host = quad("host", 10.0, 10.0, 40.0);
        host.opacity = 0.0;
        let mut slice = quad("slice", 0.0, 0.0, 0.0);
        slice.geometry.as_mut().unwrap().positions.clear();
        slice.slice_of = Some(0);
        let mut rig = crate::tests::rig(vec![], vec![], vec![host, slice, quad("plain", 70.0, 70.0, 20.0)]);
        rig.canvas.width = SIDE as f32;
        rig.canvas.height = SIDE as f32;
        rig.textures = vec![Texture { width: 4, height: 4, kind: TextureKind::External, data: vec![], uri: "page.png".into() }];
        let composite = Composite {
            blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
            opacity: 0.5, multiply: [1.0; 3], screen: [0.0; 3],
        };
        rig.parts = vec![Part {
            id: "Group".into(), name: "Group".into(), visible: true, sketch: false, group_mode: 2, draw_order: 500,
            children: grouped.iter().map(|&m| Child::Mesh(m)).collect(), channels: vec![], composite: composite.clone(), shapes: vec![],
        }];
        rig.render.children = vec![RenderNode::Group(RenderGroup {
            part: Some(0), draw_order: 500, channels: vec![], composite: Some(composite),
            children: grouped.iter().map(|&m| RenderNode::Mesh(m)).collect(),
        })];
        let mut handle = Handle::new(std::sync::Arc::new(crate::ffi::Model::new(rig)));
        let page = [220u8, 80, 50, 255].repeat(16);
        assert!(unsafe { crate::ffi::p2l_render_texture(&mut handle, 0, page.as_ptr(), 4, 4) });

        let count = |pixels: &[u8]| pixels.chunks_exact(4).filter(|p| p[3] != 0).count();
        let mut want = vec![0u8; (SIDE * SIDE * 4) as usize];
        assert!(unsafe { crate::ffi::p2l_render(&mut handle, want.as_mut_ptr(), SIDE, SIDE, std::ptr::null(), 0) });
        assert_eq!(count(&want), covered, "p2l_render");

        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        let mut target = gpu.backend.create_target().unwrap();
        gpu.backend.ensure_target(&mut target, SIDE, SIDE, 0, 1).unwrap();
        assert!(gpu.draw_rig(&mut target, 1, &handle, &[], SIDE, SIDE, 1.0, 0.0, 0.0));
        let mut got = vec![0u8; want.len()];
        assert!(gpu.backend.read_target_pixels(&mut target, SIDE, SIDE, &mut got));
        gpu.backend.destroy_target(target);
        assert_eq!(count(&got), covered, "draw_rig");
        let max_diff = want.iter().zip(&got).map(|(&a, &b)| a.abs_diff(b)).max().unwrap();
        assert!(max_diff <= 1, "draw_rig diverged from p2l_render by {max_diff}");
    }

    #[test]
    fn an_isolated_group_of_only_a_surface_slice_draws() {
        check_group_with_a_slice(&[1], 40 * 40);
    }

    #[test]
    fn a_surface_slice_is_not_cut_to_the_plain_meshes_of_its_isolated_group() {
        check_group_with_a_slice(&[1, 2], 40 * 40 + 20 * 20);
    }

    fn push_f32(out: &mut Vec<u32>, v: f32) {
        out.push(v.to_bits());
    }

    #[test]
    fn canvas_scene_stream_renders_groups_masks_blends_paint_and_overlays() {
        let mut dev = GpuDevice::new_software();
        assert_eq!(dev.backend_kind(), BACKEND_SOFTWARE);

        // 4x4 red straight RGBA texture and 4x4 half-alpha mask texture.
        let red_rgba = [255u8, 0, 0, 255].repeat(16);
        let blue_rgba = [0u8, 0, 255, 255].repeat(16);
        let mask_rgba = [255u8, 255, 255, 128].repeat(16);

        let tex_red = dev
            .upload_texture(
                Some(&red_rgba),
                4,
                4,
                PIXEL_RGBA8_STRAIGHT,
                true,
                FILTER_TRILINEAR,
            )
            .unwrap();
        let tex_blue = dev
            .upload_texture(
                Some(&blue_rgba),
                4,
                4,
                PIXEL_RGBA8_STRAIGHT,
                true,
                FILTER_TRILINEAR,
            )
            .unwrap();
        let tex_mask = dev
            .upload_texture(
                Some(&mask_rgba),
                4,
                4,
                PIXEL_RGBA8_STRAIGHT,
                false,
                FILTER_BILINEAR,
            )
            .unwrap();

        // Sync full-canvas quad mesh (world 0..32, y down via sy = 1.0 here).
        let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        assert!(dev.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

        let mut target = dev.create_target().unwrap();
        let info = dev.ensure_target(&mut target, 32, 32, 0, 1).unwrap();
        assert!(info.capacity_width >= 64);

        // Build command stream:
        // 1. Blue backdrop leaf (Normal/Over, opacity 1.0)
        // 2. Isolated Group with Screen blend (10) & Over (0), masked by tex_mask (alpha=128/255), containing Red leaf
        let mut cmds = Vec::new();
        cmds.extend_from_slice(&[CMD_DRAW_LEAF, 1, tex_blue, 0, 0, 0]);
        push_f32(&mut cmds, 1.0); // opacity
        for &v in &[1.0, 1.0, 1.0, 0.0, 0.0, 0.0] {
            push_f32(&mut cmds, v);
        }
        cmds.push(0); // 0 masks

        cmds.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, 0]); // Screen (10), Over (0)
        push_f32(&mut cmds, 1.0);
        for &v in &[1.0, 1.0, 1.0, 0.0, 0.0, 0.0] {
            push_f32(&mut cmds, v);
        }
        cmds.extend_from_slice(&[1, 1, tex_mask]); // 1 group mask (mesh 1, tex_mask)

        cmds.extend_from_slice(&[CMD_DRAW_LEAF, 1, tex_red, 0, 0, 0]);
        push_f32(&mut cmds, 1.0);
        for &v in &[1.0, 1.0, 1.0, 0.0, 0.0, 0.0] {
            push_f32(&mut cmds, v);
        }
        cmds.push(0);

        cmds.push(CMD_END_GROUP);

        assert!(dev.draw_canvas_scene(&mut target, 32, 32, [1.0, 0.0, 1.0, 0.0], &cmds));

        let mut pixels = vec![0u8; 32 * 32 * 4];
        assert!(dev.read_target_pixels(&mut target, 32, 32, &mut pixels));
        // Screen(blue=(0,0,1), red=(1,0,0)@alpha~0.502) => R ~ 128, G = 0, B = 255, A = 255!
        let center = (16 * 32 + 16) * 4;
        assert!((pixels[center] as i32 - 128).abs() <= 2, "got {:?}", &pixels[center..center + 4]);
        assert_eq!(pixels[center + 1], 0);
        assert_eq!(pixels[center + 2], 255);
        assert_eq!(pixels[center + 3], 255);

        // Test incremental sub-rect texture update + even-odd FillBatch + PolylineBatch + PointBatch + TextureQuad clip!
        let green_patch = [0u8, 255, 0, 255].repeat(4); // 2x2
        let paint_tex = dev
            .upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
            .unwrap();
        assert!(dev.update_texture(paint_tex, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));

        let mut overlay_cmds = Vec::new();
        // FillBatch with outer square 4..28 and inner hole 10..22 (even-odd cancels the hole!)
        overlay_cmds.extend_from_slice(&[CMD_FILL_BATCH, 0xFF_FF_00_00, 2]);
        overlay_cmds.push(4);
        for &v in &[4.0f32, 4.0, 28.0, 4.0, 28.0, 28.0, 4.0, 28.0] {
            push_f32(&mut overlay_cmds, v);
        }
        overlay_cmds.push(4);
        for &v in &[10.0f32, 10.0, 22.0, 10.0, 22.0, 22.0, 10.0, 22.0] {
            push_f32(&mut overlay_cmds, v);
        }
        // Clipped TextureQuad inside hole (12..20 x 12..20)
        overlay_cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, paint_tex, QUAD_FLAG_NEAREST_MAG]);
        push_f32(&mut overlay_cmds, 1.0);
        for &v in &[0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0] {
            push_f32(&mut overlay_cmds, v);
        }
        for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] {
            push_f32(&mut overlay_cmds, v);
        }
        overlay_cmds.push(1); // 1 clip rect
        for &v in &[12.0f32, 12.0, 15.0, 15.0] {
            push_f32(&mut overlay_cmds, v);
        }

        assert!(dev.draw_canvas_scene(&mut target, 32, 32, [1.0, 0.0, 1.0, 0.0], &overlay_cmds));
        assert!(dev.read_target_pixels(&mut target, 32, 32, &mut pixels));

        // Pixel (6, 6) is inside FillBatch ring => opaque red
        let ring_px = (6 * 32 + 6) * 4;
        assert_eq!(&pixels[ring_px..ring_px + 4], &[255, 0, 0, 255]);
        // Pixel (19, 19) is inside even-odd hole and outside clip rect (12..15) => transparent!
        let hole_px = (19 * 32 + 19) * 4;
        assert_eq!(&pixels[hole_px..hole_px + 4], &[0, 0, 0, 0]);
        // Pixel (13, 13) is inside clip rect (12..15) and top-left half of `paint_tex` => green!
        let clip_px = (13 * 32 + 13) * 4;
        assert_eq!(&pixels[clip_px..clip_px + 4], &[0, 255, 0, 255]);

        dev.destroy_target(target);
    }

    const MASKED_FRAME: u32 = 100;
    /// Reaches past the top-left corner, so its scissor starts at (0, 0) but covers only a small part of the frame.
    const CORNER: [f32; 4] = [-5.0, -5.0, 15.0, 15.0];
    const CENTER: [f32; 4] = [50.0, 50.0, 90.0, 90.0];

    /// An opaque rig whose `areas` (x0, y0, x1, y1), drawn in order, are all clipped by one hidden mesh as large as the
    /// canvas. The mask is on the meshes themselves, or with `grouped` on an isolated group around each.
    fn masked_rig(areas: &[[f32; 4]], grouped: bool) -> Handle {
        use crate::rig::*;
        let side = MASKED_FRAME as f32;
        let quad = |id: &str, [x0, y0, x1, y1]: [f32; 4]| {
            let mut m = crate::tests::mesh(id, None, vec![]);
            m.page = 0;
            m.geometry = Some(Geometry {
                uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
                indices: vec![0, 2, 1, 1, 2, 3],
                positions: vec![x0, y0, x1, y0, x0, y1, x1, y1],
            });
            m
        };
        let mut meshes = vec![quad("mask", [0.0, 0.0, side, side])];
        meshes[0].opacity = 0.0;
        for (i, &area) in areas.iter().enumerate() {
            let mut m = quad(&format!("part{i}"), area);
            if !grouped {
                m.masked_by = vec![0];
            }
            meshes.push(m);
        }
        let mut r = crate::tests::rig(vec![], vec![], meshes);
        r.canvas.width = side;
        r.canvas.height = side;
        r.textures = vec![Texture { kind: TextureKind::External, width: 4, height: 4, uri: "page.png".into(), data: vec![] }];
        for i in 0..areas.len() {
            let mesh = i + 1;
            if !grouped {
                r.render.children.push(RenderNode::Mesh(mesh));
                continue;
            }
            let composite = Composite {
                blend: 0, alpha_blend: 0, masked_by: vec![0], masked_by_parts: vec![], invert_mask: false,
                opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3],
            };
            r.parts.push(Part {
                id: format!("G{i}"), name: format!("G{i}"), visible: true, sketch: false, group_mode: 2, draw_order: 500,
                children: vec![Child::Mesh(mesh)], channels: vec![], composite: composite.clone(), shapes: vec![],
            });
            r.render.children.push(RenderNode::Group(RenderGroup {
                part: Some(i), draw_order: 500, channels: vec![], composite: Some(composite), children: vec![RenderNode::Mesh(mesh)],
            }));
        }
        let mut handle = Handle::new(std::sync::Arc::new(crate::ffi::Model::new(r)));
        let page = [220u8, 80, 50, 255].repeat(16);
        assert!(unsafe { crate::ffi::p2l_render_texture(&mut handle, 0, page.as_ptr(), 4, 4) });
        handle
    }

    /// Draws the rig moved by `offset` pixels on both axes, checks the frame against `p2l_render` and against the
    /// expected number of opaque pixels, and returns how many mask passes the frame took.
    fn check_masked_rig<B: GpuBackend>(gpu: &mut GpuEngine<B>, handle: &mut Handle, offset: f32, opaque: usize) -> usize {
        let side = MASKED_FRAME;
        let count = |pixels: &[u8]| pixels.chunks_exact(4).filter(|p| p[3] == 255).count();
        let mut want = vec![0u8; (side * side * 4) as usize];
        let transform = [1.0f32, 0.0, 0.0, 1.0, offset, offset];
        assert!(unsafe { crate::ffi::p2l_render(handle, want.as_mut_ptr(), side, side, transform.as_ptr(), 0) });
        assert_eq!(count(&want), opaque, "p2l_render at offset {offset}");

        let mut target = gpu.backend.create_target().unwrap();
        gpu.backend.ensure_target(&mut target, side, side, 0, 1).unwrap();
        assert!(gpu.draw_rig(&mut target, 1, handle, &[], side, side, 1.0, offset, offset));
        let mut got = vec![0u8; want.len()];
        assert!(gpu.backend.read_target_pixels(&mut target, side, side, &mut got));
        gpu.backend.destroy_target(target);
        assert_eq!(count(&got), opaque, "draw_rig at offset {offset}");
        let max_diff = want.iter().zip(&got).map(|(&a, &b)| a.abs_diff(b)).max().unwrap();
        assert!(max_diff <= 1, "draw_rig diverged from p2l_render by {max_diff} at offset {offset}");

        gpu.ops.iter().filter(|op| matches!(op, LowOp::BeginPass { pass: PassTarget::Mask, .. })).count()
    }

    fn check_masks_after_a_part_in_the_corner<B: GpuBackend>(backend: B, grouped: bool) {
        let mut gpu = GpuEngine::new(backend);
        let mut handle = masked_rig(&[CORNER, CENTER], grouped);
        // The mask cuts the corner part to 15x15, wherever the view puts it; the other part is 40x40.
        for offset in [0.0, 6.0] {
            check_masked_rig(&mut gpu, &mut handle, offset, 15 * 15 + 40 * 40);
        }
    }

    #[test]
    fn a_part_in_the_top_left_corner_leaves_the_mask_of_later_parts_whole() {
        check_masks_after_a_part_in_the_corner(software::SoftwareBackend::new(), false);
    }

    #[test]
    fn a_group_in_the_top_left_corner_leaves_the_mask_of_later_groups_whole() {
        check_masks_after_a_part_in_the_corner(software::SoftwareBackend::new(), true);
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn d3d11_a_part_in_the_top_left_corner_leaves_the_mask_of_later_parts_whole() {
        check_masks_after_a_part_in_the_corner(d3d11::D3d11Backend::new(0, 0).unwrap(), false);
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn d3d11_a_group_in_the_top_left_corner_leaves_the_mask_of_later_groups_whole() {
        check_masks_after_a_part_in_the_corner(d3d11::D3d11Backend::new(0, 0).unwrap(), true);
    }

    fn check_mask_reuse<B: GpuBackend>(backend: B) {
        let mut gpu = GpuEngine::new(backend);
        let inside = [60.0, 60.0, 80.0, 80.0];
        let overlapping = [70.0, 70.0, 95.0, 95.0];
        let frame = [0.0, 0.0, 100.0, 100.0];
        for grouped in [false, true] {
            for (areas, opaque, passes) in [
                ([frame, CENTER], 100 * 100, 1),
                ([CENTER, inside], 40 * 40, 1),
                ([inside, CENTER], 40 * 40, 2),
                ([CENTER, overlapping], 40 * 40 + 25 * 25 - 20 * 20, 2),
            ] {
                let mut handle = masked_rig(&areas, grouped);
                let got = check_masked_rig(&mut gpu, &mut handle, 0.0, opaque);
                assert_eq!(got, passes, "{areas:?}, grouped: {grouped}");
            }
        }
    }

    #[test]
    fn a_mask_pass_is_reused_only_inside_the_area_it_covered() {
        check_mask_reuse(software::SoftwareBackend::new());
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn d3d11_a_mask_pass_is_reused_only_inside_the_area_it_covered() {
        check_mask_reuse(d3d11::D3d11Backend::new(0, 0).unwrap());
    }

    #[test]
    fn a_mask_is_drawn_again_in_the_next_frame() {
        let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
        let handle = masked_rig(&[[-50.0, -50.0, 150.0, 150.0]], false);
        // The caller's page texture keeps its id, so both frames ask for the same masks and only the view moves.
        let page = [220u8, 80, 50, 255].repeat(16);
        let page = gpu.upload_texture(Some(&page), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR).unwrap();
        let side = MASKED_FRAME;
        let mut target = gpu.backend.create_target().unwrap();
        gpu.backend.ensure_target(&mut target, side, side, 0, 1).unwrap();
        for (offset, opaque) in [(0.0, 100 * 100), (30.0, 70 * 70)] {
            assert!(gpu.draw_rig(&mut target, 1, &handle, &[page], side, side, 1.0, offset, offset));
            let mut pixels = vec![0u8; (side * side * 4) as usize];
            assert!(gpu.backend.read_target_pixels(&mut target, side, side, &mut pixels));
            let got = pixels.chunks_exact(4).filter(|p| p[3] == 255).count();
            assert_eq!(got, opaque, "offset {offset}");
        }
    }

    #[test]
    fn cubism_add_over_transparent_preserves_premul_glow_across_cpu_and_gpu() {
        use crate::rig::*;
        let mut m = crate::tests::mesh("glow", None, vec![]);
        m.page = 0;
        m.blend = 1; // Cubism additive
        m.geometry = Some(Geometry {
            uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
            indices: vec![0, 2, 1, 1, 2, 3],
            positions: vec![0.0, 0.0, 16.0, 0.0, 0.0, 16.0, 16.0, 16.0],
        });
        let mut r = crate::tests::rig(vec![], vec![], vec![m]);
        r.canvas.width = 16.0;
        r.canvas.height = 16.0;
        r.textures = vec![Texture {
            kind: TextureKind::External,
            width: 4,
            height: 4,
            uri: "glow.png".into(),
            data: vec![],
        }];
        r.render.children.push(RenderNode::Mesh(0));
        let mut h = Handle::new(std::sync::Arc::new(crate::ffi::Model::new(r)));
        let glow_rgba = [220u8, 120, 60, 255].repeat(16);
        let mut cpu_premul = vec![0u8; 16 * 16 * 4];
        unsafe {
            crate::ffi::p2l_evaluate(&mut h);
            assert!(crate::ffi::p2l_render_texture(&mut h, 0, glow_rgba.as_ptr(), 4, 4));
            let tr = [1.0f32, 0.0, 0.0, 1.0, 0.0, 0.0];
            assert!(crate::ffi::p2l_render(&mut h, cpu_premul.as_mut_ptr(), 16, 16, tr.as_ptr(), 0));
        }
        let center = (8 * 16 + 8) * 4;
        assert_eq!(&cpu_premul[center..center + 4], &[220, 120, 60, 0]);

        for scale in [1u32, 2u32] {
            let mut gpu = GpuEngine::new(software::SoftwareBackend::new());
            let tid = gpu
                .upload_texture(Some(&glow_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
                .unwrap();
            let mut target = gpu.backend.create_target().unwrap();
            gpu.backend.ensure_target(&mut target, 16, 16, 0, scale).unwrap();
            assert!(gpu.draw_rig(&mut target, scale, &h, &[tid], 16, 16, 1.0, 0.0, 0.0));
            let mut sw_px = vec![0u8; 16 * 16 * 4];
            assert!(gpu.backend.read_target_pixels(&mut target, 16, 16, &mut sw_px));
            assert_eq!(&sw_px[center..center + 4], &[220, 120, 60, 0], "sw_gpu scale={scale}");
            gpu.backend.destroy_target(target);
        }

        #[cfg(target_os = "windows")]
        {
            let mut gpu = GpuEngine::new(d3d11::D3d11Backend::new(0, 0).unwrap());
            let tid = gpu
                .upload_texture(Some(&glow_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
                .unwrap();
            let mut target = gpu.backend.create_target().unwrap();
            gpu.backend.ensure_target(&mut target, 16, 16, 0, 1).unwrap();
            assert!(gpu.draw_rig(&mut target, 1, &h, &[tid], 16, 16, 1.0, 0.0, 0.0));
            let mut hw_px = vec![0u8; 16 * 16 * 4];
            assert!(gpu.backend.read_target_pixels(&mut target, 16, 16, &mut hw_px));
            assert_eq!(&hw_px[center..center + 4], &[220, 120, 60, 0], "d3d11 additive glow");
            gpu.backend.destroy_target(target);
        }
    }
}
