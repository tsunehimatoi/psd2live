//! Binary editor vector overlay command decoding and lowering.
//!
//! Word layout matches `runtime/src/gpu/mod.rs` (`CMD_LINE_BATCH = 4`, `CMD_POINT_BATCH = 5`,
//! `CMD_POLYLINE_BATCH = 6`, `CMD_FILL_BATCH = 7`) identically.

pub const CMD_LINE_BATCH: u32 = 4;
pub const CMD_POINT_BATCH: u32 = 5;
pub const CMD_POLYLINE_BATCH: u32 = 6;
pub const CMD_FILL_BATCH: u32 = 7;

#[derive(Default)]
pub struct OverlayScratch {
    pub floats: Vec<f32>,
    pub indices: Vec<u32>,
}

impl OverlayScratch {
    pub fn clear(&mut self) {
        self.floats.clear();
        self.indices.clear();
    }

    pub fn push_floats(&mut self, slice: &[f32]) -> (usize, usize) {
        let start = self.floats.len();
        self.floats.extend_from_slice(slice);
        (start, slice.len())
    }

    pub fn push_indices(&mut self, slice: &[u32]) -> (usize, usize) {
        let start = self.indices.len();
        self.indices.extend_from_slice(slice);
        (start, slice.len())
    }
}

#[derive(Clone, Copy, Debug)]
pub enum OverlayOp {
    ClearStencil,
    DrawLines {
        seg_offset: usize,
        seg_count: usize,
        width_px: f32,
        color_premul: [f32; 4],
        once_stencil: bool,
    },
    DrawPoints {
        pt_offset: usize,
        pt_count: usize,
        radius_px: f32,
        ring_px: f32,
        fill_premul: [f32; 4],
        stroke_premul: [f32; 4],
        once_stencil: bool,
    },
    FillInvertEvenOdd {
        pos_offset: usize,
        pos_len: usize,
        idx_offset: usize,
        idx_len: usize,
    },
    FillCoverEvenOdd {
        pos_offset: usize,
        pos_len: usize,
        idx_offset: usize,
        idx_len: usize,
        color_premul: [f32; 4],
    },
}

#[inline]
pub fn argb_to_premul_rgba(argb: u32) -> [f32; 4] {
    let a = ((argb >> 24) & 0xff) as f32 / 255.0;
    let r = ((argb >> 16) & 0xff) as f32 / 255.0;
    let g = ((argb >> 8) & 0xff) as f32 / 255.0;
    let b = (argb & 0xff) as f32 / 255.0;
    [r * a, g * a, b * a, a]
}

/// Decodes a 32-bit word-aligned overlay command stream and lowers it into `scratch` + `ops`.
/// Returns `false` if the stream contains an unknown opcode or truncated payload.
pub fn lower_overlay_commands(
    words: &[u32],
    scratch: &mut OverlayScratch,
    ops: &mut Vec<OverlayOp>,
) -> bool {
    scratch.clear();
    ops.clear();
    if words.is_empty() {
        return true;
    }

    let mut cur = 0usize;
    let mut stencil_dirty = false;

    macro_rules! next_u32 {
        () => {{
            let Some(&v) = words.get(cur) else { return false };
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
            let Some(end) = cur.checked_add(n) else { return false };
            let Some(slice_u32) = words.get(cur..end) else { return false };
            cur = end;
            unsafe { std::slice::from_raw_parts(slice_u32.as_ptr() as *const f32, n) }
        }};
    }

    while cur < words.len() {
        let op = next_u32!();
        match op {
            CMD_LINE_BATCH => {
                let argb = next_u32!();
                let width = next_f32!();
                let seg_count = next_u32!() as usize;
                let Some(float_count) = seg_count.checked_mul(4) else { return false };
                let segments = next_f32_slice!(float_count);
                if seg_count == 0 {
                    continue;
                }
                let (so, _) = scratch.push_floats(segments);
                ops.push(OverlayOp::DrawLines {
                    seg_offset: so,
                    seg_count,
                    width_px: width,
                    color_premul: argb_to_premul_rgba(argb),
                    once_stencil: false,
                });
            }
            CMD_POINT_BATCH => {
                let fill_argb = next_u32!();
                let stroke_argb = next_u32!();
                let radius = next_f32!();
                let ring = next_f32!();
                let pt_count = next_u32!() as usize;
                let Some(float_count) = pt_count.checked_mul(2) else { return false };
                let centers = next_f32_slice!(float_count);
                if pt_count == 0 {
                    continue;
                }
                let (po, _) = scratch.push_floats(centers);
                ops.push(OverlayOp::DrawPoints {
                    pt_offset: po,
                    pt_count,
                    radius_px: radius,
                    ring_px: ring,
                    fill_premul: argb_to_premul_rgba(fill_argb),
                    stroke_premul: argb_to_premul_rgba(stroke_argb),
                    once_stencil: false,
                });
            }
            CMD_POLYLINE_BATCH => {
                let argb = next_u32!();
                let width = next_f32!();
                let closed = next_u32!() != 0;
                let pt_count = next_u32!() as usize;
                let Some(float_count) = pt_count.checked_mul(2) else { return false };
                let points = next_f32_slice!(float_count);
                if pt_count < 2 {
                    continue;
                }
                let seg_count = if closed { pt_count } else { pt_count - 1 };
                let seg_start = scratch.floats.len();
                scratch.floats.reserve(seg_count * 4);
                for s in 0..seg_count {
                    let j = (s + 1) % pt_count;
                    scratch.floats.push(points[s * 2]);
                    scratch.floats.push(points[s * 2 + 1]);
                    scratch.floats.push(points[j * 2]);
                    scratch.floats.push(points[j * 2 + 1]);
                }
                let (po, _) = scratch.push_floats(points);
                let col = argb_to_premul_rgba(argb);
                if stencil_dirty {
                    ops.push(OverlayOp::ClearStencil);
                }
                stencil_dirty = true;
                ops.push(OverlayOp::DrawLines {
                    seg_offset: seg_start,
                    seg_count,
                    width_px: width,
                    color_premul: col,
                    once_stencil: true,
                });
                ops.push(OverlayOp::DrawPoints {
                    pt_offset: po,
                    pt_count,
                    radius_px: width * 0.5,
                    ring_px: 0.0,
                    fill_premul: col,
                    stroke_premul: col,
                    once_stencil: true,
                });
            }
            CMD_FILL_BATCH => {
                let argb = next_u32!();
                let contour_count = next_u32!() as usize;
                if contour_count > words.len() - cur {
                    return false;
                }
                let mut min_x = f32::INFINITY;
                let mut min_y = f32::INFINITY;
                let mut max_x = f32::NEG_INFINITY;
                let mut max_y = f32::NEG_INFINITY;
                let fan_pos_start = scratch.floats.len();
                let fan_idx_start = scratch.indices.len();
                let mut base_v = 0u32;
                for _ in 0..contour_count {
                    let v_count = next_u32!() as usize;
                    let Some(float_count) = v_count.checked_mul(2) else { return false };
                    let contour = next_f32_slice!(float_count);
                    if v_count < 3 {
                        continue;
                    }
                    let Ok(v_count_u32) = u32::try_from(v_count) else { return false };
                    let Some(next_base) = base_v.checked_add(v_count_u32) else { return false };
                    scratch.floats.extend_from_slice(contour);
                    for xy in contour.chunks_exact(2) {
                        min_x = min_x.min(xy[0]);
                        max_x = max_x.max(xy[0]);
                        min_y = min_y.min(xy[1]);
                        max_y = max_y.max(xy[1]);
                    }
                    for k in 1..(v_count_u32 - 1) {
                        scratch.indices.push(base_v);
                        scratch.indices.push(base_v + k);
                        scratch.indices.push(base_v + k + 1);
                    }
                    base_v = next_base;
                }
                let fan_pos_len = scratch.floats.len() - fan_pos_start;
                let fan_idx_len = scratch.indices.len() - fan_idx_start;
                if fan_idx_len == 0
                    || !min_x.is_finite()
                    || !min_y.is_finite()
                    || !max_x.is_finite()
                    || !max_y.is_finite()
                {
                    continue;
                }
                if stencil_dirty {
                    ops.push(OverlayOp::ClearStencil);
                    stencil_dirty = false;
                }
                ops.push(OverlayOp::FillInvertEvenOdd {
                    pos_offset: fan_pos_start,
                    pos_len: fan_pos_len,
                    idx_offset: fan_idx_start,
                    idx_len: fan_idx_len,
                });
                let cover_quad = [min_x, min_y, max_x, min_y, min_x, max_y, max_x, max_y];
                let cover_idx = [0u32, 1, 2, 1, 3, 2];
                let (cpo, cpl) = scratch.push_floats(&cover_quad);
                let (cio, cil) = scratch.push_indices(&cover_idx);
                ops.push(OverlayOp::FillCoverEvenOdd {
                    pos_offset: cpo,
                    pos_len: cpl,
                    idx_offset: cio,
                    idx_len: cil,
                    color_premul: argb_to_premul_rgba(argb),
                });
            }
            _ => return false,
        }
    }
    true
}
