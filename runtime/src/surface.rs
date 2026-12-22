//! Embedded dynamic surfaces (phone/monitor/tablet ArtMeshes carrying live video, screen capture
//! or offscreen UI textures) with exact 3x3 planar homography projection and occlusion-aware pointer bridging.

use crate::eval::Pose;
use crate::rig::Rig;

/// Static dynamic surface descriptor (`SURF` chunk).
#[derive(Debug, Clone, PartialEq)]
pub struct DynamicSurface {
    pub id: String,
    /// Mesh index in `Rig.meshes`.
    pub mesh: usize,
    /// Four corner UV coordinates on the ArtMesh: `[TL, TR, BR, BL]` in mesh UV space `(0..1)`.
    pub corners_uv: [[f32; 2]; 4],
}

/// Runtime external GPU texture binding for one dynamic surface (zero-copy native handle, e.g. `GLuint`).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct SurfaceBinding {
    pub native_handle: u64,
    pub width: u32,
    pub height: u32,
    pub flip_y: bool,
}

/// Evaluates the 4 canvas-space corner positions `[TL, TR, BR, BL]` of [surface] at [pose] by
/// finding the deformed triangles covering each corner UV.
pub fn surface_canvas_corners(rig: &Rig, pose: &Pose, surface: &DynamicSurface) -> Option<[[f32; 2]; 4]> {
    let g = rig.meshes.get(surface.mesh)?.geometry.as_ref()?;
    let v = pose.vertices_for(rig, surface.mesh);
    if v.len() < 6 || g.uvs.len() < 6 {
        return None;
    }
    let mut min_u = f32::INFINITY;
    let mut max_u = f32::NEG_INFINITY;
    let mut min_v = f32::INFINITY;
    let mut max_v = f32::NEG_INFINITY;
    for uv in g.uvs.chunks_exact(2) {
        min_u = min_u.min(uv[0]);
        max_u = max_u.max(uv[0]);
        min_v = min_v.min(uv[1]);
        max_v = max_v.max(uv[1]);
    }
    let span_u = (max_u - min_u).max(1e-6);
    let span_v = (max_v - min_v).max(1e-6);
    let mut out = [[0.0f32; 2]; 4];
    for (ci, &[lu, lv]) in surface.corners_uv.iter().enumerate() {
        let tu = min_u + lu * span_u;
        let tv = min_v + lv * span_v;
        let mut found = None;
        let mut best_d2 = f32::INFINITY;
        let mut fallback = [0.0f32; 2];
        for tri in g.indices.chunks_exact(3) {
            let (i0, i1, i2) = (tri[0] as usize, tri[1] as usize, tri[2] as usize);
            if i0 * 2 + 1 >= v.len() || i1 * 2 + 1 >= v.len() || i2 * 2 + 1 >= v.len() {
                continue;
            }
            if i0 * 2 + 1 >= g.uvs.len() || i1 * 2 + 1 >= g.uvs.len() || i2 * 2 + 1 >= g.uvs.len() {
                continue;
            }
            let (u0, v0) = (g.uvs[i0 * 2], g.uvs[i0 * 2 + 1]);
            let (u1, v1) = (g.uvs[i1 * 2], g.uvs[i1 * 2 + 1]);
            let (u2, v2) = (g.uvs[i2 * 2], g.uvs[i2 * 2 + 1]);
            let denom = (v1 - v2) * (u0 - u2) + (u2 - u1) * (v0 - v2);
            if denom.abs() > 1e-9 {
                let inv = 1.0 / denom;
                let w0 = ((v1 - v2) * (tu - u2) + (u2 - u1) * (tv - v2)) * inv;
                let w1 = ((v2 - v0) * (tu - u2) + (u0 - u2) * (tv - v2)) * inv;
                let w2 = 1.0 - w0 - w1;
                if w0 >= -1e-4 && w1 >= -1e-4 && w2 >= -1e-4 {
                    found = Some([
                        w0 * v[i0 * 2] + w1 * v[i1 * 2] + w2 * v[i2 * 2],
                        w0 * v[i0 * 2 + 1] + w1 * v[i1 * 2 + 1] + w2 * v[i2 * 2 + 1],
                    ]);
                    break;
                }
            }
            // Nearest-vertex fallback if corner UV sits slightly outside the mesh triangulation.
            for idx in [i0, i1, i2] {
                let du = g.uvs[idx * 2] - tu;
                let dv = g.uvs[idx * 2 + 1] - tv;
                let d2 = du * du + dv * dv;
                if d2 < best_d2 {
                    best_d2 = d2;
                    fallback = [v[idx * 2], v[idx * 2 + 1]];
                }
            }
        }
        out[ci] = found.unwrap_or(fallback);
    }
    Some(out)
}

/// Solves the 3x3 planar homography matrix `H` (row-major `[h0..h8]`) mapping unit square
/// `(0,0),(1,0),(1,1),(0,1)` -> `corners` `[TL, TR, BR, BL]`.
/// Eliminates diagonal bend distortion on perspective-tilted phone/monitor meshes.
pub fn unit_square_to_quad_homography(corners: [[f32; 2]; 4]) -> Option<[f32; 9]> {
    let [p0, p1, p2, p3] = corners;
    let (x0, y0) = (p0[0] as f64, p0[1] as f64);
    let (x1, y1) = (p1[0] as f64, p1[1] as f64);
    let (x2, y2) = (p2[0] as f64, p2[1] as f64);
    let (x3, y3) = (p3[0] as f64, p3[1] as f64);

    let dx1 = x1 - x2;
    let dy1 = y1 - y2;
    let dx2 = x3 - x2;
    let dy2 = y3 - y2;
    let sx = x0 - x1 + x2 - x3;
    let sy = y0 - y1 + y2 - y3;

    let det = dx1 * dy2 - dx2 * dy1;
    if det.abs() < 1e-12 {
        return None;
    }
    let g = (sx * dy2 - dx2 * sy) / det;
    let h = (dx1 * sy - sx * dy1) / det;
    let a = x1 - x0 + g * x1;
    let b = x3 - x0 + h * x3;
    let c = x0;
    let d = y1 - y0 + g * y1;
    let e = y3 - y0 + h * y3;
    let f = y0;

    Some([a as f32, b as f32, c as f32, d as f32, e as f32, f as f32, g as f32, h as f32, 1.0])
}

/// Inverts a row-major 3x3 matrix. Returns `None` if singular.
pub fn invert_mat3(m: [f32; 9]) -> Option<[f32; 9]> {
    let [a, b, c, d, e, f, g, h, i] = m.map(|v| v as f64);
    let c00 = e * i - f * h;
    let c01 = -(d * i - f * g);
    let c02 = d * h - e * g;
    let det = a * c00 + b * c01 + c * c02;
    if det.abs() < 1e-12 {
        return None;
    }
    let inv = 1.0 / det;
    let c10 = -(b * i - c * h);
    let c11 = a * i - c * g;
    let c12 = -(a * h - b * g);
    let c20 = b * f - c * e;
    let c21 = -(a * f - c * d);
    let c22 = a * e - b * d;
    Some([
        (c00 * inv) as f32, (c10 * inv) as f32, (c20 * inv) as f32,
        (c01 * inv) as f32, (c11 * inv) as f32, (c21 * inv) as f32,
        (c02 * inv) as f32, (c12 * inv) as f32, (c22 * inv) as f32,
    ])
}

/// Projects 2D point `(x, y)` through row-major 3x3 homography [m].
#[inline]
pub fn project_mat3(m: [f32; 9], x: f32, y: f32) -> Option<(f32, f32)> {
    let w = m[6] * x + m[7] * y + m[8];
    if w.abs() < 1e-9 {
        return None;
    }
    let inv = 1.0 / w;
    Some(((m[0] * x + m[1] * y + m[2]) * inv, (m[3] * x + m[4] * y + m[5]) * inv))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn perspective_homography_round_trips_corners_and_interior_without_bend() {
        // 3/4 perspective tilted phone screen quad
        let quad = [[20.0, 30.0], [110.0, 10.0], [130.0, 150.0], [10.0, 140.0]];
        let h = unit_square_to_quad_homography(quad).unwrap();
        let h_inv = invert_mat3(h).unwrap();

        let unit = [[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]];
        for (uv, expected) in unit.iter().zip(quad.iter()) {
            let (sx, sy) = project_mat3(h, uv[0], uv[1]).unwrap();
            assert!((sx - expected[0]).abs() < 1e-3 && (sy - expected[1]).abs() < 1e-3);
            let (ru, rv) = project_mat3(h_inv, sx, sy).unwrap();
            assert!((ru - uv[0]).abs() < 1e-4 && (rv - uv[1]).abs() < 1e-4);
        }
        // Arbitrary interior cursor point round-trips cleanly
        let (cx, cy) = project_mat3(h, 0.37, 0.62).unwrap();
        let (ru, rv) = project_mat3(h_inv, cx, cy).unwrap();
        assert!((ru - 0.37).abs() < 1e-4 && (rv - 0.62).abs() < 1e-4);
    }
}
