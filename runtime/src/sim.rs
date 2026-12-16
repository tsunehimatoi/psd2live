//! Live cloth and hair: the editor's 2D XPBD solver (`core/sim/XpbdSolver.kt`) ported line for line - same
//! constraint order, the same alternating sweeps, f32 state with the JVM's double-precision transcendentals
//! (bends excepted, which take the editor's f32 atan2) - so a scene steps here as it does in the editor. Space is world space: canvas x, negated canvas y (y up).

use crate::mesh_collider::PlacedMeshCollider;
use crate::rig::Collider;

/// A compliance that stands for "no constraint" (the editor's infinity).
pub fn none(c: f32) -> bool {
    !(c >= 0.0) || !c.is_finite()
}

/// One simulation as the file holds it: particles (one per vertex of each target, in target order) and constraints.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Simulation {
    pub fps: f32,
    pub substeps: u32,
    pub gravity: [f32; 2],
    pub wind: [f32; 2],
    pub pin_compliance: f32,
    /// Target meshes and the first particle of each.
    pub targets: Vec<(usize, usize)>,
    pub inv_mass: Vec<f32>,
    pub damping: Vec<f32>,
    pub wind_factor: Vec<f32>,
    pub pin_weight: Vec<f32>,
    /// Negative: no goal.
    pub goal_compliance: Vec<f32>,
    pub goal_offset_x: Vec<f32>,
    pub goal_offset_y: Vec<f32>,
    /// The mesh and vertex each particle's pin follows; `None` for its own position.
    pub anchors: Vec<Option<(usize, usize)>>,
    pub stretch_a: Vec<u32>,
    pub stretch_b: Vec<u32>,
    pub stretch_rest: Vec<f32>,
    pub stretch_compliance: Vec<f32>,
    pub compression_compliance: Vec<f32>,
    pub tri_a: Vec<u32>,
    pub tri_b: Vec<u32>,
    pub tri_c: Vec<u32>,
    /// Negative: the triangle keeps no area (only the guard against turning over).
    pub area_compliance: Vec<f32>,
    pub bend_t1: Vec<u32>,
    pub bend_t2: Vec<u32>,
    pub bend_compliance: Vec<f32>,
    pub weld_a: Vec<u32>,
    pub weld_b: Vec<u32>,
    pub weld_weight_a: Vec<f32>,
    pub weld_weight_b: Vec<f32>,
    pub weld_compliance: Vec<f32>,
    pub long_particle: Vec<u32>,
    pub long_root: Vec<u32>,
    pub long_distance: Vec<f32>,
    /// Corrections the bake added on other parameters: parameter, keys, and per target mesh the offsets at each key.
    pub statics: Vec<(usize, Vec<f32>, Vec<(usize, Vec<Vec<f32>>)>)>,
    /// Colliders (indices into the rig's) the particles keep out of.
    pub colliders: Vec<usize>,
    /// Optional artist-painted per-particle collision role (`0=AUTO, 1=NONE, 2=SOLID, 3=DIRECTED`).
    pub coll_kind: Vec<u8>,
    pub coll_weight: Vec<f32>,
    pub coll_dir_x: Vec<f32>,
    pub coll_dir_y: Vec<f32>,
}

impl Simulation {
    pub fn particles(&self) -> usize {
        self.inv_mass.len()
    }
}

/// Below this share of its rest area a triangle is pushed back out.
const MIN_AREA: f32 = 0.2;

fn exp(x: f32) -> f32 {
    (x as f64).exp() as f32
}
fn sqrt(x: f32) -> f32 {
    (x as f64).sqrt() as f32
}
fn atan2(y: f32, x: f32) -> f32 {
    (y as f64).atan2(x as f64) as f32
}

/// The editor's `fastAtan2` (`core/FastAngle.kt`) step for step in f32: folded into the first octant, past
/// tan(π/8) turned back by π/4, then the Taylor series to t¹⁵. Bends take their angle from it.
fn fast_atan2(y: f32, x: f32) -> f32 {
    const PI_F: f32 = 3.1415927;
    const HALF_PI: f32 = PI_F / 2.0;
    const QUARTER_PI: f32 = PI_F / 4.0;
    const TAN_PI_8: f32 = 0.41421357;
    let (ax, ay) = (x.abs(), y.abs());
    if ax == 0.0 && ay == 0.0 {
        return 0.0;
    }
    let a = if ay <= ax { ay / ax } else { ax / ay };
    let turned = a > TAN_PI_8;
    let t = if turned { (a - 1.0) / (a + 1.0) } else { a };
    let t2 = t * t;
    let mut r = t * (1.0 + t2 * (-1.0 / 3.0 + t2 * (1.0 / 5.0 + t2 * (-1.0 / 7.0 + t2 * (1.0 / 9.0 + t2 * (-1.0 / 11.0 + t2 * (1.0 / 13.0 - t2 / 15.0)))))));
    if turned {
        r += QUARTER_PI;
    }
    if ay > ax {
        r = HALF_PI - r;
    }
    if x < 0.0 {
        r = PI_F - r;
    }
    if y < 0.0 { -r } else { r }
}
fn cos(x: f32) -> f32 {
    (x as f64).cos() as f32
}
fn sin(x: f32) -> f32 {
    (x as f64).sin() as f32
}

/// Collision mode for a capsule/circle collider (matches `SimColliderMode` in the editor).
pub const COLLIDER_MODE_EXCLUDE: u8 = 0;
pub const COLLIDER_MODE_SIDE_ENVELOPE: u8 = 1;
pub const COLLIDER_MODE_ONE_WAY_FLOOR: u8 = 2;
pub const COLLIDER_MODE_CONTAIN: u8 = 3;
pub const COLLIDER_MODE_FORCE_FIELD: u8 = 4;

pub const COLL_AUTO: u8 = 0;
pub const COLL_NONE: u8 = 1;
pub const COLL_SOLID: u8 = 2;
pub const COLL_DIRECTED: u8 = 3;

/// A collider placed for one substep, world space: a capsule from a to b (a circle when they coincide).
#[derive(Clone, Copy, Debug)]
pub struct PlacedCollider {
    pub a: [f32; 2],
    pub b: [f32; 2],
    pub radius_a: f32,
    pub radius_b: f32,
    pub friction: f32,
    pub mode: u8,
    pub stiffness: f32,
    pub restitution: f32,
    pub normal_angle: f32,
    pub open_arc_start: f32,
    pub open_arc_sweep: f32,
    pub inside: bool,
}

impl Default for PlacedCollider {
    fn default() -> Self {
        Self {
            a: [0.0; 2], b: [0.0; 2], radius_a: 0.0, radius_b: 0.0, friction: 0.0,
            mode: COLLIDER_MODE_EXCLUDE, stiffness: 1.0, restitution: 0.0, normal_angle: 90.0,
            open_arc_start: 0.0, open_arc_sweep: 0.0, inside: false,
        }
    }
}

impl PlacedCollider {
    pub fn lerp(from: &PlacedCollider, to: &PlacedCollider, t: f32) -> PlacedCollider {
        let mix = |x: f32, y: f32| x + (y - x) * t;
        PlacedCollider {
            a: [mix(from.a[0], to.a[0]), mix(from.a[1], to.a[1])],
            b: [mix(from.b[0], to.b[0]), mix(from.b[1], to.b[1])],
            radius_a: to.radius_a, radius_b: to.radius_b, friction: to.friction, mode: to.mode,
            stiffness: to.stiffness, restitution: to.restitution, normal_angle: to.normal_angle,
            open_arc_start: to.open_arc_start, open_arc_sweep: to.open_arc_sweep, inside: to.inside,
        }
    }

    pub fn of(c: &Collider, a: [f32; 2], b: [f32; 2]) -> PlacedCollider {
        PlacedCollider {
            a, b, radius_a: c.radius_a, radius_b: c.radius_b, friction: c.friction, mode: c.mode,
            stiffness: c.stiffness.clamp(0.05, 1.0), restitution: c.restitution.clamp(0.0, 1.0), normal_angle: c.normal_angle,
            open_arc_start: c.open_arc_start, open_arc_sweep: c.open_arc_sweep.clamp(0.0, 360.0), inside: c.inside,
        }
    }
}

/// A freehand polyline barrier wall placed in world space (Y-up) for one frame/substep.
#[derive(Clone, Debug, Default)]
pub struct PlacedWall {
    pub points: Vec<f32>,
    pub open_segments: Vec<bool>,
    pub two_sided: bool,
    pub flip_normal: bool,
    pub friction: f32,
    pub stiffness: f32,
    pub restitution: f32,
}

impl PlacedWall {
    pub fn segment_count(&self) -> usize {
        (self.points.len() / 2).saturating_sub(1)
    }

    pub fn lerp(from: &PlacedWall, to: &PlacedWall, t: f32) -> PlacedWall {
        if from.points.len() != to.points.len() {
            return to.clone();
        }
        let points = from.points.iter().zip(&to.points).map(|(&a, &b)| a + (b - a) * t).collect();
        PlacedWall {
            points,
            open_segments: to.open_segments.clone(),
            two_sided: to.two_sided,
            flip_normal: to.flip_normal,
            friction: to.friction,
            stiffness: to.stiffness,
            restitution: to.restitution,
        }
    }
}

/// One critically-damped XPBD interactive cloth grab constraint (soft-selected particles pulled toward a smoothed target).
#[derive(Clone, Debug)]
pub struct GrabConstraint {
    pub id: u32,
    /// Raw pointer target in world space (y up).
    pub target_x: f32,
    pub target_y: f32,
    /// Low-pass smoothed target for the end of the current step (prevents pointer teleport spikes).
    pub smooth_x: f32,
    pub smooth_y: f32,
    /// Smoothed target at the start of the current step (linearly interpolated across substeps).
    pub last_smooth_x: f32,
    pub last_smooth_y: f32,
    /// Mass-independent natural angular frequency ω (rad/s).
    pub omega: f32,
    /// Maximum pull acceleration (px/s²), keeping taut pulls against pins/colliders smooth and stable.
    pub max_accel: f32,
    /// `(particle_index, soft_weight, rest_offset_x, rest_offset_y)` captured at grab start so click displacement is 0.
    pub particles: Vec<(usize, f32, f32, f32)>,
    /// Last-step average pull tension in canvas pixels, readable by hosts/state machines.
    pub tension: f32,
}

/// Particle state and the solver's scratch, for one simulation.
#[derive(Clone, Debug, Default)]
pub struct SimState {
    pub x: Vec<f32>,
    pub y: Vec<f32>,
    pub vx: Vec<f32>,
    pub vy: Vec<f32>,
    pub anchor_x: Vec<f32>,
    pub anchor_y: Vec<f32>,
    pub goal_x: Vec<f32>,
    pub goal_y: Vec<f32>,
    pub frame_angle: f32,
    last_frame_angle: f32,
    px: Vec<f32>,
    py: Vec<f32>,
    last_anchor_x: Vec<f32>,
    last_anchor_y: Vec<f32>,
    last_goal_x: Vec<f32>,
    last_goal_y: Vec<f32>,
    step_anchor_x: Vec<f32>,
    step_anchor_y: Vec<f32>,
    step_goal_x: Vec<f32>,
    step_goal_y: Vec<f32>,
    stretch_lambda: Vec<f32>,
    area_lambda: Vec<f32>,
    flip_lambda: Vec<f32>,
    bend_lambda: Vec<f32>,
    weld_lambda: Vec<f32>,
    pin_lambda: Vec<f32>,
    goal_lambda: Vec<f32>,
    rest_length: Vec<f32>,
    rest_area: Vec<f32>,
    rest_inverse: Vec<f32>,
    turn_grad: [f32; 6],
    /// Colliders now and as they were at the last step, interpolated across the substeps.
    pub colliders: Vec<PlacedCollider>,
    last_colliders: Vec<PlacedCollider>,
    step_colliders: Vec<PlacedCollider>,
    pub walls: Vec<PlacedWall>,
    last_walls: Vec<PlacedWall>,
    step_walls: Vec<PlacedWall>,
    /// ArtMesh-as-Collider CCD surfaces (empty unless mesh colliders are attached; zero overhead otherwise).
    pub mesh_colliders: Vec<PlacedMeshCollider>,
    /// Per-particle silhouette edge classification computed on reset: `-1` left edge, `+1` right edge, `0` interior.
    pub side_edge: Vec<i8>,
    /// Maximum collider vertex displacement this step (used for adaptive CCD substepping).
    pub max_collider_disp: f32,
    /// Active interactive MD-style cloth grabs (empty when user is not pulling cloth; zero overhead otherwise).
    pub grabs: Vec<GrabConstraint>,
}

impl SimState {
    pub fn new(sim: &Simulation) -> SimState {
        let n = sim.particles();
        let z = || vec![0.0f32; n];
        SimState {
            x: z(), y: z(), vx: z(), vy: z(), anchor_x: z(), anchor_y: z(), goal_x: z(), goal_y: z(),
            px: z(), py: z(), last_anchor_x: z(), last_anchor_y: z(), last_goal_x: z(), last_goal_y: z(),
            step_anchor_x: z(), step_anchor_y: z(), step_goal_x: z(), step_goal_y: z(),
            stretch_lambda: vec![0.0; sim.stretch_a.len()],
            area_lambda: vec![0.0; sim.tri_a.len()],
            flip_lambda: vec![0.0; sim.tri_a.len()],
            bend_lambda: vec![0.0; sim.bend_t1.len()],
            weld_lambda: vec![0.0; sim.weld_a.len() * 2],
            pin_lambda: vec![0.0; n * 2],
            goal_lambda: vec![0.0; n * 2],
            rest_length: sim.stretch_rest.clone(),
            rest_area: vec![0.0; sim.tri_a.len()],
            rest_inverse: vec![0.0; sim.tri_a.len() * 4],
            ..Default::default()
        }
    }

    /// Every particle at rest on [positions], with anchors and goals there too.
    pub fn reset(&mut self, positions: &[f32]) {
        for i in 0..self.x.len() {
            let (x, y) = (positions[i * 2], positions[i * 2 + 1]);
            self.x[i] = x;
            self.y[i] = y;
            self.vx[i] = 0.0;
            self.vy[i] = 0.0;
            self.anchor_x[i] = x;
            self.anchor_y[i] = y;
            self.goal_x[i] = x;
            self.goal_y[i] = y;
            self.last_anchor_x[i] = x;
            self.last_anchor_y[i] = y;
            self.last_goal_x[i] = x;
            self.last_goal_y[i] = y;
            self.step_goal_x[i] = x;
            self.step_goal_y[i] = y;
        }
        self.frame_angle = 0.0;
        self.last_frame_angle = 0.0;
        self.side_edge.clear();
        self.side_edge.resize(self.x.len(), 0);
    }

    /// Classifies each vertex of simulated cloth into left outer silhouette (`-1`), right outer silhouette (`+1`),
    /// or interior/top/bottom (`0`) using topological boundary edges and outward normals (matches `SimScene.kt` 1:1).
    pub fn classify_silhouette_sides(&mut self, sim: &Simulation) {
        let n = self.x.len();
        self.side_edge.clear();
        self.side_edge.resize(n, 0);
        if n < 3 || sim.tri_a.is_empty() {
            return;
        }
        let mut edge_counts: std::collections::HashMap<(u32, u32), (u32, u32, u32, u32)> =
            std::collections::HashMap::with_capacity(sim.tri_a.len() * 3);
        for t in 0..sim.tri_a.len() {
            let (i0, i1, i2) = (sim.tri_a[t], sim.tri_b[t], sim.tri_c[t]);
            for (u, v, opp) in [(i0, i1, i2), (i1, i2, i0), (i2, i0, i1)] {
                let key = if u < v { (u, v) } else { (v, u) };
                edge_counts
                    .entry(key)
                    .and_modify(|e| e.3 += 1)
                    .or_insert((u, v, opp, 1));
            }
        }
        let mut sum_nx = vec![0.0f32; n];
        let mut sum_ny = vec![0.0f32; n];
        let mut is_boundary = vec![false; n];
        for (_, (u, v, opp, count)) in edge_counts {
            if count != 1 {
                continue;
            }
            let (u, v, opp) = (u as usize, v as usize, opp as usize);
            if u >= n || v >= n || opp >= n {
                continue;
            }
            let (ux, uy) = (self.x[u], self.y[u]);
            let (vx, vy) = (self.x[v], self.y[v]);
            let (ox, oy) = (self.x[opp], self.y[opp]);
            let (ex, ey) = (vx - ux, vy - uy);
            let len = (ex * ex + ey * ey).sqrt();
            if len < 1e-5 {
                continue;
            }
            let (mut nx, mut ny) = (ey / len, -ex / len);
            if (ox - ux) * nx + (oy - uy) * ny > 0.0 {
                nx = -nx;
                ny = -ny;
            }
            sum_nx[u] += nx * len;
            sum_ny[u] += ny * len;
            sum_nx[v] += nx * len;
            sum_ny[v] += ny * len;
            is_boundary[u] = true;
            is_boundary[v] = true;
        }
        for i in 0..n {
            if !is_boundary[i] {
                continue;
            }
            let n_len = (sum_nx[i] * sum_nx[i] + sum_ny[i] * sum_ny[i]).sqrt();
            if n_len < 1e-5 {
                continue;
            }
            let nx = sum_nx[i] / n_len;
            if nx < -0.35 {
                self.side_edge[i] = -1;
            } else if nx > 0.35 {
                self.side_edge[i] = 1;
            }
        }
    }

    /// Takes the current anchors, goals and colliders as the last step's.
    pub fn settle(&mut self) {
        self.last_anchor_x.copy_from_slice(&self.anchor_x);
        self.last_anchor_y.copy_from_slice(&self.anchor_y);
        self.last_goal_x.copy_from_slice(&self.goal_x);
        self.last_goal_y.copy_from_slice(&self.goal_y);
        self.last_frame_angle = self.frame_angle;
        self.last_colliders.clone_from(&self.colliders);
        self.last_walls.clone_from(&self.walls);
    }
}

pub struct Solver<'a> {
    pub sim: &'a Simulation,
    pub state: &'a mut SimState,
    /// The wind this step: the scene's own plus whatever the host adds.
    pub wind: [f32; 2],
}

impl Solver<'_> {
    fn kinematic(&self, i: usize) -> bool {
        self.sim.pin_weight[i] >= 0.999 || self.sim.inv_mass[i] == 0.0
    }

    fn mobility(&self, i: usize) -> f32 {
        if self.kinematic(i) { 0.0 } else { self.sim.inv_mass[i] }
    }

    /// Advances one step of [dt] seconds.
    pub fn step(&mut self, dt: f32) {
        let base_substeps = self.sim.substeps.max(1);
        let has_mesh_colliders = !self.state.mesh_colliders.is_empty();
        // Adaptive CCD substepping: only kicks in when ArtMesh colliders are active and high-speed
        // motion would otherwise exceed safe displacement per substep (guarantees 0 tunneling at any FPS).
        let substeps = if has_mesh_colliders {
            let mut max_disp = self.state.max_collider_disp;
            for i in 0..self.state.x.len() {
                let d = (self.state.vx[i] * self.state.vx[i] + self.state.vy[i] * self.state.vy[i]).sqrt() * dt;
                if d > max_disp {
                    max_disp = d;
                }
            }
            let needed = (max_disp / 4.0).ceil() as u32;
            needed.clamp(base_substeps, 32)
        } else {
            base_substeps
        };
        let h = dt / substeps as f32;
        let n = self.state.x.len();
        // Advance each active grab's smoothed target once per step (speed-capped + exponential filter),
        // then linearly interpolate `last_smooth -> smooth` across substeps just like anchors & colliders.
        for grab in &mut self.state.grabs {
            grab.last_smooth_x = grab.smooth_x;
            grab.last_smooth_y = grab.smooth_y;
            let alpha = 1.0 - exp(-dt / 0.024);
            let mut dx = (grab.target_x - grab.smooth_x) * alpha;
            let mut dy = (grab.target_y - grab.smooth_y) * alpha;
            let max_step = 1400.0 * dt;
            let d = sqrt(dx * dx + dy * dy);
            if d > max_step && d > 1e-6 {
                let scale = max_step / d;
                dx *= scale;
                dy *= scale;
            }
            grab.smooth_x += dx;
            grab.smooth_y += dy;
        }
        for sub in 1..=substeps {
            let t0 = (sub - 1) as f32 / substeps as f32;
            let t = sub as f32 / substeps as f32;
            let s = &mut *self.state;
            for i in 0..n {
                s.step_anchor_x[i] = s.last_anchor_x[i] + (s.anchor_x[i] - s.last_anchor_x[i]) * t;
                s.step_anchor_y[i] = s.last_anchor_y[i] + (s.anchor_y[i] - s.last_anchor_y[i]) * t;
                s.step_goal_x[i] = s.last_goal_x[i] + (s.goal_x[i] - s.last_goal_x[i]) * t;
                s.step_goal_y[i] = s.last_goal_y[i] + (s.goal_y[i] - s.last_goal_y[i]) * t;
            }
            s.step_colliders.clear();
            for (k, c) in s.colliders.iter().enumerate() {
                let placed = s.last_colliders.get(k).map_or(*c, |last| PlacedCollider::lerp(last, c, t));
                s.step_colliders.push(placed);
            }
            s.step_walls.clear();
            for (k, w) in s.walls.iter().enumerate() {
                let placed = s.last_walls.get(k).map_or_else(|| w.clone(), |last| PlacedWall::lerp(last, w, t));
                s.step_walls.push(placed);
            }
            if has_mesh_colliders {
                for mc in &mut s.mesh_colliders {
                    mc.prepare_substep(t0, t);
                }
            }
            let angle = s.last_frame_angle + (s.frame_angle - s.last_frame_angle) * t;
            let reverse = sub % 2 == 0;
            self.measure_rest();
            self.integrate(h);
            let s = &mut *self.state;
            for v in [&mut s.stretch_lambda, &mut s.area_lambda, &mut s.flip_lambda, &mut s.bend_lambda, &mut s.weld_lambda, &mut s.pin_lambda, &mut s.goal_lambda] {
                v.fill(0.0);
            }
            self.solve_pins(h);
            if !self.state.grabs.is_empty() {
                self.solve_grabs(h, t, dt);
            }
            self.solve_distances(h, reverse);
            self.solve_triangles(h, reverse);
            self.solve_bends(h, reverse);
            self.solve_welds(h, reverse);
            self.solve_goals(h, angle);
            self.solve_collisions(angle);
            if has_mesh_colliders {
                self.solve_mesh_collisions();
            }
            self.solve_long_range(reverse);
            self.state.stretch_lambda.fill(0.0);
            self.solve_distances(h, !reverse);
            if has_mesh_colliders || !self.state.step_colliders.is_empty() || !self.state.step_walls.is_empty() {
                // Final post-distance projection so stretch passes cannot push particles inside a collider.
                self.solve_collisions(angle);
                if has_mesh_colliders {
                    self.solve_mesh_collisions();
                }
            }
            self.update_velocities(h);
        }
        self.state.settle();
    }

    /// Backward-Euler critically-damped mass-independent XPBD grab projection.
    ///
    /// Solves `ẍ + 2 ζ ω (ẋ - v_t) + ω² (x - x_t) = 0` implicitly per substep (`ζ = 1.05`, slightly
    /// overdamped for zero ringing). Because `(ω h)²`, `2 ζ ω h`, and the velocity cap all scale with
    /// substep `h` and cancel particle mass `inv_mass`, grabbing feels identically silky at any mesh
    /// density, FPS, or adaptive-CCD substep count, with zero jump on click (`offset = pos - origin`).
    fn solve_grabs(&mut self, h: f32, t: f32, dt: f32) {
        let inv_dt = 1.0 / dt.max(1e-5);
        let sim = self.sim;
        let s = &mut *self.state;
        for grab in &mut s.grabs {
            let tx_base = grab.last_smooth_x + (grab.smooth_x - grab.last_smooth_x) * t;
            let ty_base = grab.last_smooth_y + (grab.smooth_y - grab.last_smooth_y) * t;
            let vtx = (grab.smooth_x - grab.last_smooth_x) * inv_dt;
            let vty = (grab.smooth_y - grab.last_smooth_y) * inv_dt;
            let max_corr = 950.0 * h;
            let mut sum_tension = 0.0f32;
            let mut count = 0u32;
            for &(i, weight, off_x, off_y) in &grab.particles {
                if i >= s.x.len() || sim.pin_weight[i] >= 0.999 || sim.inv_mass[i] == 0.0 {
                    continue;
                }
                let eff_w = (weight * (1.0 - sim.pin_weight[i])).clamp(0.0, 1.0);
                if eff_w < 1e-4 {
                    continue;
                }
                let tx = tx_base + off_x;
                let ty = ty_base + off_y;
                let ex = tx - s.x[i];
                let ey = ty - s.y[i];
                let dist = sqrt(ex * ex + ey * ey);

                let omega = grab.omega * sqrt(eff_w);
                let wh = omega * h;
                let wh2 = wh * wh;
                let damp = 2.1 * wh; // ζ = 1.05 -> critically/slightly overdamped, zero oscillation
                let denom = 1.0 + damp + wh2;

                // Acceleration-clamped spring pull so dragging far past waist pins stays smooth & taut.
                let max_err = grab.max_accel / (omega * omega).max(1.0);
                let (cex, cey) = if dist > max_err && dist > 1e-6 {
                    let scale = max_err / dist;
                    (ex * scale, ey * scale)
                } else {
                    (ex, ey)
                };

                // Implicit velocity matching: damps particle velocity relative to the smoothed handle.
                let rvx = vtx * h - (s.x[i] - s.px[i]);
                let rvy = vty * h - (s.y[i] - s.py[i]);

                let mut corr_x = (wh2 * cex + damp * rvx) / denom;
                let mut corr_y = (wh2 * cey + damp * rvy) / denom;
                let corr_len = sqrt(corr_x * corr_x + corr_y * corr_y);
                if corr_len > max_corr && corr_len > 1e-6 {
                    let scale = max_corr / corr_len;
                    corr_x *= scale;
                    corr_y *= scale;
                }
                s.x[i] += corr_x;
                s.y[i] += corr_y;
                sum_tension += dist * eff_w;
                count += 1;
            }
            grab.tension = if count > 0 { sum_tension / count as f32 } else { 0.0 };
        }
    }

    /// Continuous collision detection against all active ArtMesh colliders (supporting both 2.5D layered
    /// side-envelope mode for skirt-over-legs and full exclusion mode).
    fn solve_mesh_collisions(&mut self) {
        let sim = self.sim;
        let s = &mut *self.state;
        for i in 0..s.x.len() {
            if sim.pin_weight[i] >= 0.999 || sim.inv_mass[i] == 0.0 {
                continue;
            }
            let kind = sim.coll_kind.get(i).copied().unwrap_or(COLL_AUTO);
            let p_weight = if kind == COLL_AUTO { 1.0 } else { sim.coll_weight.get(i).copied().unwrap_or(1.0).clamp(0.0, 1.0) };
            if kind == COLL_NONE || kind == COLL_DIRECTED || p_weight <= 1e-4 {
                continue;
            }
            let (px0, py0) = (s.px[i], s.py[i]);
            let mut x = s.x[i];
            let mut y = s.y[i];
            let mut bounce_x = 0.0f32;
            let mut bounce_y = 0.0f32;
            let mut hit = false;
            for mc in &s.mesh_colliders {
                let mut tx = x;
                let mut ty = y;
                let (collided, bx, by) = if mc.inside {
                    mc.resolve_contain(px0, py0, &mut tx, &mut ty)
                } else if kind == COLL_SOLID {
                    mc.resolve_particle_ex(px0, py0, &mut tx, &mut ty)
                } else {
                    match mc.mode {
                        crate::mesh_collider::MeshColliderMode::SideEnvelope => (false, 0.0, 0.0),
                        crate::mesh_collider::MeshColliderMode::OneWayFloor => mc.resolve_one_way_floor(px0, py0, &mut tx, &mut ty),
                        crate::mesh_collider::MeshColliderMode::Contain => mc.resolve_contain(px0, py0, &mut tx, &mut ty),
                        crate::mesh_collider::MeshColliderMode::ForceField => (mc.resolve_force_field(px0, py0, &mut tx, &mut ty), 0.0, 0.0),
                        crate::mesh_collider::MeshColliderMode::Exclude => mc.resolve_particle_ex(px0, py0, &mut tx, &mut ty),
                    }
                };
                if collided {
                    x += (tx - x) * p_weight;
                    y += (ty - y) * p_weight;
                    hit = true;
                    bounce_x += bx * p_weight;
                    bounce_y += by * p_weight;
                }
            }
            if hit {
                s.x[i] = x;
                s.y[i] = y;
                s.px[i] += bounce_x;
                s.py[i] += bounce_y;
            }
        }
    }

    fn measure_rest(&mut self) {
        let (sim, s) = (self.sim, &mut *self.state);
        for k in 0..sim.stretch_a.len() {
            let (a, b) = (sim.stretch_a[k] as usize, sim.stretch_b[k] as usize);
            let dx = s.step_goal_x[a] - s.step_goal_x[b];
            let dy = s.step_goal_y[a] - s.step_goal_y[b];
            s.rest_length[k] = sim.stretch_rest[k].max(sqrt(dx * dx + dy * dy));
        }
        for k in 0..sim.tri_a.len() {
            let (a, b, c) = (sim.tri_a[k] as usize, sim.tri_b[k] as usize, sim.tri_c[k] as usize);
            let m00 = s.step_goal_x[b] - s.step_goal_x[a];
            let m01 = s.step_goal_x[c] - s.step_goal_x[a];
            let m10 = s.step_goal_y[b] - s.step_goal_y[a];
            let m11 = s.step_goal_y[c] - s.step_goal_y[a];
            let det = m00 * m11 - m01 * m10;
            s.rest_area[k] = det / 2.0;
            let o = k * 4;
            if det * det < 1e-12 {
                s.rest_inverse[o..o + 4].fill(0.0);
                continue;
            }
            s.rest_inverse[o] = m11 / det;
            s.rest_inverse[o + 1] = -m01 / det;
            s.rest_inverse[o + 2] = -m10 / det;
            s.rest_inverse[o + 3] = m00 / det;
        }
    }

    fn integrate(&mut self, h: f32) {
        let sim = self.sim;
        for i in 0..self.state.x.len() {
            let kinematic = self.kinematic(i);
            let s = &mut *self.state;
            s.px[i] = s.x[i];
            s.py[i] = s.y[i];
            if kinematic {
                s.x[i] = s.step_anchor_x[i];
                s.y[i] = s.step_anchor_y[i];
                continue;
            }
            let decay = exp(-sim.damping[i] * h);
            let wx = (self.wind[0] * sim.wind_factor[i]).clamp(-3500.0, 3500.0);
            let wy = (self.wind[1] * sim.wind_factor[i]).clamp(-3500.0, 3500.0);
            s.vx[i] = ((s.vx[i] + (sim.gravity[0] + wx) * h) * decay).clamp(-1800.0, 1800.0);
            s.vy[i] = ((s.vy[i] + (sim.gravity[1] + wy) * h) * decay).clamp(-1800.0, 1800.0);
            s.x[i] += s.vx[i] * h;
            s.y[i] += s.vy[i] * h;
        }
    }

    fn solve_distances(&mut self, h: f32, reverse: bool) {
        let sim = self.sim;
        let h2 = h * h;
        let count = sim.stretch_a.len();
        for step in 0..count {
            let k = if reverse { count - 1 - step } else { step };
            let (a, b) = (sim.stretch_a[k] as usize, sim.stretch_b[k] as usize);
            let (wa, wb) = (self.mobility(a), self.mobility(b));
            let w = wa + wb;
            if w == 0.0 {
                continue;
            }
            let s = &mut *self.state;
            let dx = s.x[a] - s.x[b];
            let dy = s.y[a] - s.y[b];
            let length = sqrt(dx * dx + dy * dy);
            if length < 1e-9 {
                continue;
            }
            let constraint = length - s.rest_length[k];
            let alpha = (if constraint < 0.0 { sim.compression_compliance[k] } else { sim.stretch_compliance[k] }) / h2;
            let delta = (-constraint - alpha * s.stretch_lambda[k]) / (w + alpha);
            s.stretch_lambda[k] += delta;
            let (nx, ny) = (dx / length, dy / length);
            s.x[a] += wa * delta * nx;
            s.y[a] += wa * delta * ny;
            s.x[b] -= wb * delta * nx;
            s.y[b] -= wb * delta * ny;
        }
    }

    fn solve_triangles(&mut self, h: f32, reverse: bool) {
        let sim = self.sim;
        let h2 = h * h;
        let count = sim.tri_a.len();
        for step in 0..count {
            let k = if reverse { count - 1 - step } else { step };
            let rest = self.state.rest_area[k];
            if rest * rest < 1e-8 {
                continue;
            }
            let sign = if rest > 0.0 { 1.0 } else { -1.0 };
            let (a, b, c) = (sim.tri_a[k] as usize, sim.tri_b[k] as usize, sim.tri_c[k] as usize);
            let (wa, wb, wc) = (self.mobility(a), self.mobility(b), self.mobility(c));
            if wa + wb + wc == 0.0 {
                continue;
            }
            let compliance = sim.area_compliance[k];
            if !none(compliance) {
                self.area(k, [a, b, c], [wa, wb, wc], sign, rest.abs(), compliance / h2, false);
            }
            self.area(k, [a, b, c], [wa, wb, wc], sign, rest.abs() * MIN_AREA, 0.0, true);
        }
    }

    /// Pulls triangle [k]'s signed area toward [target]; [unilateral] only pushes it up to it (the flip guard).
    #[allow(clippy::too_many_arguments)]
    fn area(&mut self, k: usize, [a, b, c]: [usize; 3], [wa, wb, wc]: [f32; 3], sign: f32, target: f32, alpha: f32, unilateral: bool) {
        let s = &mut *self.state;
        let (xa, ya, xb, yb, xc, yc) = (s.x[a], s.y[a], s.x[b], s.y[b], s.x[c], s.y[c]);
        let value = sign * ((xb - xa) * (yc - ya) - (xc - xa) * (yb - ya)) / 2.0;
        let constraint = value - target;
        if unilateral && constraint >= 0.0 {
            return;
        }
        let (gax, gay) = (sign * (yb - yc) / 2.0, sign * (xc - xb) / 2.0);
        let (gbx, gby) = (sign * (yc - ya) / 2.0, sign * (xa - xc) / 2.0);
        let (gcx, gcy) = (sign * (ya - yb) / 2.0, sign * (xb - xa) / 2.0);
        let w = wa * (gax * gax + gay * gay) + wb * (gbx * gbx + gby * gby) + wc * (gcx * gcx + gcy * gcy);
        if w < 1e-12 {
            return;
        }
        let lambda = if unilateral { &mut s.flip_lambda } else { &mut s.area_lambda };
        let delta = (-constraint - alpha * lambda[k]) / (w + alpha);
        lambda[k] += delta;
        s.x[a] += wa * delta * gax;
        s.y[a] += wa * delta * gay;
        s.x[b] += wb * delta * gbx;
        s.y[b] += wb * delta * gby;
        s.x[c] += wc * delta * gcx;
        s.y[c] += wc * delta * gcy;
    }

    /// How far triangle [k] has turned from rest as an unnormalized (cos, sin), with the gradient of its angle over
    /// corners a, b, c in `turn_grad`; None without a rest shape.
    fn turn(&mut self, k: usize) -> Option<(f32, f32)> {
        let sim = self.sim;
        let s = &mut *self.state;
        let o = k * 4;
        let (p, q, r, t) = (s.rest_inverse[o], s.rest_inverse[o + 1], s.rest_inverse[o + 2], s.rest_inverse[o + 3]);
        if p == 0.0 && q == 0.0 && r == 0.0 && t == 0.0 {
            return None;
        }
        let (a, b, c) = (sim.tri_a[k] as usize, sim.tri_b[k] as usize, sim.tri_c[k] as usize);
        let (e1x, e1y) = (s.x[b] - s.x[a], s.y[b] - s.y[a]);
        let (e2x, e2y) = (s.x[c] - s.x[a], s.y[c] - s.y[a]);
        let cs = e1x * p + e2x * r + e1y * q + e2y * t;
        let sn = e1y * p + e2y * r - e1x * q - e2x * t;
        let norm = cs * cs + sn * sn;
        if norm < 1e-12 {
            return None;
        }
        let (bx, by) = ((cs * -q - sn * p) / norm, (cs * p - sn * q) / norm);
        let (cx, cy) = ((cs * -t - sn * r) / norm, (cs * r - sn * t) / norm);
        s.turn_grad = [-(bx + cx), -(by + cy), bx, by, cx, cy];
        Some((cs, sn))
    }

    fn solve_bends(&mut self, h: f32, reverse: bool) {
        let sim = self.sim;
        let h2 = h * h;
        let count = sim.bend_t1.len();
        let (mut index, mut gx, mut gy) = ([0usize; 6], [0.0f32; 6], [0.0f32; 6]);
        for step in 0..count {
            let k = if reverse { count - 1 - step } else { step };
            let (t1, t2) = (sim.bend_t1[k] as usize, sim.bend_t2[k] as usize);
            let mut n = 0;
            let mut add = |i: usize, x: f32, y: f32, n: &mut usize| {
                for j in 0..*n {
                    if index[j] == i {
                        gx[j] += x;
                        gy[j] += y;
                        return;
                    }
                }
                index[*n] = i;
                gx[*n] = x;
                gy[*n] = y;
                *n += 1;
            };
            let Some((c1, s1)) = self.turn(t1) else {
                continue;
            };
            let g = self.state.turn_grad;
            add(sim.tri_a[t1] as usize, g[0], g[1], &mut n);
            add(sim.tri_b[t1] as usize, g[2], g[3], &mut n);
            add(sim.tri_c[t1] as usize, g[4], g[5], &mut n);
            let Some((c2, s2)) = self.turn(t2) else {
                continue;
            };
            let g = self.state.turn_grad;
            add(sim.tri_a[t2] as usize, -g[0], -g[1], &mut n);
            add(sim.tri_b[t2] as usize, -g[2], -g[3], &mut n);
            add(sim.tri_c[t2] as usize, -g[4], -g[5], &mut n);
            // The first rotation less the second, within ±π: one atan2 of the two (cos, sin) pairs' product.
            let constraint = fast_atan2(s1 * c2 - c1 * s2, c1 * c2 + s1 * s2);
            let mut w = 0.0f32;
            for j in 0..n {
                w += self.mobility(index[j]) * (gx[j] * gx[j] + gy[j] * gy[j]);
            }
            if w < 1e-12 {
                continue;
            }
            let alpha = sim.bend_compliance[k] / h2;
            let s = &mut *self.state;
            let delta = (-constraint - alpha * s.bend_lambda[k]) / (w + alpha);
            s.bend_lambda[k] += delta;
            for j in 0..n {
                let i = index[j];
                let wi = if sim.pin_weight[i] >= 0.999 || sim.inv_mass[i] == 0.0 { 0.0 } else { sim.inv_mass[i] };
                let s = &mut *self.state;
                s.x[i] += wi * delta * gx[j];
                s.y[i] += wi * delta * gy[j];
            }
        }
    }

    fn solve_welds(&mut self, h: f32, reverse: bool) {
        let sim = self.sim;
        let h2 = h * h;
        let count = sim.weld_a.len();
        for step in 0..count {
            let k = if reverse { count - 1 - step } else { step };
            let (a, b) = (sim.weld_a[k] as usize, sim.weld_b[k] as usize);
            let wa = self.mobility(a) * sim.weld_weight_a[k];
            let wb = self.mobility(b) * sim.weld_weight_b[k];
            let w = wa + wb;
            if w == 0.0 {
                continue;
            }
            let alpha = sim.weld_compliance[k] / h2;
            let s = &mut *self.state;
            for axis in 0..2 {
                let offset = if axis == 0 { s.x[a] - s.x[b] } else { s.y[a] - s.y[b] };
                let slot = k * 2 + axis;
                let delta = (-offset - alpha * s.weld_lambda[slot]) / (w + alpha);
                s.weld_lambda[slot] += delta;
                if axis == 0 {
                    s.x[a] += wa * delta;
                    s.x[b] -= wb * delta;
                } else {
                    s.y[a] += wa * delta;
                    s.y[b] -= wb * delta;
                }
            }
        }
    }

    fn solve_pins(&mut self, h: f32) {
        let sim = self.sim;
        let h2 = h * h;
        for i in 0..self.state.x.len() {
            let weight = sim.pin_weight[i];
            if weight <= 0.0 || self.kinematic(i) {
                continue;
            }
            let compliance = sim.pin_compliance * (1.0 - weight) / weight * sim.inv_mass[i];
            let (tx, ty) = (self.state.step_anchor_x[i], self.state.step_anchor_y[i]);
            self.attach(i, tx, ty, compliance / h2, false);
        }
    }

    fn solve_goals(&mut self, h: f32, angle: f32) {
        let sim = self.sim;
        let h2 = h * h;
        let (cos_a, sin_a) = (cos(angle), sin(angle));
        for i in 0..self.state.x.len() {
            let compliance = sim.goal_compliance[i];
            if none(compliance) || self.kinematic(i) {
                continue;
            }
            let ox = sim.goal_offset_x[i] * cos_a - sim.goal_offset_y[i] * sin_a;
            let oy = sim.goal_offset_x[i] * sin_a + sim.goal_offset_y[i] * cos_a;
            let (tx, ty) = (self.state.step_goal_x[i] + ox, self.state.step_goal_y[i] + oy);
            self.attach(i, tx, ty, compliance / h2, true);
        }
    }

    /// A zero-length spring from particle [i] to a moving point, one XPBD update per axis.
    fn attach(&mut self, i: usize, tx: f32, ty: f32, alpha: f32, goal: bool) {
        let w = self.sim.inv_mass[i];
        if w == 0.0 {
            return;
        }
        let s = &mut *self.state;
        let lambda = if goal { &mut s.goal_lambda } else { &mut s.pin_lambda };
        let dx = (-(s.x[i] - tx) - alpha * lambda[i * 2]) / (w + alpha);
        lambda[i * 2] += dx;
        s.x[i] += w * dx;
        let dy = (-(s.y[i] - ty) - alpha * lambda[i * 2 + 1]) / (w + alpha);
        lambda[i * 2 + 1] += dy;
        s.y[i] += w * dy;
    }

    /// Resolves all active capsule & ArtMesh colliders across all three modes (1:1 parity with `XpbdSolver.kt`):
    /// - `COLLIDER_MODE_EXCLUDE`: full 2D solid with swept segment CCD (zero tunneling).
    /// - `COLLIDER_MODE_SIDE_ENVELOPE`: unified multi-collider 2.5D layered cloth-over-body envelope
    ///   (combines all active SideEnvelope capsules & meshes at height `y` into `[env_left, env_right]`).
    /// - `COLLIDER_MODE_ONE_WAY_FLOOR`: top-contour support shelf.
    fn solve_collisions(&mut self, frame_angle: f32) {
        if self.state.step_colliders.is_empty() && self.state.mesh_colliders.is_empty() && self.state.step_walls.is_empty() {
            return;
        }
        let cos_f = cos(frame_angle);
        let sin_f = sin(frame_angle);
        let has_side_envelope = self.state.step_colliders.iter().any(|c| c.mode == COLLIDER_MODE_SIDE_ENVELOPE)
            || self.state.mesh_colliders.iter().any(|m| m.mode == crate::mesh_collider::MeshColliderMode::SideEnvelope);

        for i in 0..self.state.x.len() {
            if self.kinematic(i) {
                continue;
            }
            let kind = self.sim.coll_kind.get(i).copied().unwrap_or(COLL_AUTO);
            let p_weight = if kind == COLL_AUTO { 1.0 } else { self.sim.coll_weight.get(i).copied().unwrap_or(1.0).clamp(0.0, 1.0) };
            if kind == COLL_NONE || p_weight <= 1e-4 {
                continue;
            }
            let s = &mut *self.state;
            let (px0, py0) = (s.px[i], s.py[i]);

            // Artist-painted DIRECTED keep-out edge: push particle beyond all active capsules, ArtMeshes & walls along rotated (dx, dy).
            if kind == COLL_DIRECTED {
                let rdx = self.sim.coll_dir_x.get(i).copied().unwrap_or(0.0);
                let rdy = self.sim.coll_dir_y.get(i).copied().unwrap_or(0.0);
                let nx = rdx * cos_f - rdy * sin_f;
                let ny = rdx * sin_f + rdy * cos_f;
                let n_len = sqrt(nx * nx + ny * ny);
                if n_len > 1e-5 {
                    let (ux, uy) = (nx / n_len, ny / n_len);
                    let (tx, ty) = (uy, -ux);
                    let u1 = s.x[i] * tx + s.y[i] * ty;
                    let v1 = s.x[i] * ux + s.y[i] * uy;
                    let u0 = px0 * tx + py0 * ty;
                    let v0 = px0 * ux + py0 * uy;
                    let mut max_v = f32::NEG_INFINITY;
                    let mut max_friction = 0.0f32;
                    let mut max_stiff = 0.0f32;
                    let mut max_rest = 0.0f32;
                    let mut hit_any = false;
                    for c in &s.step_colliders {
                        if in_open_arc(ux, uy, c.open_arc_start, c.open_arc_sweep) {
                            continue;
                        }
                        let rot = PlacedCollider {
                            a: [c.a[0] * tx + c.a[1] * ty, c.a[0] * ux + c.a[1] * uy],
                            b: [c.b[0] * tx + c.b[1] * ty, c.b[0] * ux + c.b[1] * uy],
                            ..*c
                        };
                        if let Some(top_v) = capsule_top_y(&rot, u1) {
                            if top_v > max_v { max_v = top_v; }
                            max_friction = max_friction.max(c.friction);
                            max_stiff = max_stiff.max(c.stiffness);
                            max_rest = max_rest.max(c.restitution);
                            hit_any = true;
                        }
                    }
                    for mc in &s.mesh_colliders {
                        if let Some(top_v) = mc.directional_max_v(tx, ty, ux, uy, u1) {
                            if top_v > max_v { max_v = top_v; }
                            max_friction = max_friction.max(mc.friction);
                            max_stiff = max_stiff.max(mc.stiffness);
                            max_rest = max_rest.max(mc.restitution);
                            hit_any = true;
                        }
                    }
                    for w in &s.step_walls {
                        for k in 0..w.segment_count() {
                            if w.open_segments.get(k).copied().unwrap_or(false) { continue; }
                            let (ax, ay) = (w.points[k * 2], w.points[k * 2 + 1]);
                            let (bx, by) = (w.points[(k + 1) * 2], w.points[(k + 1) * 2 + 1]);
                            let (au, av) = (ax * tx + ay * ty, ax * ux + ay * uy);
                            let (bu, bv) = (bx * tx + by * ty, bx * ux + by * uy);
                            if (au <= u1 && bu >= u1) || (bu <= u1 && au >= u1) {
                                let du = bu - au;
                                let iv = if du.abs() > 1e-6 { av + (u1 - au) * (bv - av) / du } else { av.max(bv) };
                                if iv > max_v { max_v = iv; }
                                max_friction = max_friction.max(w.friction);
                                max_stiff = max_stiff.max(w.stiffness);
                                max_rest = max_rest.max(w.restitution);
                                hit_any = true;
                            }
                        }
                    }
                    if hit_any && v1 < max_v {
                        let stiff = (max_stiff.clamp(0.05, 1.0) * p_weight).clamp(0.05, 1.0);
                        let vn = v1 - v0;
                        let v_new = v1 + (max_v - v1) * stiff;
                        let u_new = if max_friction > 0.0 { u0 + (u1 - u0) * (1.0 - max_friction) } else { u1 };
                        s.x[i] = u_new * tx + v_new * ux;
                        s.y[i] = u_new * ty + v_new * uy;
                        if max_rest > 0.0 && vn < 0.0 {
                            s.px[i] += ux * vn * max_rest;
                            s.py[i] += uy * vn * max_rest;
                        }
                    }
                }
                continue;
            }

            // 1. Legacy automatic 2.5D SideEnvelope pass for left/right silhouette edges.
            let side = s.side_edge.get(i).copied().unwrap_or(0);
            if kind == COLL_AUTO && has_side_envelope && side != 0 {
                let py = s.y[i];
                let mut env_left = f32::INFINITY;
                let mut env_right = f32::NEG_INFINITY;
                let mut max_friction = 0.0f32;
                let mut max_stiffness = 0.0f32;
                let mut hit_any = false;
                for c in &s.step_colliders {
                    if c.mode != COLLIDER_MODE_SIDE_ENVELOPE {
                        continue;
                    }
                    if let Some((l, r)) = capsule_horizontal_span(c, py) {
                        env_left = env_left.min(l);
                        env_right = env_right.max(r);
                        max_friction = max_friction.max(c.friction);
                        max_stiffness = max_stiffness.max(c.stiffness);
                        hit_any = true;
                    }
                }
                for mc in &s.mesh_colliders {
                    if mc.mode != crate::mesh_collider::MeshColliderMode::SideEnvelope {
                        continue;
                    }
                    if let Some((l, r)) = mc.horizontal_span(py) {
                        env_left = env_left.min(l);
                        env_right = env_right.max(r);
                        max_friction = max_friction.max(mc.friction);
                        max_stiffness = max_stiffness.max(mc.stiffness);
                        hit_any = true;
                    }
                }
                if hit_any {
                    let stiff = max_stiffness.clamp(0.05, 1.0);
                    if side < 0 {
                        if s.x[i] > env_left {
                            s.x[i] += (env_left - s.x[i]) * stiff;
                            if max_friction > 0.0 {
                                s.y[i] = py0 + (s.y[i] - py0) * (1.0 - max_friction);
                            }
                        }
                    } else if s.x[i] < env_right {
                        s.x[i] += (env_right - s.x[i]) * stiff;
                        if max_friction > 0.0 {
                            s.y[i] = py0 + (s.y[i] - py0) * (1.0 - max_friction);
                        }
                    }
                }
            }

            // 2. Per-capsule Exclude / Directional OneWay / Contain / ForceField passes (with openArc & inside support).
            for c in &s.step_colliders {
                let stiff = (c.stiffness.clamp(0.05, 1.0) * p_weight).clamp(0.05, 1.0);
                let effective_mode = if c.inside {
                    COLLIDER_MODE_CONTAIN
                } else if kind == COLL_SOLID {
                    COLLIDER_MODE_EXCLUDE
                } else {
                    c.mode
                };
                match effective_mode {
                    COLLIDER_MODE_SIDE_ENVELOPE => continue,
                    COLLIDER_MODE_ONE_WAY_FLOOR => {
                        let rad = (c.normal_angle as f64).to_radians();
                        let (nx, ny) = (rad.cos() as f32, rad.sin() as f32);
                        let (tx, ty) = (ny, -nx);
                        let rot = if (c.normal_angle - 90.0).abs() < 1e-3 {
                            *c
                        } else {
                            PlacedCollider {
                                a: [c.a[0] * tx + c.a[1] * ty, c.a[0] * nx + c.a[1] * ny],
                                b: [c.b[0] * tx + c.b[1] * ty, c.b[0] * nx + c.b[1] * ny],
                                ..*c
                            }
                        };
                        let u0 = px0 * tx + py0 * ty;
                        let v0 = px0 * nx + py0 * ny;
                        let u1 = s.x[i] * tx + s.y[i] * ty;
                        let v1 = s.x[i] * nx + s.y[i] * ny;
                        if let Some(top_v) = capsule_top_y(&rot, u1) {
                            if v0 >= top_v - 8.0 && v1 < top_v {
                                let vn = v1 - v0;
                                let v_new = v1 + (top_v - v1) * stiff;
                                let u_new = if c.friction > 0.0 { u0 + (u1 - u0) * (1.0 - c.friction) } else { u1 };
                                s.x[i] = u_new * tx + v_new * nx;
                                s.y[i] = u_new * ty + v_new * ny;
                                if c.restitution > 0.0 && vn < 0.0 {
                                    s.px[i] += nx * vn * c.restitution;
                                    s.py[i] += ny * vn * c.restitution;
                                }
                            }
                        }
                    }
                    COLLIDER_MODE_CONTAIN => {
                        let (ax, ay, bx, by) = (c.a[0], c.a[1], c.b[0], c.b[1]);
                        let (ex, ey) = (bx - ax, by - ay);
                        let length2 = ex * ex + ey * ey;
                        let t_cap = if length2 > 1e-12 { (((s.x[i] - ax) * ex + (s.y[i] - ay) * ey) / length2).clamp(0.0, 1.0) } else { 0.0 };
                        let (cx, cy) = (ax + ex * t_cap, ay + ey * t_cap);
                        let radius = c.radius_a + (c.radius_b - c.radius_a) * t_cap;
                        let (dx, dy) = (s.x[i] - cx, s.y[i] - cy);
                        let distance = sqrt(dx * dx + dy * dy);
                        if distance <= radius || distance <= 1e-6 {
                            continue;
                        }
                        let (out_nx, out_ny) = (dx / distance, dy / distance);
                        if in_open_arc(out_nx, out_ny, c.open_arc_start, c.open_arc_sweep) {
                            continue;
                        }
                        let (nx, ny) = (-out_nx, -out_ny);
                        let vn = (s.x[i] - px0) * nx + (s.y[i] - py0) * ny;
                        let target_x = cx + out_nx * radius;
                        let target_y = cy + out_ny * radius;
                        s.x[i] += (target_x - s.x[i]) * stiff;
                        s.y[i] += (target_y - s.y[i]) * stiff;
                        if c.friction > 0.0 {
                            let (mx, my) = (s.x[i] - px0, s.y[i] - py0);
                            let along = mx * -ny + my * nx;
                            s.x[i] -= -ny * along * c.friction;
                            s.y[i] -= nx * along * c.friction;
                        }
                        if c.restitution > 0.0 && vn < 0.0 {
                            s.px[i] += nx * vn * c.restitution;
                            s.py[i] += ny * vn * c.restitution;
                        }
                    }
                    COLLIDER_MODE_FORCE_FIELD => {
                        let (ax, ay, bx, by) = (c.a[0], c.a[1], c.b[0], c.b[1]);
                        let (ex, ey) = (bx - ax, by - ay);
                        let length2 = ex * ex + ey * ey;
                        let t_cap = if length2 > 1e-12 { (((s.x[i] - ax) * ex + (s.y[i] - ay) * ey) / length2).clamp(0.0, 1.0) } else { 0.0 };
                        let (cx, cy) = (ax + ex * t_cap, ay + ey * t_cap);
                        let radius = c.radius_a + (c.radius_b - c.radius_a) * t_cap;
                        let outer_r = radius * 1.45;
                        let (dx, dy) = (s.x[i] - cx, s.y[i] - cy);
                        let distance = sqrt(dx * dx + dy * dy);
                        if distance >= outer_r {
                            continue;
                        }
                        let (nx, ny) = if distance > 1e-6 { (dx / distance, dy / distance) } else { (0.0, 1.0) };
                        if in_open_arc(nx, ny, c.open_arc_start, c.open_arc_sweep) {
                            continue;
                        }
                        let falloff = (1.0 - distance / outer_r).clamp(0.0, 1.0);
                        let push = (outer_r - distance) * falloff * stiff * 0.45;
                        s.x[i] += nx * push;
                        s.y[i] += ny * push;
                        if c.friction > 0.0 {
                            let damp = c.friction * falloff * 0.5;
                            let (mx, my) = (s.x[i] - px0, s.y[i] - py0);
                            let along = mx * -ny + my * nx;
                            s.x[i] -= -ny * along * damp;
                            s.y[i] -= nx * along * damp;
                        }
                    }
                    _ => {
                        let (ax, ay, bx, by) = (c.a[0], c.a[1], c.b[0], c.b[1]);
                        let (ex, ey) = (bx - ax, by - ay);
                        let length2 = ex * ex + ey * ey;
                        let (vx, vy) = (s.x[i] - px0, s.y[i] - py0);
                        let v2 = vx * vx + vy * vy;
                        let mut t_cap = if length2 > 1e-12 { (((s.x[i] - ax) * ex + (s.y[i] - ay) * ey) / length2).clamp(0.0, 1.0) } else { 0.0 };
                        let (mut cx, mut cy) = (ax + ex * t_cap, ay + ey * t_cap);
                        let mut radius = c.radius_a + (c.radius_b - c.radius_a) * t_cap;
                        let (mut dx, mut dy) = (s.x[i] - cx, s.y[i] - cy);
                        let mut distance = sqrt(dx * dx + dy * dy);
                        let mut tunneled = false;
                        if distance >= radius && v2 > 1e-6 {
                            let s_mid = if length2 > 1e-12 {
                                let (wx, wy) = (px0 - ax, py0 - ay);
                                let a = v2;
                                let b = vx * ex + vy * ey;
                                let e = length2;
                                let d = vx * wx + vy * wy;
                                let f = ex * wx + ey * wy;
                                let denom = a * e - b * b;
                                if denom > 1e-9 { ((b * f - d * e) / denom).clamp(0.0, 1.0) } else { 0.5 }
                            } else {
                                (((ax - px0) * vx + (ay - py0) * vy) / v2).clamp(0.0, 1.0)
                            };
                            let (mx, my) = (px0 + vx * s_mid, py0 + vy * s_mid);
                            let tc = if length2 > 1e-12 { (((mx - ax) * ex + (my - ay) * ey) / length2).clamp(0.0, 1.0) } else { 0.0 };
                            let (qx, qy) = (ax + ex * tc, ay + ey * tc);
                            let rc = c.radius_a + (c.radius_b - c.radius_a) * tc;
                            let (dmx, dmy) = (mx - qx, my - qy);
                            if dmx * dmx + dmy * dmy < rc * rc {
                                tunneled = true;
                                t_cap = tc;
                                cx = qx;
                                cy = qy;
                                radius = rc;
                                dx = px0 - cx;
                                dy = py0 - cy;
                                distance = sqrt(dx * dx + dy * dy);
                            }
                        }
                        let _ = t_cap;
                        if distance >= radius && !tunneled {
                            continue;
                        }
                        let (nx, ny) = if distance > 1e-6 { (dx / distance, dy / distance) } else { (0.0, 1.0) };
                        if in_open_arc(nx, ny, c.open_arc_start, c.open_arc_sweep) {
                            continue;
                        }
                        let vn = vx * nx + vy * ny;
                        let target_x = cx + nx * radius;
                        let target_y = cy + ny * radius;
                        s.x[i] += (target_x - s.x[i]) * stiff;
                        s.y[i] += (target_y - s.y[i]) * stiff;
                        if c.friction > 0.0 {
                            let (mx, my) = (s.x[i] - px0, s.y[i] - py0);
                            let along = mx * -ny + my * nx;
                            s.x[i] -= -ny * along * c.friction;
                            s.y[i] -= nx * along * c.friction;
                        }
                        if c.restitution > 0.0 && vn < 0.0 {
                            s.px[i] += nx * vn * c.restitution;
                            s.py[i] += ny * vn * c.restitution;
                        }
                    }
                }
            }

            // 3. Freehand polyline barrier walls (active non-opening segments).
            for w in &s.step_walls {
                let stiff = (w.stiffness.clamp(0.05, 1.0) * p_weight).clamp(0.05, 1.0);
                let wall_margin = 1.5f32;
                for k in 0..w.segment_count() {
                    if w.open_segments.get(k).copied().unwrap_or(false) { continue; }
                    let (ax, ay) = (w.points[k * 2], w.points[k * 2 + 1]);
                    let (bx, by) = (w.points[(k + 1) * 2], w.points[(k + 1) * 2 + 1]);
                    let (ex, ey) = (bx - ax, by - ay);
                    let len2 = ex * ex + ey * ey;
                    if len2 <= 1e-8 { continue; }
                    let inv_len = 1.0 / sqrt(len2);
                    let (mut nx, mut ny) = (-ey * inv_len, ex * inv_len);
                    if w.flip_normal { nx = -nx; ny = -ny; }
                    let t_proj = (((s.x[i] - ax) * ex + (s.y[i] - ay) * ey) / len2).clamp(0.0, 1.0);
                    let (cx, cy) = (ax + ex * t_proj, ay + ey * t_proj);
                    let side0 = (px0 - ax) * nx + (py0 - ay) * ny;
                    let side1 = (s.x[i] - ax) * nx + (s.y[i] - ay) * ny;
                    let (dx, dy) = (s.x[i] - cx, s.y[i] - cy);
                    let dist = sqrt(dx * dx + dy * dy);
                    let crossed = segments_intersect_2d(px0, py0, s.x[i], s.y[i], ax, ay, bx, by);
                    if w.two_sided {
                        if !crossed && dist >= wall_margin { continue; }
                        let sign = if side0 >= 0.0 { 1.0 } else { -1.0 };
                        let (pnx, pny) = (nx * sign, ny * sign);
                        let vn = (s.x[i] - px0) * pnx + (s.y[i] - py0) * pny;
                        let (tx_p, ty_p) = (cx + pnx * wall_margin, cy + pny * wall_margin);
                        s.x[i] += (tx_p - s.x[i]) * stiff;
                        s.y[i] += (ty_p - s.y[i]) * stiff;
                        if w.friction > 0.0 {
                            let (mx, my) = (s.x[i] - px0, s.y[i] - py0);
                            let along = mx * -pny + my * pnx;
                            s.x[i] -= -pny * along * w.friction;
                            s.y[i] -= pnx * along * w.friction;
                        }
                        if w.restitution > 0.0 && vn < 0.0 {
                            s.px[i] += pnx * vn * w.restitution;
                            s.py[i] += pny * vn * w.restitution;
                        }
                    } else {
                        if side0 < -6.0 || side1 >= wall_margin { continue; }
                        if !crossed && (t_proj <= 0.0 || t_proj >= 1.0) && dist >= wall_margin { continue; }
                        let vn = side1 - side0;
                        let (tx_p, ty_p) = (cx + nx * wall_margin, cy + ny * wall_margin);
                        s.x[i] += (tx_p - s.x[i]) * stiff;
                        s.y[i] += (ty_p - s.y[i]) * stiff;
                        if w.friction > 0.0 {
                            let (mx, my) = (s.x[i] - px0, s.y[i] - py0);
                            let along = mx * -ny + my * nx;
                            s.x[i] -= -ny * along * w.friction;
                            s.y[i] -= nx * along * w.friction;
                        }
                        if w.restitution > 0.0 && vn < 0.0 {
                            s.px[i] += nx * vn * w.restitution;
                            s.py[i] += ny * vn * w.restitution;
                        }
                    }
                }
            }
        }
    }

    fn solve_long_range(&mut self, reverse: bool) {
        let sim = self.sim;
        let count = sim.long_particle.len();
        for step in 0..count {
            let k = if reverse { count - 1 - step } else { step };
            let i = sim.long_particle[k] as usize;
            if self.kinematic(i) {
                continue;
            }
            let r = sim.long_root[k] as usize;
            let s = &mut *self.state;
            let (dx, dy) = (s.x[i] - s.x[r], s.y[i] - s.y[r]);
            let length = sqrt(dx * dx + dy * dy);
            let limit = sim.long_distance[k];
            if length <= limit || length < 1e-9 {
                continue;
            }
            let k2 = limit / length;
            s.x[i] = s.x[r] + dx * k2;
            s.y[i] = s.y[r] + dy * k2;
        }
    }

    fn update_velocities(&mut self, h: f32) {
        let s = &mut *self.state;
        for i in 0..s.x.len() {
            s.vx[i] = (s.x[i] - s.px[i]) / h;
            s.vy[i] = (s.y[i] - s.py[i]) / h;
        }
    }
}

/// Exact horizontal extent `(min_x, max_x)` of tapered capsule [c] at scanline height [py], or `None` if disjoint.
fn capsule_horizontal_span(c: &PlacedCollider, py: f32) -> Option<(f32, f32)> {
    let min_y = (c.a[1] - c.radius_a).min(c.b[1] - c.radius_b);
    let max_y = (c.a[1] + c.radius_a).max(c.b[1] + c.radius_b);
    if py < min_y || py > max_y {
        return None;
    }
    let mut left = f32::INFINITY;
    let mut right = f32::NEG_INFINITY;
    let dya = py - c.a[1];
    if dya.abs() <= c.radius_a {
        let hw = (c.radius_a * c.radius_a - dya * dya).max(0.0).sqrt();
        left = left.min(c.a[0] - hw);
        right = right.max(c.a[0] + hw);
    }
    let dyb = py - c.b[1];
    if dyb.abs() <= c.radius_b {
        let hw = (c.radius_b * c.radius_b - dyb * dyb).max(0.0).sqrt();
        left = left.min(c.b[0] - hw);
        right = right.max(c.b[0] + hw);
    }
    let (ex, ey) = (c.b[0] - c.a[0], c.b[1] - c.a[1]);
    let dist = (ex * ex + ey * ey).sqrt();
    if dist > (c.radius_a - c.radius_b).abs() + 1e-3 {
        let base_angle = ey.atan2(ex);
        let beta = ((c.radius_a - c.radius_b) / dist).clamp(-1.0, 1.0).acos();
        for angle in [base_angle - beta, base_angle + beta] {
            let (uy, ux) = angle.sin_cos();
            let (x0, y0) = (c.a[0] + ux * c.radius_a, c.a[1] + uy * c.radius_a);
            let (x1, y1) = (c.b[0] + ux * c.radius_b, c.b[1] + uy * c.radius_b);
            if (y0 <= py && y1 >= py) || (y1 <= py && y0 >= py) {
                let seg_dy = y1 - y0;
                let ix = if seg_dy.abs() > 1e-5 { x0 + (py - y0) * (x1 - x0) / seg_dy } else { (x0 + x1) * 0.5 };
                left = left.min(ix);
                right = right.max(ix);
            }
        }
    }
    if left <= right && left.is_finite() { Some((left, right)) } else { None }
}

/// Exact top-surface Y of tapered capsule [c] at horizontal coordinate [px], or `None` if disjoint.
fn capsule_top_y(c: &PlacedCollider, px: f32) -> Option<f32> {
    let min_x = (c.a[0] - c.radius_a).min(c.b[0] - c.radius_b);
    let max_x = (c.a[0] + c.radius_a).max(c.b[0] + c.radius_b);
    if px < min_x || px > max_x {
        return None;
    }
    let mut top = f32::NEG_INFINITY;
    let dxa = px - c.a[0];
    if dxa.abs() <= c.radius_a {
        top = top.max(c.a[1] + (c.radius_a * c.radius_a - dxa * dxa).max(0.0).sqrt());
    }
    let dxb = px - c.b[0];
    if dxb.abs() <= c.radius_b {
        top = top.max(c.b[1] + (c.radius_b * c.radius_b - dxb * dxb).max(0.0).sqrt());
    }
    let (ex, ey) = (c.b[0] - c.a[0], c.b[1] - c.a[1]);
    let dist = (ex * ex + ey * ey).sqrt();
    if dist > (c.radius_a - c.radius_b).abs() + 1e-3 {
        let base_angle = ey.atan2(ex);
        let beta = ((c.radius_a - c.radius_b) / dist).clamp(-1.0, 1.0).acos();
        for angle in [base_angle - beta, base_angle + beta] {
            let (uy, ux) = angle.sin_cos();
            let (x0, y0) = (c.a[0] + ux * c.radius_a, c.a[1] + uy * c.radius_a);
            let (x1, y1) = (c.b[0] + ux * c.radius_b, c.b[1] + uy * c.radius_b);
            if (x0 <= px && x1 >= px) || (x1 <= px && x0 >= px) {
                let seg_dx = x1 - x0;
                let iy = if seg_dx.abs() > 1e-5 { y0 + (px - x0) * (y1 - y0) / seg_dx } else { y0.max(y1) };
                top = top.max(iy);
            }
        }
    }
    if top.is_finite() { Some(top) } else { None }
}

/// The best-fit rotation of the pinned anchors from [rest] to now (2D Procrustes about the centroids).
pub fn frame_angle(frame: &[usize], rest: &[f32], s: &SimState) -> f32 {
    if frame.len() < 2 || rest.len() != frame.len() * 2 {
        return 0.0;
    }
    let (mut rx, mut ry, mut cx, mut cy) = (0.0f32, 0.0f32, 0.0f32, 0.0f32);
    for (k, &i) in frame.iter().enumerate() {
        rx += rest[k * 2];
        ry += rest[k * 2 + 1];
        cx += s.anchor_x[i];
        cy += s.anchor_y[i];
    }
    let count = frame.len() as f32;
    rx /= count;
    ry /= count;
    cx /= count;
    cy /= count;
    let (mut dot, mut cross) = (0.0f32, 0.0f32);
    for (k, &i) in frame.iter().enumerate() {
        let (ax, ay) = (rest[k * 2] - rx, rest[k * 2 + 1] - ry);
        let (bx, by) = (s.anchor_x[i] - cx, s.anchor_y[i] - cy);
        dot += ax * bx + ay * by;
        cross += ax * by - ay * bx;
    }
    if dot == 0.0 && cross == 0.0 { 0.0 } else { atan2(cross, dot) }
}

#[inline]
fn in_open_arc(nx: f32, ny: f32, start_deg: f32, sweep_deg: f32) -> bool {
    if sweep_deg <= 0.0 {
        return false;
    }
    if sweep_deg >= 359.5 {
        return true;
    }
    let deg = ((atan2(ny, nx).to_degrees() % 360.0) + 360.0) % 360.0;
    let rel = (((deg - start_deg) % 360.0) + 360.0) % 360.0;
    rel <= sweep_deg
}

#[inline]
fn segments_intersect_2d(ax: f32, ay: f32, bx: f32, by: f32, cx: f32, cy: f32, dx: f32, dy: f32) -> bool {
    let orient = |px: f32, py: f32, qx: f32, qy: f32, rx: f32, ry: f32| -> f32 {
        (qx - px) * (ry - py) - (qy - py) * (rx - px)
    };
    let o1 = orient(ax, ay, bx, by, cx, cy);
    let o2 = orient(ax, ay, bx, by, dx, dy);
    let o3 = orient(cx, cy, dx, dy, ax, ay);
    let o4 = orient(cx, cy, dx, dy, bx, by);
    (o1 * o2 < 0.0) && (o3 * o4 < 0.0)
}
