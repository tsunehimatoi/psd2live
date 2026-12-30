//! Depth-ordered pixel-accurate hit testing (with pass-through / occluder policies and lazy 1-bit
//! alpha masks) and zero-readback tight occupied rectangle clustering for transparent window hit-through.

use crate::eval::Pose;
use crate::png::Image;
use crate::rig::Rig;

/// Touch policy for a mesh during hit testing.
///
/// - `PASSTHROUGH` (0): meshes without a touch binding (e.g. untagged eyebrows) are skipped so pointer
///   events pass straight through to interactive meshes beneath them.
/// - `INTERACTIVE` (1): meshes belonging to a hit area intercept the pointer when an opaque pixel is hit.
/// - `OCCLUDER` (2): meshes that block pointer events from reaching lower hit areas (e.g. a hand over the
///   face) without triggering a hit area of their own.
pub const TOUCH_PASSTHROUGH: u8 = 0;
pub const TOUCH_INTERACTIVE: u8 = 1;
pub const TOUCH_OCCLUDER: u8 = 2;

/// Flags for `hit_test_ex`.
pub const HIT_ALPHA_MASK: u32 = 1;
pub const HIT_OCCLUDERS: u32 = 2;

/// Default alpha threshold (0..=255) for considering a texel opaque (~6% opacity).
pub const DEFAULT_ALPHA_THRESHOLD: u8 = 16;

/// Result of an extended hit test in canvas space.
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct HitResult {
    /// Hit area index, or -1 if no interactive hit area was hit.
    pub hit_area: i32,
    /// Mesh index that intercepted the point, or -1 on a complete miss.
    pub mesh: i32,
    /// Interpolated texture U coordinate at the hit point (0..1), or 0 on miss.
    pub u: f32,
    /// Interpolated texture V coordinate at the hit point (0..1), or 0 on miss.
    pub v: f32,
    /// True when an `OCCLUDER` mesh blocked the point before any hit area beneath it.
    pub occluded: bool,
}

impl Default for HitResult {
    fn default() -> Self {
        Self { hit_area: -1, mesh: -1, u: 0.0, v: 0.0, occluded: false }
    }
}

/// Compact 1-bit-per-pixel alpha mask extracted lazily from a texture page (32x smaller than RGBA8).
#[derive(Clone, Debug)]
pub struct AlphaMask {
    pub width: u32,
    pub height: u32,
    bits: Vec<u64>,
}

impl AlphaMask {
    /// Extracts a 1-bit alpha mask from straight RGBA8 pixels.
    pub fn from_image(image: &Image, threshold: u8) -> Option<Self> {
        let pixels = (image.width as usize).checked_mul(image.height as usize)?;
        if pixels == 0 || image.rgba.len() < pixels * 4 {
            return None;
        }
        let words = (pixels + 63) / 64;
        let mut bits = vec![0u64; words];
        for (idx, px) in image.rgba.chunks_exact(4).take(pixels).enumerate() {
            if px[3] >= threshold {
                bits[idx >> 6] |= 1u64 << (idx & 63);
            }
        }
        Some(Self { width: image.width, height: image.height, bits })
    }

    /// Returns whether texel at normalized UV `(u, v)` is opaque.
    #[inline]
    pub fn is_opaque_uv(&self, u: f32, v: f32) -> bool {
        if self.width == 0 || self.height == 0 {
            return true;
        }
        let x = (u.clamp(0.0, 1.0) * (self.width - 1) as f32).round() as usize;
        let y = (v.clamp(0.0, 1.0) * (self.height - 1) as f32).round() as usize;
        let idx = y * self.width as usize + x;
        (self.bits[idx >> 6] >> (idx & 63)) & 1 != 0
    }
}

#[inline]
fn verts_bounds(verts: &[f32]) -> Option<[f32; 4]> {
    if verts.len() < 2 {
        return None;
    }
    let mut min_x = f32::INFINITY;
    let mut min_y = f32::INFINITY;
    let mut max_x = f32::NEG_INFINITY;
    let mut max_y = f32::NEG_INFINITY;
    for pair in verts.chunks_exact(2) {
        let (x, y) = (pair[0], pair[1]);
        if x < min_x { min_x = x; }
        if x > max_x { max_x = x; }
        if y < min_y { min_y = y; }
        if y > max_y { max_y = y; }
    }
    if min_x.is_finite() && min_y.is_finite() && max_x.is_finite() && max_y.is_finite() {
        Some([min_x, min_y, max_x, max_y])
    } else {
        None
    }
}

/// Computes the deformed canvas-space bounding box `[min_x, min_y, max_x, max_y]` of mesh [m].
/// Returns `None` when the mesh has no vertices of its own, which includes every `SurfaceSlice`; [mesh_bounds_for]
/// resolves those.
#[inline]
pub fn mesh_bounds(pose: &Pose, m: usize) -> Option<[f32; 4]> {
    verts_bounds(pose.vertices.get(m)?)
}

/// Computes the deformed canvas-space bounding box `[min_x, min_y, max_x, max_y]` of drawable [m],
/// resolving `SurfaceSlice` entries through their host mesh's deformed vertex buffer.
#[inline]
pub fn mesh_bounds_for(rig: &Rig, pose: &Pose, m: usize) -> Option<[f32; 4]> {
    let verts = pose.vertices_for(rig, m);
    if verts.len() < 2 {
        return None;
    }
    if let Some(mesh) = rig.meshes.get(m) {
        if mesh.slice_of.is_some() {
            let g = mesh.geometry.as_ref()?;
            let mut min_x = f32::INFINITY;
            let mut min_y = f32::INFINITY;
            let mut max_x = f32::NEG_INFINITY;
            let mut max_y = f32::NEG_INFINITY;
            let mut any = false;
            for &idx in &g.indices {
                let i = idx as usize;
                if i * 2 + 1 >= verts.len() {
                    continue;
                }
                let (x, y) = (verts[i * 2], verts[i * 2 + 1]);
                if x < min_x { min_x = x; }
                if x > max_x { max_x = x; }
                if y < min_y { min_y = y; }
                if y > max_y { max_y = y; }
                any = true;
            }
            return if any && min_x.is_finite() && min_y.is_finite() && max_x.is_finite() && max_y.is_finite() {
                Some([min_x, min_y, max_x, max_y])
            } else {
                None
            };
        }
    }
    verts_bounds(verts)
}

/// Builds per-mesh hit area lookup (`mesh_index -> first hit_area index, or -1`) and default policies.
pub fn build_mesh_touch_maps(rig: &Rig) -> (Vec<i32>, Vec<u8>) {
    let n = rig.meshes.len();
    let mut mesh_area = vec![-1i32; n];
    let mut policies = vec![TOUCH_PASSTHROUGH; n];
    for (area_idx, (_, _, meshes)) in rig.hit_areas.iter().enumerate() {
        for &m in meshes {
            if m < n && mesh_area[m] < 0 {
                mesh_area[m] = area_idx as i32;
                policies[m] = TOUCH_INTERACTIVE;
            }
        }
    }
    for &(m, policy) in &rig.extensions.touch_policies {
        if m < n && policy <= TOUCH_OCCLUDER {
            policies[m] = policy;
        }
    }
    (mesh_area, policies)
}

/// Tests whether canvas point `(x, y)` lies inside mesh [m] and, when [alpha_mask] is supplied,
/// lands on an opaque texel. Returns the interpolated `(u, v)` on hit.
fn test_mesh_point(
    rig: &Rig,
    pose: &Pose,
    m: usize,
    x: f32,
    y: f32,
    alpha_mask: Option<&AlphaMask>,
) -> Option<(f32, f32)> {
    let g = rig.meshes.get(m)?.geometry.as_ref()?;
    let v = pose.vertices_for(rig, m);
    if v.len() < 6 {
        return None;
    }
    // Fast AABB rejection before scanning triangles.
    let [min_x, min_y, max_x, max_y] = mesh_bounds_for(rig, pose, m)?;
    if x < min_x || x > max_x || y < min_y || y > max_y {
        return None;
    }
    let uvs = &g.uvs;
    for t in g.indices.chunks_exact(3) {
        let (i0, i1, i2) = (t[0] as usize, t[1] as usize, t[2] as usize);
        if i0 * 2 + 1 >= v.len() || i1 * 2 + 1 >= v.len() || i2 * 2 + 1 >= v.len() {
            continue;
        }
        let (ax, ay) = (v[i0 * 2], v[i0 * 2 + 1]);
        let (bx, by) = (v[i1 * 2], v[i1 * 2 + 1]);
        let (cx, cy) = (v[i2 * 2], v[i2 * 2 + 1]);

        let denom = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy);
        if denom.abs() <= 1e-9 {
            continue;
        }
        let inv = 1.0 / denom;
        let w0 = ((by - cy) * (x - cx) + (cx - bx) * (y - cy)) * inv;
        let w1 = ((cy - ay) * (x - cx) + (ax - cx) * (y - cy)) * inv;
        let w2 = 1.0 - w0 - w1;
        // Include edges with a tiny epsilon to avoid hairline cracks between shared edges.
        if w0 < -1e-5 || w1 < -1e-5 || w2 < -1e-5 {
            continue;
        }
        let (u, vv) = if i0 * 2 + 1 < uvs.len() && i1 * 2 + 1 < uvs.len() && i2 * 2 + 1 < uvs.len() {
            (
                w0 * uvs[i0 * 2] + w1 * uvs[i1 * 2] + w2 * uvs[i2 * 2],
                w0 * uvs[i0 * 2 + 1] + w1 * uvs[i1 * 2 + 1] + w2 * uvs[i2 * 2 + 1],
            )
        } else {
            (0.0, 0.0)
        };
        if let Some(mask) = alpha_mask {
            if !mask.is_opaque_uv(u, vv) {
                continue;
            }
        }
        return Some((u, vv));
    }
    None
}

/// Depth-ordered (top-to-bottom) hit test with pass-through, occluder short-circuiting and optional
/// 1-bit alpha mask rejection. Zero heap allocations on the hot path.
pub fn hit_test_ex<'a, F>(
    rig: &Rig,
    pose: &Pose,
    render_order: &[u32],
    mesh_area: &[i32],
    policies: &[u8],
    x: f32,
    y: f32,
    flags: u32,
    mut mask_for_page: F,
) -> Option<HitResult>
where
    F: FnMut(usize) -> Option<&'a AlphaMask>,
{
    let use_alpha = (flags & HIT_ALPHA_MASK) != 0;
    let use_occluders = (flags & HIT_OCCLUDERS) != 0;
    for &mesh_u32 in render_order.iter().rev() {
        let m = mesh_u32 as usize;
        let policy = policies.get(m).copied().unwrap_or(TOUCH_PASSTHROUGH);
        if policy == TOUCH_PASSTHROUGH {
            continue;
        }
        if policy == TOUCH_OCCLUDER && !use_occluders {
            continue;
        }
        let Some(mesh) = rig.meshes.get(m) else { continue };
        if !mesh.visible || pose.opacity.get(m).map_or(true, |&o| o <= 1e-4) {
            continue;
        }
        let mask = if use_alpha && mesh.page >= 0 {
            mask_for_page(mesh.page as usize)
        } else {
            None
        };
        let Some((u, v)) = test_mesh_point(rig, pose, m, x, y, mask) else {
            continue;
        };
        if policy == TOUCH_INTERACTIVE {
            let area = mesh_area.get(m).copied().unwrap_or(-1);
            if area >= 0 {
                return Some(HitResult { hit_area: area, mesh: m as i32, u, v, occluded: false });
            }
        } else if policy == TOUCH_OCCLUDER {
            return Some(HitResult { hit_area: -1, mesh: m as i32, u, v, occluded: true });
        }
    }
    None
}

/// Computes a tight cluster of canvas-space bounding rectangles `[min_x, min_y, max_x, max_y]` covering
/// all visible meshes in [render_order], reusing [scratch] with zero per-frame allocations once warmed.
///
/// Overlapping rectangles are merged first; if more than [max_rects] remain, the pair with the smallest
/// bounding-box area increase is merged greedily until `scratch.len() <= max_rects`.
pub fn compute_occupied_rects<'a, F>(
    rig: &Rig,
    pose: &Pose,
    render_order: &[u32],
    max_rects: usize,
    scratch: &mut Vec<[f32; 4]>,
    mut mask_for_page: F,
) where
    F: FnMut(usize) -> Option<&'a AlphaMask>,
{
    scratch.clear();
    let limit = max_rects.max(1);
    for &mesh_u32 in render_order {
        let m = mesh_u32 as usize;
        let Some(mesh) = rig.meshes.get(m) else { continue };
        if !mesh.visible || pose.opacity.get(m).map_or(true, |&o| o <= 1e-3) {
            continue;
        }
        let rect = if let Some(mask) = (mesh.page >= 0).then(|| mask_for_page(mesh.page as usize)).flatten() {
            opaque_mesh_bounds(rig, pose, m, mask)
        } else {
            mesh_bounds_for(rig, pose, m)
        };
        let Some(r) = rect else { continue };
        if r[2] <= r[0] || r[3] <= r[1] {
            continue;
        }
        // Merge immediately into any overlapping existing rect to keep the cluster compact.
        let mut merged = r;
        let mut i = 0;
        while i < scratch.len() {
            if rects_overlap(scratch[i], merged) {
                merged = rect_union(scratch[i], merged);
                scratch.swap_remove(i);
                // Re-scan from 0 because the enlarged union may overlap an earlier rect.
                i = 0;
            } else {
                i += 1;
            }
        }
        scratch.push(merged);
    }

    // Greedily merge pairs with minimum wasted area increase until within [limit].
    while scratch.len() > limit {
        let mut best_i = 0;
        let mut best_j = 1;
        let mut best_cost = f32::INFINITY;
        for i in 0..scratch.len() {
            let ai = rect_area(scratch[i]);
            for j in (i + 1)..scratch.len() {
                let u = rect_union(scratch[i], scratch[j]);
                let cost = rect_area(u) - ai - rect_area(scratch[j]);
                if cost < best_cost {
                    best_cost = cost;
                    best_i = i;
                    best_j = j;
                }
            }
        }
        let merged = rect_union(scratch[best_i], scratch[best_j]);
        scratch[best_i] = merged;
        scratch.swap_remove(best_j);
    }
}

/// Tighter bounds for a mesh using its 1-bit alpha mask: skips triangles whose vertices and centroid
/// are all fully transparent.
fn opaque_mesh_bounds(rig: &Rig, pose: &Pose, m: usize, mask: &AlphaMask) -> Option<[f32; 4]> {
    let g = rig.meshes.get(m)?.geometry.as_ref()?;
    let v = pose.vertices_for(rig, m);
    let uvs = &g.uvs;
    if v.len() < 6 || uvs.len() < 6 {
        return mesh_bounds_for(rig, pose, m);
    }
    let mut min_x = f32::INFINITY;
    let mut min_y = f32::INFINITY;
    let mut max_x = f32::NEG_INFINITY;
    let mut max_y = f32::NEG_INFINITY;
    let mut any = false;
    for t in g.indices.chunks_exact(3) {
        let (i0, i1, i2) = (t[0] as usize, t[1] as usize, t[2] as usize);
        if i0 * 2 + 1 >= v.len() || i1 * 2 + 1 >= v.len() || i2 * 2 + 1 >= v.len() {
            continue;
        }
        if i0 * 2 + 1 >= uvs.len() || i1 * 2 + 1 >= uvs.len() || i2 * 2 + 1 >= uvs.len() {
            continue;
        }
        let (u0, v0) = (uvs[i0 * 2], uvs[i0 * 2 + 1]);
        let (u1, v1) = (uvs[i1 * 2], uvs[i1 * 2 + 1]);
        let (u2, v2) = (uvs[i2 * 2], uvs[i2 * 2 + 1]);
        let cu = (u0 + u1 + u2) * (1.0 / 3.0);
        let cv = (v0 + v1 + v2) * (1.0 / 3.0);
        if !mask.is_opaque_uv(u0, v0)
            && !mask.is_opaque_uv(u1, v1)
            && !mask.is_opaque_uv(u2, v2)
            && !mask.is_opaque_uv(cu, cv)
        {
            continue;
        }
        any = true;
        for idx in [i0, i1, i2] {
            let (x, y) = (v[idx * 2], v[idx * 2 + 1]);
            if x < min_x { min_x = x; }
            if x > max_x { max_x = x; }
            if y < min_y { min_y = y; }
            if y > max_y { max_y = y; }
        }
    }
    if any { Some([min_x, min_y, max_x, max_y]) } else { None }
}

#[inline]
fn rects_overlap(a: [f32; 4], b: [f32; 4]) -> bool {
    a[0] <= b[2] && a[2] >= b[0] && a[1] <= b[3] && a[3] >= b[1]
}

#[inline]
fn rect_union(a: [f32; 4], b: [f32; 4]) -> [f32; 4] {
    [a[0].min(b[0]), a[1].min(b[1]), a[2].max(b[2]), a[3].max(b[3])]
}

#[inline]
fn rect_area(r: [f32; 4]) -> f32 {
    (r[2] - r[0]).max(0.0) * (r[3] - r[1]).max(0.0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::eval::Evaluator;
    use crate::rig::*;

    fn quad_mesh(id: &str, draw_order: f32, x0: f32, y0: f32, x1: f32, y1: f32, page: i32) -> Mesh {
        Mesh {
            id: id.to_string(),
            name: id.to_string(),
            parent: None,
            blend: 0,
            alpha_blend: 0,
            masked_by: vec![],
            invert_mask: false,
            culling: false,
            visible: true,
            page,
            geometry: Some(Geometry {
                positions: vec![x0, y0, x1, y0, x1, y1, x0, y1],
                uvs: vec![0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0],
                indices: vec![0, 1, 2, 0, 2, 3],
            }),
            offsets: None,
            channels: Channels::default(),
            draw_order,
            opacity: 1.0,
            multiply: [1.0; 3],
            screen: [0.0; 3],
            shapes: vec![],
            influences: vec![],
            slice_of: None,
            slice_shapes: vec![],
        }
    }

    fn test_rig(meshes: Vec<Mesh>, hit_areas: Vec<(String, String, Vec<usize>)>) -> Rig {
        let children = (0..meshes.len()).map(RenderNode::Mesh).collect();
        Rig {
            canvas: Canvas { width: 200.0, height: 200.0, origin_x: 100.0, origin_y: 100.0, pixels_per_unit: Some(100.0) },
            parameters: vec![],
            deformers: vec![],
            bones: vec![],
            parts: vec![],
            meshes,
            surface_slices: vec![],
            glues: vec![],
            render: RenderGroup { part: None, composite: None, channels: Channels::default(), draw_order: 0, children },
            textures: vec![],
            physics_fps: 0.0,
            physics_gravity: [0.0, -1.0],
            physics_wind: [0.0, 0.0],
            physics: vec![],
            clips: vec![],
            roles: vec![],
            gui: None,
            meta: vec![],
            extensions: Extensions::default(),
            expressions: vec![],
            hit_areas,
            user_data: vec![],
            poses: vec![],
            pose_fade_in: 0.0,
            transform_order: vec![],
        }
    }

    #[test]
    fn untagged_eyebrow_passes_through_to_face_while_eye_intercepts_face() {
        // Face (z=10, HitAreaFace=0), Eye (z=20, HitAreaEye=1), Eyebrow (z=30, untagged -> PASSTHROUGH)
        let rig = test_rig(
            vec![
                quad_mesh("face", 10.0, 0.0, 0.0, 100.0, 100.0, -1),
                quad_mesh("eye", 20.0, 20.0, 40.0, 50.0, 70.0, -1),
                quad_mesh("eyebrow", 30.0, 20.0, 10.0, 50.0, 30.0, -1),
            ],
            vec![
                ("HitAreaFace".into(), "Face".into(), vec![0]),
                ("HitAreaEye".into(), "Eye".into(), vec![1]),
            ],
        );
        let mut eval = Evaluator::new();
        eval.evaluate(&rig, &[]);
        let (mut cmds, mut order) = (Vec::new(), Vec::new());
        eval.fill_render_lists(&rig, &mut cmds, &mut order);
        let (mesh_area, policies) = build_mesh_touch_maps(&rig);

        // Clicking on eyebrow (35, 20): eyebrow has no touch, so it passes through to face (area 0).
        let r_brow = hit_test_ex(&rig, &eval.pose, &order, &mesh_area, &policies, 35.0, 20.0, 0, |_| None).unwrap();
        assert_eq!(r_brow.hit_area, 0);
        assert_eq!(r_brow.mesh, 0);
        assert!(!r_brow.occluded);

        // Clicking on eye (35, 55): eye sits above face and has touch, so eye (area 1) wins over face.
        let r_eye = hit_test_ex(&rig, &eval.pose, &order, &mesh_area, &policies, 35.0, 55.0, 0, |_| None).unwrap();
        assert_eq!(r_eye.hit_area, 1);
        assert_eq!(r_eye.mesh, 1);
        assert!(!r_eye.occluded);
    }

    #[test]
    fn alpha_mask_lets_transparent_cutouts_pass_through_and_occluder_blocks() {
        // Face (z=10, page 0), Hand (z=30, page 1, OCCLUDER with transparent center hole)
        let rig = test_rig(
            vec![
                quad_mesh("face", 10.0, 0.0, 0.0, 100.0, 100.0, 0),
                quad_mesh("hand", 30.0, 0.0, 0.0, 100.0, 100.0, 1),
            ],
            vec![("HitAreaFace".into(), "Face".into(), vec![0])],
        );
        let mut eval = Evaluator::new();
        eval.evaluate(&rig, &[]);
        let (mut cmds, mut order) = (Vec::new(), Vec::new());
        eval.fill_render_lists(&rig, &mut cmds, &mut order);
        let (mesh_area, mut policies) = build_mesh_touch_maps(&rig);
        policies[1] = TOUCH_OCCLUDER;

        // Page 0: fully opaque 4x4; Page 1: opaque border, transparent center (pixels (1..3, 1..3)).
        let face_img = Image { width: 4, height: 4, rgba: vec![255; 4 * 4 * 4] };
        let mut hand_rgba = vec![255u8; 4 * 4 * 4];
        for y in 1..3 {
            for x in 1..3 {
                hand_rgba[(y * 4 + x) * 4 + 3] = 0;
            }
        }
        let hand_img = Image { width: 4, height: 4, rgba: hand_rgba };
        let m0 = AlphaMask::from_image(&face_img, DEFAULT_ALPHA_THRESHOLD).unwrap();
        let m1 = AlphaMask::from_image(&hand_img, DEFAULT_ALPHA_THRESHOLD).unwrap();
        let masks = [m0, m1];

        // Clicking opaque border of hand (5, 5): blocked by occluder, does not touch face.
        let blocked = hit_test_ex(
            &rig, &eval.pose, &order, &mesh_area, &policies, 5.0, 5.0,
            HIT_ALPHA_MASK | HIT_OCCLUDERS, |p| masks.get(p),
        ).unwrap();
        assert!(blocked.occluded);
        assert_eq!(blocked.hit_area, -1);
        assert_eq!(blocked.mesh, 1);

        // Clicking transparent hole in hand (50, 50): passes through to opaque face!
        let through = hit_test_ex(
            &rig, &eval.pose, &order, &mesh_area, &policies, 50.0, 50.0,
            HIT_ALPHA_MASK | HIT_OCCLUDERS, |p| masks.get(p),
        ).unwrap();
        assert!(!through.occluded);
        assert_eq!(through.hit_area, 0);
        assert_eq!(through.mesh, 0);
    }

    #[test]
    fn occupied_rects_merge_overlaps_and_respect_budget() {
        let mut hidden = quad_mesh("hidden", 40.0, 150.0, 150.0, 190.0, 190.0, -1);
        hidden.opacity = 0.0;
        let rig = test_rig(
            vec![
                quad_mesh("a", 10.0, 0.0, 0.0, 20.0, 20.0, -1),
                quad_mesh("b", 20.0, 15.0, 10.0, 35.0, 30.0, -1), // overlaps a
                quad_mesh("c", 30.0, 80.0, 80.0, 100.0, 100.0, -1), // disjoint
                hidden,
            ],
            vec![],
        );
        let mut eval = Evaluator::new();
        eval.evaluate(&rig, &[]);
        let (mut cmds, mut order) = (Vec::new(), Vec::new());
        eval.fill_render_lists(&rig, &mut cmds, &mut order);
        let mut scratch = Vec::new();
        compute_occupied_rects(&rig, &eval.pose, &order, 8, &mut scratch, |_| None);
        // a + b merged into [0,0,35,30], c stays [80,80,100,100], hidden excluded.
        assert_eq!(scratch.len(), 2);
        // Budget of 1 merges everything into one bounding rect [0,0,100,100].
        compute_occupied_rects(&rig, &eval.pose, &order, 1, &mut scratch, |_| None);
        assert_eq!(scratch, vec![[0.0, 0.0, 100.0, 100.0]]);
    }

    #[test]
    fn surface_slice_hit_tests_and_appears_in_bounds_and_occupied_rects() {
        // Host mesh is hidden (opacity 0); visible SurfaceSlice shares host's vertices and covers only triangle [0,1,2].
        let mut host = quad_mesh("host", 10.0, 10.0, 20.0, 110.0, 120.0, 0);
        host.opacity = 0.0;
        let slice = Mesh {
            id: "slice".into(),
            name: "slice".into(),
            parent: None,
            blend: 0,
            alpha_blend: 0,
            masked_by: vec![],
            invert_mask: false,
            culling: false,
            visible: true,
            page: 0,
            geometry: Some(Geometry {
                positions: vec![],
                uvs: vec![0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0],
                indices: vec![0, 1, 2],
            }),
            offsets: None,
            channels: Channels::default(),
            draw_order: 20.0,
            opacity: 1.0,
            multiply: [1.0; 3],
            screen: [0.0; 3],
            shapes: vec![],
            influences: vec![],
            slice_of: Some(0),
            slice_shapes: vec![],
        };
        let rig = test_rig(
            vec![host, slice],
            vec![("HitSlice".into(), "Slice".into(), vec![1])],
        );
        let mut eval = Evaluator::new();
        eval.evaluate(&rig, &[]);
        assert!(eval.pose.vertices[1].is_empty(), "SurfaceSlice pose.vertices slot must stay empty");

        let (mut cmds, mut order) = (Vec::new(), Vec::new());
        eval.fill_render_lists(&rig, &mut cmds, &mut order);
        let (mesh_area, policies) = build_mesh_touch_maps(&rig);

        // Hit test inside slice triangle (0:(10,20), 1:(110,20), 2:(110,120)) -> (90, 40) hits slice!
        let hit = hit_test_ex(&rig, &eval.pose, &order, &mesh_area, &policies, 90.0, 40.0, 0, |_| None).unwrap();
        assert_eq!(hit.hit_area, 0);
        assert_eq!(hit.mesh, 1);
        assert!(!hit.occluded);
        // Point in the other half of the host quad (20, 100) is outside slice's triangle [0,1,2].
        assert!(hit_test_ex(&rig, &eval.pose, &order, &mesh_area, &policies, 20.0, 100.0, 0, |_| None).is_none());

        // mesh_bounds_for and compute_occupied_rects (with and without alpha mask) include the slice.
        assert_eq!(mesh_bounds_for(&rig, &eval.pose, 1), Some([10.0, 20.0, 110.0, 120.0]));
        let mut scratch = Vec::new();
        compute_occupied_rects(&rig, &eval.pose, &order, 4, &mut scratch, |_| None);
        assert_eq!(scratch, vec![[10.0, 20.0, 110.0, 120.0]]);

        let opaque_img = Image { width: 4, height: 4, rgba: vec![255; 4 * 4 * 4] };
        let mask = AlphaMask::from_image(&opaque_img, DEFAULT_ALPHA_THRESHOLD).unwrap();
        compute_occupied_rects(&rig, &eval.pose, &order, 4, &mut scratch, |_| Some(&mask));
        assert_eq!(scratch, vec![[10.0, 20.0, 110.0, 120.0]]);
    }
}
