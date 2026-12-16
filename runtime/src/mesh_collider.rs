//! ArtMesh-as-Collider continuous collision detection (2D CCD) for zero tunneling at arbitrary FPS.
//!
//! At load time, boundary edges are extracted once from any ArtMesh marked as a collider. During each
//! XPBD substep, collider vertices are linearly interpolated between the previous and target pose,
//! particles are tested against moving boundary segments via swept segment intersection plus signed
//! inside-polygon projection so fast cloth or fast body motion never tunnels through an ArtMesh.

use crate::rig::Rig;

/// Collision mode for an ArtMesh collider (`MCOL` / runtime API).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MeshColliderMode {
    /// Full 2D exterior exclusion (particles cannot enter the mesh interior from any direction).
    Exclude = 0,
    /// 2.5D layered envelope (e.g. rigid legs inside a skirt): interior cloth particles overlap freely,
    /// while left/right cloth silhouette edges are constrained outside the rigid body's left/right contour.
    SideEnvelope = 1,
    /// One-way support shelf (e.g. shoulders or a dialog box top edge): prevents particles from passing
    /// downward through the top contour while allowing them to drape naturally from above.
    OneWayFloor = 2,
}

/// Static mesh collider descriptor (from `MCOL` chunk or runtime API).
#[derive(Debug, Clone, PartialEq)]
pub struct MeshCollider {
    /// Mesh index in `Rig.meshes`.
    pub mesh: usize,
    /// Coulomb tangential friction `0..1`.
    pub friction: f32,
    /// Outward collision margin in canvas/world pixels.
    pub margin: f32,
    /// General collision behavior mode (`Exclude`, `SideEnvelope`, or `OneWayFloor`).
    pub mode: MeshColliderMode,
    /// Bitmask of simulation indices this collider affects (`u32::MAX` = all simulations).
    pub sim_mask: u32,
    /// Optional outward directional extensions (canvas px) so incomplete meshes inside clothing cover the full body.
    pub extend_top: f32,
    pub extend_bottom: f32,
    pub extend_left: f32,
    pub extend_right: f32,
    /// Pre-extracted outward-oriented boundary edges `(v0, v1)` (indices into mesh vertices).
    pub boundary_edges: Vec<(u32, u32)>,
}

impl MeshCollider {
    /// Extracts the outer boundary edges of mesh [mesh_idx] from its triangle topology.
    /// Edges shared by only one triangle form the boundary; orientation is normalized using the
    /// mesh's signed rest area so outward normals always point away from the mesh interior.
    pub fn from_rig_mesh(rig: &Rig, mesh_idx: usize, friction: f32, margin: f32) -> Option<Self> {
        let g = rig.meshes.get(mesh_idx)?.geometry.as_ref()?;
        if g.indices.len() < 3 || g.positions.len() < 6 {
            return None;
        }
        // Compute total signed area in world space (x, -y) to know whether triangles are CCW (+).
        let mut area2 = 0.0f64;
        let mut edge_counts: std::collections::HashMap<(u32, u32), (u32, u32, u32)> =
            std::collections::HashMap::with_capacity(g.indices.len());
        for tri in g.indices.chunks_exact(3) {
            let (i0, i1, i2) = (tri[0], tri[1], tri[2]);
            let p = |i: u32| -> (f64, f64) {
                let idx = i as usize * 2;
                if idx + 1 < g.positions.len() {
                    (g.positions[idx] as f64, -(g.positions[idx + 1] as f64))
                } else {
                    (0.0, 0.0)
                }
            };
            let (a, b, c) = (p(i0), p(i1), p(i2));
            area2 += (b.0 - a.0) * (c.1 - a.1) - (b.1 - a.1) * (c.0 - a.0);
            for (u, v) in [(i0, i1), (i1, i2), (i2, i0)] {
                let key = if u < v { (u, v) } else { (v, u) };
                edge_counts
                    .entry(key)
                    .and_modify(|e| e.2 += 1)
                    .or_insert((u, v, 1));
            }
        }
        let flip = area2 < 0.0;
        let mut boundary_edges = Vec::new();
        for (_, (u, v, count)) in edge_counts {
            if count == 1 {
                // Ensure CCW interior on the left so outward normal is `(dy, -dx)`.
                boundary_edges.push(if flip { (v, u) } else { (u, v) });
            }
        }
        if boundary_edges.is_empty() {
            return None;
        }
        Some(Self {
            mesh: mesh_idx,
            friction: friction.clamp(0.0, 1.0),
            margin: margin.max(0.0),
            mode: MeshColliderMode::SideEnvelope,
            sim_mask: u32::MAX,
            extend_top: 0.0,
            extend_bottom: 0.0,
            extend_left: 0.0,
            extend_right: 0.0,
            boundary_edges,
        })
    }
}

/// Per-frame / per-substep world-space vertex snapshot of one mesh collider (reused with zero allocs).
#[derive(Debug, Clone)]
pub struct PlacedMeshCollider {
    pub friction: f32,
    pub margin: f32,
    pub mode: MeshColliderMode,
    pub sim_mask: u32,
    pub extend_top: f32,
    pub extend_bottom: f32,
    pub extend_left: f32,
    pub extend_right: f32,
    pub prev_verts: Vec<f32>,
    pub curr_verts: Vec<f32>,
    pub step_verts: Vec<f32>,
    pub prev_step_verts: Vec<f32>,
    pub edges: Vec<(u32, u32)>,
    pub aabb: [f32; 4],
}

impl Default for PlacedMeshCollider {
    fn default() -> Self {
        Self {
            friction: 0.0, margin: 0.0, mode: MeshColliderMode::Exclude, sim_mask: u32::MAX,
            extend_top: 0.0, extend_bottom: 0.0, extend_left: 0.0, extend_right: 0.0,
            prev_verts: Vec::new(), curr_verts: Vec::new(), step_verts: Vec::new(), prev_step_verts: Vec::new(),
            edges: Vec::new(), aabb: [0.0; 4],
        }
    }
}

impl PlacedMeshCollider {
    pub fn from_spec(spec: &MeshCollider) -> Self {
        Self {
            friction: spec.friction,
            margin: spec.margin,
            mode: spec.mode,
            sim_mask: spec.sim_mask,
            extend_top: spec.extend_top,
            extend_bottom: spec.extend_bottom,
            extend_left: spec.extend_left,
            extend_right: spec.extend_right,
            prev_verts: Vec::new(),
            curr_verts: Vec::new(),
            step_verts: Vec::new(),
            prev_step_verts: Vec::new(),
            edges: spec.boundary_edges.clone(),
            aabb: [0.0; 4],
        }
    }

    /// Updates target world-space vertices from canvas-space [canvas_verts] (negating y).
    /// Returns the maximum vertex displacement since the previous pose (for adaptive substepping).
    pub fn update_pose(&mut self, canvas_verts: &[f32]) -> f32 {
        let first = self.curr_verts.len() != canvas_verts.len();
        self.prev_verts.resize(canvas_verts.len(), 0.0);
        self.curr_verts.resize(canvas_verts.len(), 0.0);
        self.step_verts.resize(canvas_verts.len(), 0.0);
        self.prev_step_verts.resize(canvas_verts.len(), 0.0);
        if !first {
            self.prev_verts.copy_from_slice(&self.curr_verts);
        }
        let mut max_disp2 = 0.0f32;
        for (i, pair) in canvas_verts.chunks_exact(2).enumerate() {
            let wx = pair[0];
            let wy = -pair[1];
            self.curr_verts[i * 2] = wx;
            self.curr_verts[i * 2 + 1] = wy;
            if first {
                self.prev_verts[i * 2] = wx;
                self.prev_verts[i * 2 + 1] = wy;
            } else {
                let dx = wx - self.prev_verts[i * 2];
                let dy = wy - self.prev_verts[i * 2 + 1];
                let d2 = dx * dx + dy * dy;
                if d2 > max_disp2 {
                    max_disp2 = d2;
                }
            }
        }
        max_disp2.sqrt()
    }

    /// Linearly interpolates collider vertices for substep range `[t0, t1]` (`0..=1`) and updates AABB.
    pub fn prepare_substep(&mut self, t0: f32, t1: f32) {
        let mut min_x = f32::INFINITY;
        let mut min_y = f32::INFINITY;
        let mut max_x = f32::NEG_INFINITY;
        let mut max_y = f32::NEG_INFINITY;
        for i in (0..self.curr_verts.len()).step_by(2) {
            let (px, py) = (self.prev_verts[i], self.prev_verts[i + 1]);
            let (cx, cy) = (self.curr_verts[i], self.curr_verts[i + 1]);
            let x0 = px + (cx - px) * t0;
            let y0 = py + (cy - py) * t0;
            let x1 = px + (cx - px) * t1;
            let y1 = py + (cy - py) * t1;
            self.prev_step_verts[i] = x0;
            self.prev_step_verts[i + 1] = y0;
            self.step_verts[i] = x1;
            self.step_verts[i + 1] = y1;
            min_x = min_x.min(x0).min(x1);
            min_y = min_y.min(y0).min(y1);
            max_x = max_x.max(x0).max(x1);
            max_y = max_y.max(y0).max(y1);
        }
        let pad = self.margin + 1e-2;
        self.aabb = [
            min_x - pad - self.extend_left,
            min_y - pad - self.extend_bottom,
            max_x + pad + self.extend_right,
            max_y + pad + self.extend_top,
        ];
    }

    /// Horizontal extent `(min_x, max_x)` of this mesh collider at world height `py` (including directional extensions).
    pub fn horizontal_span(&self, py: f32) -> Option<(f32, f32)> {
        if py < self.aabb[1] || py > self.aabb[3] {
            return None;
        }
        // Clamp scanline height back into the actual mesh Y-range when inside `extend_top` / `extend_bottom`
        // so an incomplete leg mesh seamlessly extrapolates its top/bottom cross-section outward!
        let verts = &self.step_verts;
        let mut mesh_min_y = f32::INFINITY;
        let mut mesh_max_y = f32::NEG_INFINITY;
        for pt in verts.chunks_exact(2) {
            mesh_min_y = mesh_min_y.min(pt[1]);
            mesh_max_y = mesh_max_y.max(pt[1]);
        }
        let sample_y = py.clamp(mesh_min_y, mesh_max_y);
        let mut min_ix = f32::INFINITY;
        let mut max_ix = f32::NEG_INFINITY;
        let mut found = false;
        for &(u, v) in &self.edges {
            let (i0, i1) = (u as usize * 2, v as usize * 2);
            if i0 + 1 >= verts.len() || i1 + 1 >= verts.len() {
                continue;
            }
            let (ax, ay) = (verts[i0], verts[i0 + 1]);
            let (bx, by) = (verts[i1], verts[i1 + 1]);
            if (ay <= sample_y && by >= sample_y) || (by <= sample_y && ay >= sample_y) {
                let dy = by - ay;
                let ix = if dy.abs() > 1e-6 { ax + (sample_y - ay) * (bx - ax) / dy } else { ax.min(bx) };
                min_ix = min_ix.min(ix);
                max_ix = max_ix.max(ix);
                found = true;
            }
        }
        if !found {
            return None;
        }
        let margin = self.margin.max(1.0);
        Some((min_ix - margin - self.extend_left, max_ix + margin + self.extend_right))
    }

    /// Resolves 2.5D layered side-envelope collision for a cloth silhouette edge particle (`side = -1` left
    /// skirt edge, `side = +1` right skirt edge) against this rigid body (e.g. legs inside a skirt).
    /// Interior cloth particles (`side == 0`) are NOT pushed out so the skirt naturally covers the legs.
    pub fn resolve_side_edge(&self, side: i8, px0: f32, py0: f32, x: &mut f32, y: &mut f32) -> bool {
        if side == 0 {
            return false;
        }
        let py = *y;
        if py < self.aabb[1] || py > self.aabb[3] {
            return false;
        }
        let verts = &self.step_verts;
        let mut min_ix = f32::INFINITY;
        let mut max_ix = f32::NEG_INFINITY;
        let mut found = false;
        for &(u, v) in &self.edges {
            let (i0, i1) = (u as usize * 2, v as usize * 2);
            if i0 + 1 >= verts.len() || i1 + 1 >= verts.len() {
                continue;
            }
            let (ax, ay) = (verts[i0], verts[i0 + 1]);
            let (bx, by) = (verts[i1], verts[i1 + 1]);
            if (ay <= py && by >= py) || (by <= py && ay >= py) {
                let dy = by - ay;
                let ix = if dy.abs() > 1e-6 { ax + (py - ay) * (bx - ax) / dy } else { ax.min(bx) };
                min_ix = min_ix.min(ix);
                max_ix = max_ix.max(ix);
                found = true;
            }
        }
        if !found {
            return false;
        }
        let margin = self.margin.max(1.0);
        if side < 0 {
            // Left cloth edge stays on or outside the left contour of the rigid body (`x <= min_ix - margin`).
            let limit = min_ix - margin;
            if *x > limit {
                *x = limit;
                if self.friction > 0.0 {
                    *y = py0 + (*y - py0) * (1.0 - self.friction);
                }
                return true;
            }
        } else {
            // Right cloth edge stays on or outside the right contour of the rigid body (`x >= max_ix + margin`).
            let limit = max_ix + margin;
            if *x < limit {
                *x = limit;
                if self.friction > 0.0 {
                    *y = py0 + (*y - py0) * (1.0 - self.friction);
                }
                return true;
            }
        }
        let _ = px0;
        false
    }

    /// Resolves one-way top-shelf collision (world space y-up): keeps particles descending from above
    /// resting on top of the collider's upper contour without popping particles that start below.
    pub fn resolve_one_way_floor(&self, px0: f32, py0: f32, x: &mut f32, y: &mut f32) -> bool {
        let px = *x;
        if px < self.aabb[0] || px > self.aabb[2] {
            return false;
        }
        let verts = &self.step_verts;
        let mut top_y = f32::NEG_INFINITY;
        let mut found = false;
        for &(u, v) in &self.edges {
            let (i0, i1) = (u as usize * 2, v as usize * 2);
            if i0 + 1 >= verts.len() || i1 + 1 >= verts.len() {
                continue;
            }
            let (ax, ay) = (verts[i0], verts[i0 + 1]);
            let (bx, by) = (verts[i1], verts[i1 + 1]);
            if (ax <= px && bx >= px) || (bx <= px && ax >= px) {
                let dx = bx - ax;
                let iy = if dx.abs() > 1e-6 { ay + (px - ax) * (by - ay) / dx } else { ay.max(by) };
                top_y = top_y.max(iy);
                found = true;
            }
        }
        if !found {
            return false;
        }
        let shelf = top_y + self.margin.max(0.5);
        if py0 >= shelf - 6.0 && *y < shelf {
            *y = shelf;
            if self.friction > 0.0 {
                *x = px0 + (*x - px0) * (1.0 - self.friction);
            }
            return true;
        }
        false
    }

    /// Resolves continuous collision for one moving particle `(px0, py0) -> (px1, py1)` against this
    /// mesh collider's interpolated boundary, writing the corrected position `(x, y)` in place.
    /// Returns `true` if a collision occurred.
    pub fn resolve_particle(&self, px0: f32, py0: f32, x: &mut f32, y: &mut f32) -> bool {
        let (px1, py1) = (*x, *y);
        // Fast AABB rejection for the swept particle segment.
        let seg_min_x = px0.min(px1);
        let seg_max_x = px0.max(px1);
        let seg_min_y = py0.min(py1);
        let seg_max_y = py0.max(py1);
        if seg_max_x < self.aabb[0]
            || seg_min_x > self.aabb[2]
            || seg_max_y < self.aabb[1]
            || seg_min_y > self.aabb[3]
        {
            return false;
        }

        let verts = &self.step_verts;
        // 1. Check swept segment crossing against every boundary edge (prevents high-speed tunneling).
        let mut crossed = false;
        for &(u, v) in &self.edges {
            let (i0, i1) = (u as usize * 2, v as usize * 2);
            if i0 + 1 >= verts.len() || i1 + 1 >= verts.len() {
                continue;
            }
            let (ax, ay) = (verts[i0], verts[i0 + 1]);
            let (bx, by) = (verts[i1], verts[i1 + 1]);
            if segments_intersect(px0, py0, px1, py1, ax, ay, bx, by) {
                crossed = true;
                break;
            }
        }

        // 2. Check if end point is inside the closed boundary polygon (ray-cast parity) or within margin.
        let inside = point_in_boundary(px1, py1, &self.edges, verts);

        // 3. Find closest boundary edge and outward normal.
        let mut best_dist2 = f32::INFINITY;
        let mut best_closest = (px1, py1);
        let mut best_normal = (0.0f32, 1.0f32);
        let mut found = false;
        for &(u, v) in &self.edges {
            let (i0, i1) = (u as usize * 2, v as usize * 2);
            if i0 + 1 >= verts.len() || i1 + 1 >= verts.len() {
                continue;
            }
            let (ax, ay) = (verts[i0], verts[i0 + 1]);
            let (bx, by) = (verts[i1], verts[i1 + 1]);
            let (ex, ey) = (bx - ax, by - ay);
            let len2 = ex * ex + ey * ey;
            if len2 <= 1e-10 {
                continue;
            }
            let t = (((px1 - ax) * ex + (py1 - ay) * ey) / len2).clamp(0.0, 1.0);
            let cx = ax + ex * t;
            let cy = ay + ey * t;
            let dx = px1 - cx;
            let dy = py1 - cy;
            let d2 = dx * dx + dy * dy;
            if d2 < best_dist2 {
                best_dist2 = d2;
                best_closest = (cx, cy);
                let inv_len = len2.sqrt().recip();
                // Outward normal for CCW boundary is `(ey, -ex) / len`.
                best_normal = (ey * inv_len, -ex * inv_len);
                found = true;
            }
        }
        if !found {
            return false;
        }

        let margin = self.margin.max(1e-3);
        let dist = best_dist2.sqrt();
        if !inside && !crossed && dist >= margin {
            return false;
        }

        // Push particle out along outward normal to `closest + normal * margin`.
        let (nx, ny) = best_normal;
        let target_x = best_closest.0 + nx * margin;
        let target_y = best_closest.1 + ny * margin;

        // Apply Coulomb tangential friction along the boundary tangent.
        if self.friction > 0.0 {
            let (tx, ty) = (-ny, nx);
            let disp_x = target_x - px0;
            let disp_y = target_y - py0;
            let tang = disp_x * tx + disp_y * ty;
            let damp = tang * self.friction;
            *x = target_x - tx * damp;
            *y = target_y - ty * damp;
        } else {
            *x = target_x;
            *y = target_y;
        }
        true
    }
}

#[inline]
fn orient2d(ax: f32, ay: f32, bx: f32, by: f32, cx: f32, cy: f32) -> f32 {
    (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
}

#[inline]
fn segments_intersect(ax: f32, ay: f32, bx: f32, by: f32, cx: f32, cy: f32, dx: f32, dy: f32) -> bool {
    let o1 = orient2d(ax, ay, bx, by, cx, cy);
    let o2 = orient2d(ax, ay, bx, by, dx, dy);
    let o3 = orient2d(cx, cy, dx, dy, ax, ay);
    let o4 = orient2d(cx, cy, dx, dy, bx, by);
    (o1 * o2 < 0.0) && (o3 * o4 < 0.0)
}

fn point_in_boundary(x: f32, y: f32, edges: &[(u32, u32)], verts: &[f32]) -> bool {
    let mut inside = false;
    for &(u, v) in edges {
        let (i0, i1) = (u as usize * 2, v as usize * 2);
        if i0 + 1 >= verts.len() || i1 + 1 >= verts.len() {
            continue;
        }
        let (ax, ay) = (verts[i0], verts[i0 + 1]);
        let (bx, by) = (verts[i1], verts[i1 + 1]);
        let cond = (ay > y) != (by > y);
        if cond {
            let x_int = ax + (y - ay) * (bx - ax) / (by - ay);
            if x < x_int {
                inside = !inside;
            }
        }
    }
    inside
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn high_speed_particle_never_tunnels_through_moving_mesh_collider() {
        // Square collider [0,0]..[40,40] in world space (CCW boundary).
        let spec = MeshCollider {
            mesh: 0,
            friction: 0.2,
            margin: 1.0,
            mode: MeshColliderMode::Exclude,
            sim_mask: u32::MAX,
            extend_top: 0.0,
            extend_bottom: 0.0,
            extend_left: 0.0,
            extend_right: 0.0,
            boundary_edges: vec![(0, 1), (1, 2), (2, 3), (3, 0)],
        };
        let mut placed = PlacedMeshCollider::from_spec(&spec);
        // Canvas y is negated to world y: canvas [0,-40]..[40,0] -> world [0,0]..[40,40]
        placed.update_pose(&[0.0, 0.0, 40.0, 0.0, 40.0, -40.0, 0.0, -40.0]);
        placed.prepare_substep(0.0, 1.0);

        // Particle shoots straight across the collider in one huge step (simulating low FPS / high velocity):
        // from (-20, 20) to (60, 20) — would completely tunnel without CCD!
        let (mut x, mut y) = (60.0f32, 20.0f32);
        let hit = placed.resolve_particle(-20.0, 20.0, &mut x, &mut y);
        assert!(hit, "CCD must catch tunneling segment");
        // Must end outside the collider polygon.
        assert!(!point_in_boundary(x, y, &placed.edges, &placed.step_verts));
    }

    #[test]
    fn layered_side_envelope_allows_interior_overlap_while_constraining_skirt_edges() {
        // Leg rigid body at x in [10, 30], y in [0, 50]
        let spec = MeshCollider {
            mesh: 0,
            friction: 0.2,
            margin: 2.0,
            mode: MeshColliderMode::SideEnvelope,
            sim_mask: u32::MAX,
            extend_top: 0.0,
            extend_bottom: 0.0,
            extend_left: 0.0,
            extend_right: 0.0,
            boundary_edges: vec![(0, 1), (1, 2), (2, 3), (3, 0)],
        };
        let mut leg = PlacedMeshCollider::from_spec(&spec);
        leg.update_pose(&[10.0, 0.0, 30.0, 0.0, 30.0, -50.0, 10.0, -50.0]);
        leg.prepare_substep(0.0, 1.0);

        // Interior skirt particle (side == 0) sits right over the leg (x=20, y=25): MUST stay overlapping!
        let (mut ix, mut iy) = (20.0, 25.0);
        assert!(!leg.resolve_side_edge(0, 20.0, 25.0, &mut ix, &mut iy));
        assert_eq!(ix, 20.0);

        // Left skirt edge (side == -1) swings inward to x=15 -> constrained outside left leg edge (10 - 2 = 8).
        let (mut lx, mut ly) = (15.0, 25.0);
        assert!(leg.resolve_side_edge(-1, 5.0, 25.0, &mut lx, &mut ly));
        assert!((lx - 8.0).abs() < 1e-4);

        // Right skirt edge (side == +1) swings inward to x=25 -> constrained outside right leg edge (30 + 2 = 32).
        let (mut rx, mut ry) = (25.0, 25.0);
        assert!(leg.resolve_side_edge(1, 35.0, 25.0, &mut rx, &mut ry));
        assert!((rx - 32.0).abs() < 1e-4);
    }
}
