//! Headless in-place software editor vector overlay rasterizer.
//!
//! Draws `CMD_LINE_BATCH`, `CMD_POINT_BATCH`, `CMD_POLYLINE_BATCH`, and `CMD_FILL_BATCH`
//! directly onto an existing top-down premultiplied RGBA8 buffer (LoadOp = Load), matching
//! `runtime/src/gpu/software.rs` pixel-for-pixel.

use crate::overlay::{lower_overlay_commands, OverlayOp, OverlayScratch};

#[inline(always)]
fn inside_top_left(w: f32, dy: f32, dx: f32) -> bool {
    w > 0.0 || (w == 0.0 && (dy < 0.0 || (dy == 0.0 && dx < 0.0)))
}

#[inline(always)]
fn blend_source_over(dst: &mut [f32], src: [f32; 4]) {
    let [sr, sg, sb, sa] = src;
    let inv = 1.0 - sa;
    dst[0] = (sr + dst[0] * inv).clamp(0.0, 1.0);
    dst[1] = (sg + dst[1] * inv).clamp(0.0, 1.0);
    dst[2] = (sb + dst[2] * inv).clamp(0.0, 1.0);
    dst[3] = (sa + dst[3] * inv).clamp(0.0, 1.0);
}

/// Draws overlay commands in-place onto `rgba_premul` (`width * height * 4` bytes, top-down,
/// premultiplied RGBA8), preserving existing pixels.
pub fn draw_overlay_software(
    rgba_premul: &mut [u8],
    width: u32,
    height: u32,
    transform: [f32; 4],
    commands: &[u32],
) -> bool {
    if width == 0 || height == 0 {
        return false;
    }
    let Some(pixel_count) = (width as usize).checked_mul(height as usize) else {
        return false;
    };
    let Some(byte_len) = pixel_count.checked_mul(4) else {
        return false;
    };
    if rgba_premul.len() < byte_len {
        return false;
    }
    if commands.is_empty() {
        return true;
    }

    let mut scratch = OverlayScratch::default();
    let mut ops = Vec::new();
    if !lower_overlay_commands(commands, &mut scratch, &mut ops) {
        return false;
    }
    if ops.is_empty() {
        return true;
    }

    let inv_255 = 1.0f32 / 255.0f32;
    let mut color = vec![0.0f32; byte_len];
    for (src, dst) in rgba_premul[..byte_len]
        .chunks_exact(4)
        .zip(color.chunks_exact_mut(4))
    {
        dst[0] = src[0] as f32 * inv_255;
        dst[1] = src[1] as f32 * inv_255;
        dst[2] = src[2] as f32 * inv_255;
        dst[3] = src[3] as f32 * inv_255;
    }
    let mut stencil = vec![0u8; pixel_count];

    let w_i64 = width as i64;
    let h_i64 = height as i64;
    let stride = width as usize;
    let [sx, tx, sy, ty] = transform;

    for op in &ops {
        match *op {
            OverlayOp::ClearStencil => {
                stencil.fill(0);
            }
            OverlayOp::DrawLines {
                seg_offset,
                seg_count,
                width_px,
                color_premul,
                once_stencil,
            } => {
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

                    let x0 = ((pa_x.min(pb_x) - reach - 1.0).floor() as i64).max(0);
                    let x1 = ((pa_x.max(pb_x) + reach + 1.0).ceil() as i64).min(w_i64 - 1);
                    let y0 = ((pa_y.min(pb_y) - reach - 1.0).floor() as i64).max(0);
                    let y1 = ((pa_y.max(pb_y) + reach + 1.0).ceil() as i64).min(h_i64 - 1);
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
                                if stencil[p_idx] != 0 {
                                    continue;
                                }
                                stencil[p_idx] = 1;
                            }
                            let frag = [
                                color_premul[0] * cov,
                                color_premul[1] * cov,
                                color_premul[2] * cov,
                                color_premul[3] * cov,
                            ];
                            blend_source_over(&mut color[p_idx * 4..p_idx * 4 + 4], frag);
                        }
                    }
                }
            }
            OverlayOp::DrawPoints {
                pt_offset,
                pt_count,
                radius_px,
                ring_px,
                fill_premul,
                stroke_premul,
                once_stencil,
            } => {
                let extent = radius_px + 1.0;
                let max_r = radius_px + 0.5;
                let max_r2 = max_r * max_r;
                let pts = &scratch.floats[pt_offset..pt_offset + pt_count * 2];
                for pt in pts.chunks_exact(2) {
                    let pc_x = sx * pt[0] + tx;
                    let pc_y = sy * pt[1] + ty;
                    let x0 = ((pc_x - extent).floor() as i64).max(0);
                    let x1 = ((pc_x + extent).ceil() as i64).min(w_i64 - 1);
                    let y0 = ((pc_y - extent).floor() as i64).max(0);
                    let y1 = ((pc_y + extent).ceil() as i64).min(h_i64 - 1);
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
                                if stencil[p_idx] != 0 {
                                    continue;
                                }
                                stencil[p_idx] = 1;
                            }
                            let inside = if ring_px > 0.0 {
                                (d - (radius_px - ring_px) + 0.5).clamp(0.0, 1.0)
                            } else {
                                0.0
                            };
                            let mut frag = [0.0f32; 4];
                            for c in 0..4 {
                                let mixed =
                                    fill_premul[c] + (stroke_premul[c] - fill_premul[c]) * inside;
                                frag[c] = mixed * cov;
                            }
                            blend_source_over(&mut color[p_idx * 4..p_idx * 4 + 4], frag);
                        }
                    }
                }
            }
            OverlayOp::FillInvertEvenOdd {
                pos_offset,
                pos_len,
                idx_offset,
                idx_len,
            } => {
                raster_fill_triangles(
                    &scratch.floats[pos_offset..pos_offset + pos_len],
                    &scratch.indices[idx_offset..idx_offset + idx_len],
                    transform,
                    width,
                    height,
                    &mut color,
                    &mut stencil,
                    None,
                );
            }
            OverlayOp::FillCoverEvenOdd {
                pos_offset,
                pos_len,
                idx_offset,
                idx_len,
                color_premul,
            } => {
                raster_fill_triangles(
                    &scratch.floats[pos_offset..pos_offset + pos_len],
                    &scratch.indices[idx_offset..idx_offset + idx_len],
                    transform,
                    width,
                    height,
                    &mut color,
                    &mut stencil,
                    Some(color_premul),
                );
            }
        }
    }

    for (src, dst) in color
        .chunks_exact(4)
        .zip(rgba_premul[..byte_len].chunks_exact_mut(4))
    {
        dst[0] = (src[0].clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
        dst[1] = (src[1].clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
        dst[2] = (src[2].clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
        dst[3] = (src[3].clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
    }
    true
}

#[allow(clippy::too_many_arguments)]
fn raster_fill_triangles(
    positions: &[f32],
    indices: &[u32],
    transform: [f32; 4],
    width: u32,
    height: u32,
    color: &mut [f32],
    stencil: &mut [u8],
    cover_color: Option<[f32; 4]>,
) {
    let [sx, tx, sy, ty] = transform;
    let w_i64 = width as i64;
    let h_i64 = height as i64;
    let stride = width as usize;

    for tri in indices.chunks_exact(3) {
        let (ia, ib, ic) = (tri[0] as usize, tri[1] as usize, tri[2] as usize);
        if ia * 2 + 1 >= positions.len()
            || ib * 2 + 1 >= positions.len()
            || ic * 2 + 1 >= positions.len()
        {
            continue;
        }
        let (ax, ay) = (sx * positions[ia * 2] + tx, sy * positions[ia * 2 + 1] + ty);
        let (mut bx, mut by) = (sx * positions[ib * 2] + tx, sy * positions[ib * 2 + 1] + ty);
        let (mut cx, mut cy) = (sx * positions[ic * 2] + tx, sy * positions[ic * 2 + 1] + ty);
        let area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
        if area.abs() < 1e-12 || !area.is_finite() {
            continue;
        }
        // Canonicalize CW triangles to area < 0 for water-tight top-left tie-breaking.
        if area > 0.0 {
            std::mem::swap(&mut bx, &mut cx);
            std::mem::swap(&mut by, &mut cy);
        }

        let x0 = ((ax.min(bx).min(cx) - 0.5).floor() as i64).max(0);
        let x1 = ((ax.max(bx).max(cx) - 0.5).ceil() as i64).min(w_i64 - 1);
        let y0 = ((ay.min(by).min(cy) - 0.5).floor() as i64).max(0);
        let y1 = ((ay.max(by).max(cy) - 0.5).ceil() as i64).min(h_i64 - 1);
        if x0 > x1 || y0 > y1 {
            continue;
        }

        let (dy0, dx0) = (by - cy, cx - bx);
        let (dy1, dx1) = (cy - ay, ax - cx);
        let (dy2, dx2) = (ay - by, bx - ax);

        for y in y0..=y1 {
            let py = y as f32 + 0.5;
            let cy_py = cy - py;
            let by_py = by - py;
            let ay_py = ay - py;
            let row = y as usize * stride;
            for x in x0..=x1 {
                let px = x as f32 + 0.5;
                let e0 = -((bx - px) * cy_py - by_py * (cx - px));
                let e1 = -((cx - px) * ay_py - cy_py * (ax - px));
                let e2 = -((ax - px) * by_py - ay_py * (bx - px));
                if !inside_top_left(e0, dy0, dx0)
                    || !inside_top_left(e1, dy1, dx1)
                    || !inside_top_left(e2, dy2, dx2)
                {
                    continue;
                }
                let p_idx = row + x as usize;
                match cover_color {
                    None => {
                        stencil[p_idx] ^= 0xff;
                    }
                    Some(col) => {
                        if stencil[p_idx] == 0 {
                            continue;
                        }
                        stencil[p_idx] = 0;
                        blend_source_over(&mut color[p_idx * 4..p_idx * 4 + 4], col);
                    }
                }
            }
        }
    }
}
