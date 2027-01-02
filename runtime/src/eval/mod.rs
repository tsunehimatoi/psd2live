//! Evaluates a rig at parameter values: keyform grids, blend shapes, the deformer chain and influences,
//! producing every mesh's vertices in canvas pixels (y down) with its opacity, colors and draw order.

mod deform;
mod plan;
#[cfg(test)]
mod tests;

pub(crate) use deform::{bone_frame, deformer_frame, mesh_local, span};
pub(crate) use plan::EvalPlan;

use crate::advanced::{Advanced, SIM};
use crate::rig::*;
use crate::warp::Lattice;
use deform::{
    apply_influences, blend, clamp_rgb, composite_states, deformer_frame_in_place, grid_in_range,
    mesh_state, multiply_rgb, part_state, screen_rgb, toward, InfluenceScratch,
};
use plan::{split_parent_child, BoneSkinTransform, RigFingerprint};
use std::sync::Arc as StdArc;

/// A draw order as the sort key: plus a thousandth, floored, clamped to `[-1e9, 1e9]` so nearly tied blended
/// orders tie while host draw order overrides outside `[0, 1000]` still sort cleanly.
#[inline]
pub(crate) fn order_key(value: f32) -> i64 {
    (value + 0.001).floor().clamp(-1.0e9, 1.0e9) as i64
}

/// Meshes back to front: each render group sorts its children by draw order (a group by its part's
/// pose-blended draw order, else its static one), keeping tree order on ties, and draws them in place.
/// Hidden meshes are left out.
pub fn render_order(rig: &Rig, pose: &Pose) -> Vec<u32> {
    let mut out = Vec::with_capacity(rig.meshes.len());
    let mut scratch = Vec::new();
    walk_render_with_scratch(rig, pose, &mut scratch, &mut |c| if c >= 0 { out.push(c as u32) });
    out
}

/// The command [render_commands] writes to close an isolated group.
pub const RENDER_END_GROUP: i32 = -1;

/// The part of the isolated group a render command opens, or `None` for a mesh or a group's end.
pub fn render_group_part(command: i32) -> Option<usize> {
    (command <= -2).then(|| (-2 - command) as usize)
}

/// [render_order] with isolated groups kept: a mesh index, `-2 - part` opening the group of an isolated part
/// (a group with a part and a composite) and [RENDER_END_GROUP] closing it. Groups that draw nothing are left out.
pub fn render_commands(rig: &Rig, pose: &Pose) -> Vec<i32> {
    let mut out: Vec<i32> = Vec::with_capacity(rig.meshes.len());
    let mut scratch = Vec::new();
    walk_render_with_scratch(rig, pose, &mut scratch, &mut |c| {
        if c == RENDER_END_GROUP && out.last().is_some_and(|l| render_group_part(*l).is_some()) {
            out.pop();
        } else {
            out.push(c)
        }
    });
    out
}

/// Populates `hidden[m] = true` for every mesh underneath a `!part.visible` ancestor part; returns `false`
/// (leaving `hidden` empty) on the common fast path where all parts are visible.
fn collect_part_hidden_meshes_with_scratch(
    rig: &Rig,
    hidden: &mut Vec<bool>,
    seen_parts: &mut Vec<bool>,
    stack: &mut Vec<usize>,
) -> bool {
    if rig.parts.iter().all(|p| p.visible) {
        hidden.clear();
        return false;
    }
    hidden.clear();
    hidden.resize(rig.meshes.len(), false);
    seen_parts.clear();
    seen_parts.resize(rig.parts.len(), false);
    stack.clear();
    for (p, part) in rig.parts.iter().enumerate() {
        if !part.visible && !seen_parts[p] {
            stack.push(p);
            while let Some(cur) = stack.pop() {
                if cur >= seen_parts.len() || std::mem::replace(&mut seen_parts[cur], true) {
                    continue;
                }
                for child in &rig.parts[cur].children {
                    match *child {
                        Child::Mesh(m) => {
                            if let Some(slot) = hidden.get_mut(m) {
                                *slot = true;
                            }
                        }
                        Child::Part(sub) => stack.push(sub),
                    }
                }
            }
        }
    }
    true
}

fn collect_part_hidden_meshes(rig: &Rig, hidden: &mut Vec<bool>) -> bool {
    let mut seen_parts = Vec::new();
    let mut stack = Vec::new();
    collect_part_hidden_meshes_with_scratch(rig, hidden, &mut seen_parts, &mut stack)
}

#[inline]
fn mesh_draws_in_pose(rig: &Rig, pose: &Pose, m: usize, part_hidden: &[bool]) -> bool {
    let mesh = &rig.meshes[m];
    let has_vertices = match mesh.slice_of {
        Some(host) => rig.meshes.get(host).is_some_and(|h| h.vertex_count() > 0),
        None => mesh.vertex_count() > 0,
    };
    has_vertices
        && mesh.visible
        && !part_hidden.get(m).copied().unwrap_or(false)
        && pose.mesh_is_active(m)
}

/// Visits the render tree back to front using a reusable `(sort_key, child_index)` stack buffer so nested groups
/// allocate zero temporary vectors on steady-state frames.
fn walk_render_with_scratch(rig: &Rig, pose: &Pose, scratch: &mut Vec<(i64, usize)>, visit: &mut impl FnMut(i32)) {
    let mut local_hidden = Vec::new();
    let has_hidden = collect_part_hidden_meshes(rig, &mut local_hidden);
    let hidden_slice = if has_hidden { &local_hidden[..] } else { &[][..] };
    walk_render_inner(rig, pose, hidden_slice, scratch, visit);
}

fn walk_render_inner(
    rig: &Rig,
    pose: &Pose,
    part_hidden: &[bool],
    scratch: &mut Vec<(i64, usize)>,
    visit: &mut impl FnMut(i32),
) {
    fn group(
        rig: &Rig,
        pose: &Pose,
        part_hidden: &[bool],
        g: &RenderGroup,
        scratch: &mut Vec<(i64, usize)>,
        visit: &mut impl FnMut(i32),
    ) {
        if g.part.is_some_and(|p| {
            rig.parts.get(p).is_some_and(|pt| !pt.visible)
                || !pose.part_active.get(p).copied().unwrap_or(true)
        }) {
            return;
        }
        let start = scratch.len();
        scratch.reserve(g.children.len());
        for (idx, c) in g.children.iter().enumerate() {
            let key = match c {
                RenderNode::Mesh(m) => order_key(pose.draw_order[*m]),
                RenderNode::Group(child) => {
                    let order = child.part.and_then(|p| pose.part_draw_order.get(p).copied()).unwrap_or(child.draw_order as f32);
                    order_key(order)
                }
            };
            scratch.push((key, idx));
        }
        let end = scratch.len();
        // `(key, idx)` has strictly increasing `idx`, so unstable lexicographical sort preserves
        // exact tree order on ties with zero heap allocation.
        scratch[start..end].sort_unstable();
        for pos in start..end {
            let child_idx = scratch[pos].1;
            match &g.children[child_idx] {
                RenderNode::Mesh(m) => {
                    if mesh_draws_in_pose(rig, pose, *m, part_hidden) {
                        visit(*m as i32)
                    }
                }
                RenderNode::Group(child) => {
                    if child.part.is_some_and(|p| {
                        rig.parts.get(p).is_some_and(|pt| !pt.visible)
                            || !pose.part_active.get(p).copied().unwrap_or(true)
                    }) {
                        continue;
                    }
                    match (child.part, &child.composite) {
                        (Some(p), Some(_)) => {
                            if pose.part_opacity.get(p).copied().unwrap_or(1.0) <= 0.0 {
                                continue;
                            }
                            visit(-2 - p as i32);
                            group(rig, pose, part_hidden, child, scratch, visit);
                            visit(RENDER_END_GROUP);
                        }
                        _ => group(rig, pose, part_hidden, child, scratch, visit),
                    }
                }
            }
        }
        scratch.truncate(start);
    }
    scratch.clear();
    group(rig, pose, part_hidden, &rig.render, scratch, visit);
}

fn hit_area_at_with_hidden(rig: &Rig, pose: &Pose, hidden_slice: &[bool], x: f32, y: f32) -> Option<usize> {
    let covers = |m: usize| -> bool {
        let Some(g) = &rig.meshes[m].geometry else { return false };
        let v = pose.vertices_for(rig, m);
        if v.is_empty() || !mesh_draws_in_pose(rig, pose, m, hidden_slice) || pose.opacity.get(m).map_or(true, |o| *o <= 0.0) {
            return false;
        }
        g.indices.chunks_exact(3).any(|t| {
            let p = |i: u32| (v[i as usize * 2], v[i as usize * 2 + 1]);
            let (a, b, c) = (p(t[0]), p(t[1]), p(t[2]));
            let side = |p: (f32, f32), q: (f32, f32)| (q.0 - p.0) * (y - p.1) - (q.1 - p.1) * (x - p.0);
            let (d1, d2, d3) = (side(a, b), side(b, c), side(c, a));
            !((d1 < 0.0 || d2 < 0.0 || d3 < 0.0) && (d1 > 0.0 || d2 > 0.0 || d3 > 0.0))
        })
    };
    rig.hit_areas.iter().position(|(_, _, meshes)| meshes.iter().any(|m| covers(*m)))
}

/// The first hit area (in file order) one of whose visible meshes covers canvas point ([x], [y]) in [pose].
pub fn hit_area_at(rig: &Rig, pose: &Pose, x: f32, y: f32) -> Option<usize> {
    let mut part_hidden = Vec::new();
    let has_hidden = collect_part_hidden_meshes(rig, &mut part_hidden);
    let hidden_slice = if has_hidden { &part_hidden[..] } else { &[][..] };
    hit_area_at_with_hidden(rig, pose, hidden_slice, x, y)
}

/// Where a deformer places its children: a lattice of canvas points or a rotation frame.
#[derive(Clone, Debug)]
pub enum Transform {
    /// [scale] is the scale of the nearest rotation above, which rotations inside the lattice inherit.
    Warp { points: Vec<f32>, columns: usize, rows: usize, bilinear: bool, scale: f32 },
    Rotation { origin: [f32; 2], angle: f32, scale: f32, flip_x: bool, flip_y: bool },
}

impl Transform {
    pub fn apply(&self, x: f32, y: f32) -> [f32; 2] {
        match self {
            Transform::Warp { points, columns, rows, bilinear, .. } => Lattice { points, columns: *columns, rows: *rows, bilinear: *bilinear }.map(x, y),
            Transform::Rotation { origin, angle, scale, flip_x, flip_y } => {
                let x = if *flip_x { -x } else { x } * scale;
                let y = if *flip_y { -y } else { y } * scale;
                let (sin, cos) = angle.to_radians().sin_cos();
                [origin[0] + x * cos - y * sin, origin[1] + x * sin + y * cos]
            }
        }
    }

    /// Maps an interleaved `(x, y)` slice in place, precomputing rotation trigonometry or warp constants once.
    pub fn apply_slice(&self, coords: &mut [f32]) {
        match self {
            Transform::Warp { points, columns, rows, bilinear, .. } => {
                Lattice { points, columns: *columns, rows: *rows, bilinear: *bilinear }.map_slice(coords);
            }
            Transform::Rotation { origin, angle, scale, flip_x, flip_y } => {
                let (sin, cos) = angle.to_radians().sin_cos();
                let sx = if *flip_x { -1.0f32 } else { 1.0f32 };
                let sy = if *flip_y { -1.0f32 } else { 1.0f32 };
                let s = *scale;
                let ox = origin[0];
                let oy = origin[1];
                for pair in coords.chunks_exact_mut(2) {
                    let x = (pair[0] * sx) * s;
                    let y = (pair[1] * sy) * s;
                    pair[0] = ox + x * cos - y * sin;
                    pair[1] = oy + x * sin + y * cos;
                }
            }
        }
    }
}

/// The evaluated pose: per mesh in rig order.
#[derive(Default, Clone, Debug)]
pub struct Pose {
    /// Canvas pixels, y down, two floats per vertex.
    pub vertices: Vec<Vec<f32>>,
    pub opacity: Vec<f32>,
    pub draw_order: Vec<f32>,
    pub multiply: Vec<Rgb>,
    pub screen: Vec<Rgb>,
    /// Whether each mesh's own keyform grid, ancestor deformer grids, and owning part grids are in range at this pose.
    pub(crate) mesh_active: Vec<bool>,
    /// Whether each part's own keyform grids and ancestor part grids are in range at this pose.
    pub(crate) part_active: Vec<bool>,
    /// Deformer frames, for hosts that attach objects to them.
    pub deformers: Vec<Transform>,
    /// Accumulated opacity, multiply color and screen color of each deformer.
    pub deformer_opacity: Vec<f32>,
    pub deformer_multiply: Vec<Rgb>,
    pub deformer_screen: Vec<Rgb>,
    /// Draw order of each part, blended from its channels and blend shapes.
    pub part_draw_order: Vec<f32>,
    /// What each part's isolated group composites with: its group's channels over its composite's statics,
    /// opacity clamped to 0..1. A part without a group keeps its statics.
    pub part_opacity: Vec<f32>,
    pub part_multiply: Vec<Rgb>,
    pub part_screen: Vec<Rgb>,
}

impl Pose {
    /// Deformed vertex buffer for drawable [m] (resolves `SurfaceSlice` entries to their host mesh with zero copy).
    #[inline]
    pub fn vertices_for(&self, rig: &Rig, m: usize) -> &[f32] {
        let host = rig.host_mesh_index(m);
        self.vertices.get(host).map(|v| v.as_slice()).unwrap_or(&[])
    }

    /// Whether drawable [m] is there at this pose: the values are inside the key ranges of its shape, of everything it
    /// hangs on and of its parts, and its bones are enabled. One that is not neither draws nor masks; its vertices are
    /// those of the nearest keys. Being hidden or transparent is another matter: such a drawable still masks.
    #[inline]
    pub fn mesh_is_active(&self, m: usize) -> bool {
        self.mesh_active.get(m).copied().unwrap_or(true)
    }
}

#[derive(Default)]
pub struct Evaluator {
    plan: Option<StdArc<EvalPlan>>,
    plan_fingerprint: Option<RigFingerprint>,
    has_prev_eval: bool,
    last_advanced_enabled: u32,
    values: Vec<f32>,
    prev_values: Vec<f32>,
    cells: Vec<(usize, f32)>,
    scratch_base: Vec<f32>,
    deformer_active_scratch: Vec<bool>,
    bone_skins_scratch: Vec<Option<BoneSkinTransform>>,
    infl_scratch: InfluenceScratch,
    dirty_transforms: Vec<bool>,
    dirty_meshes: Vec<bool>,
    dirty_parts: Vec<bool>,
    /// Pre-override evaluated mesh channels, restored for clean meshes so external `poses.apply` /
    /// `apply_pose_overrides` / host draw order mutations between frames never accumulate or stick.
    base_mesh_opacity: Vec<f32>,
    base_mesh_draw_order: Vec<f32>,
    base_mesh_multiply: Vec<Rgb>,
    base_mesh_screen: Vec<Rgb>,
    part_hidden_scratch: Vec<bool>,
    part_seen_scratch: Vec<bool>,
    part_stack_scratch: Vec<usize>,
    render_sort_scratch: Vec<(i64, usize)>,
    pub pose: Pose,
}

impl Evaluator {
    pub fn new() -> Evaluator {
        Evaluator::default()
    }

    /// Creates an evaluator pre-primed with a shared [`EvalPlan`] (used by `ffi::Handle::new` so
    /// multiple instances of the same `Model` share one precomputed bind-inverse & dependency table).
    pub(crate) fn with_plan(rig: &Rig, plan: StdArc<EvalPlan>) -> Evaluator {
        Evaluator {
            plan: Some(plan),
            plan_fingerprint: Some(RigFingerprint::of(rig)),
            ..Evaluator::default()
        }
    }

    /// Forces the next evaluation to recompute the entire rig regardless of cached parameter values.
    pub fn invalidate(&mut self) {
        self.has_prev_eval = false;
    }

    /// Allocation-free `hit_area_at` reusing this evaluator's scratch buffers against its current [`Pose`].
    pub fn hit_area_at(&mut self, rig: &Rig, x: f32, y: f32) -> Option<usize> {
        let has_hidden = collect_part_hidden_meshes_with_scratch(
            rig,
            &mut self.part_hidden_scratch,
            &mut self.part_seen_scratch,
            &mut self.part_stack_scratch,
        );
        let hidden_slice = if has_hidden { &self.part_hidden_scratch[..] } else { &[][..] };
        hit_area_at_with_hidden(rig, &self.pose, hidden_slice, x, y)
    }

    /// Populates both [commands] (`p2l_render_commands`) and [order] (`p2l_render_order`) in a single
    /// allocation-free walk over [rig]'s render tree.
    pub fn fill_render_lists(&mut self, rig: &Rig, commands: &mut Vec<i32>, order: &mut Vec<u32>) {
        commands.clear();
        order.clear();
        commands.reserve(rig.meshes.len());
        order.reserve(rig.meshes.len());
        let has_hidden = collect_part_hidden_meshes_with_scratch(
            rig,
            &mut self.part_hidden_scratch,
            &mut self.part_seen_scratch,
            &mut self.part_stack_scratch,
        );
        let hidden_slice = if has_hidden { &self.part_hidden_scratch[..] } else { &[][..] };
        walk_render_inner(rig, &self.pose, hidden_slice, &mut self.render_sort_scratch, &mut |c| {
            if c >= 0 {
                order.push(c as u32);
                commands.push(c);
            } else if c == RENDER_END_GROUP && commands.last().is_some_and(|l| render_group_part(*l).is_some()) {
                commands.pop();
            } else {
                commands.push(c);
            }
        });
    }

    /// Evaluates [rig] at [parameters], one value per rig parameter; missing values take defaults.
    ///
    /// Blend shapes add their difference from the object's form at the default pose, weighted by the
    /// blend parameter and its limits; mesh shapes hold target offsets.
    pub fn evaluate(&mut self, rig: &Rig, parameters: &[f32]) -> &Pose {
        self.evaluate_ext(rig, parameters, None)
    }

    /// [evaluate] with the advanced features [advanced] has on; `None`, or none on, is exactly [evaluate].
    pub fn evaluate_ext(&mut self, rig: &Rig, parameters: &[f32], mut advanced: Option<&mut Advanced>) -> &Pose {
        let fp = RigFingerprint::of(rig);
        let mut plan_rebuilt = false;
        if self.plan_fingerprint != Some(fp) || self.plan.is_none() {
            self.plan = Some(StdArc::new(EvalPlan::build(rig)));
            self.plan_fingerprint = Some(fp);
            self.has_prev_eval = false;
            plan_rebuilt = true;
        }

        // Normalize current parameters and detect any in-place mutation of `Parameter::default`.
        self.values.clear();
        self.values.reserve(rig.parameters.len());
        let mut defaults_changed = false;
        {
            let cached_defaults = &self.plan.as_deref().unwrap().defaults;
            for (i, p) in rig.parameters.iter().enumerate() {
                self.values.push(p.normalize(parameters.get(i).copied().unwrap_or(p.default)));
                if !plan_rebuilt && p.normalize(p.default).to_bits() != cached_defaults[i].to_bits() {
                    defaults_changed = true;
                }
            }
        }
        if defaults_changed {
            self.plan = Some(StdArc::new(EvalPlan::build(rig)));
            self.has_prev_eval = false;
        }

        let advanced_enabled = advanced.as_deref().map_or(0, |a| a.enabled());
        if let Some(a) = advanced.as_deref_mut() {
            let defaults = &self.plan.as_deref().unwrap().defaults;
            a.override_parameters(rig, &mut self.values, defaults);
        }

        let deformer_count = rig.deformers.len();
        let bone_count = rig.bones.len();
        let total_transforms = deformer_count + bone_count;
        let mesh_count = rig.meshes.len();
        let part_count = rig.parts.len();

        let full_eval = !self.has_prev_eval
            || self.last_advanced_enabled != advanced_enabled
            || self.prev_values.len() != self.values.len()
            || self.pose.deformers.len() != total_transforms
            || self.pose.vertices.len() != mesh_count
            || self.pose.part_draw_order.len() != part_count;

        let plan = self.plan.as_deref().unwrap();
        let defaults = plan.defaults.as_slice();
        let (
            values,
            prev_values,
            cells,
            scratch_base,
            deformer_active,
            bone_skins,
            infl_scratch,
            dirty_transforms,
            dirty_meshes,
            dirty_parts,
            base_mesh_opacity,
            base_mesh_draw_order,
            base_mesh_multiply,
            base_mesh_screen,
            pose,
        ) = (
            &self.values,
            &mut self.prev_values,
            &mut self.cells,
            &mut self.scratch_base,
            &mut self.deformer_active_scratch,
            &mut self.bone_skins_scratch,
            &mut self.infl_scratch,
            &mut self.dirty_transforms,
            &mut self.dirty_meshes,
            &mut self.dirty_parts,
            &mut self.base_mesh_opacity,
            &mut self.base_mesh_draw_order,
            &mut self.base_mesh_multiply,
            &mut self.base_mesh_screen,
            &mut self.pose,
        );

        let sim_active = (advanced_enabled & SIM) != 0;
        let mut any_composite_dirty = full_eval;

        if !full_eval {
            let mut any_param_changed = false;
            for (v, pv) in values.iter().zip(prev_values.iter()) {
                if v.to_bits() != pv.to_bits() {
                    any_param_changed = true;
                    break;
                }
            }
            if !any_param_changed && !sim_active {
                // Zero parameters changed and no live simulation overwrote vertices:
                // restore clean pre-override mesh scalars and return immediately.
                pose.opacity.copy_from_slice(base_mesh_opacity);
                pose.draw_order.copy_from_slice(base_mesh_draw_order);
                pose.multiply.copy_from_slice(base_mesh_multiply);
                pose.screen.copy_from_slice(base_mesh_screen);
                return pose;
            }

            dirty_transforms.clear();
            dirty_transforms.resize(total_transforms, false);
            dirty_meshes.clear();
            dirty_meshes.resize(mesh_count, false);
            dirty_parts.clear();
            dirty_parts.resize(part_count, false);

            if any_param_changed {
                for (p, (&v, &pv)) in values.iter().zip(prev_values.iter()).enumerate() {
                    if v.to_bits() == pv.to_bits() {
                        continue;
                    }
                    for &t in plan.param_transforms(p) {
                        dirty_transforms[t as usize] = true;
                    }
                    for &m in plan.param_meshes(p) {
                        dirty_meshes[m as usize] = true;
                    }
                    for &pt in plan.param_parts(p) {
                        dirty_parts[pt as usize] = true;
                    }
                    if plan.param_affects_composite[p] {
                        any_composite_dirty = true;
                    }
                }
            }
            if sim_active {
                // Live simulations overwrite `pose.vertices[target]` in place after `evaluate_ext`,
                // so target meshes must always regenerate clean goal vertices each frame.
                for &m in &plan.sim_target_meshes {
                    dirty_meshes[m as usize] = true;
                }
            }
        }

        // Evaluate per-part keyform-range activity before deformers and meshes so out-of-range parts
        // deactivate both their child meshes and deformers whose owning part lies in their subtree.
        if plan.has_part_channels {
            pose.part_active.resize(part_count, true);
            for &p in &plan.part_topo {
                let parent_ok = plan.part_parent[p].map_or(true, |pp| pose.part_active[pp]);
                let own_ok = rig.parts[p].channels.iter().all(|(_, g)| grid_in_range(g, values));
                pose.part_active[p] = parent_ok && own_ok;
            }
        } else {
            pose.part_active.clear();
        }

        // Step 2: Topologically evaluate all dirty DEFM (0..D) and native BONE (D..D+B) world transform frames
        // and per-bone skinning deltas `T_posed * T_bind^-1` using cached static inverse bind matrices.
        if pose.deformers.len() > total_transforms {
            pose.deformers.truncate(total_transforms);
        }
        while pose.deformers.len() < total_transforms {
            pose.deformers.push(Transform::Rotation { origin: [0.0, 0.0], angle: 0.0, scale: 1.0, flip_x: false, flip_y: false });
        }
        pose.deformer_opacity.resize(total_transforms, 1.0);
        pose.deformer_multiply.resize(total_transforms, WHITE);
        pose.deformer_screen.resize(total_transforms, BLACK);
        deformer_active.resize(total_transforms, true);
        bone_skins.resize(bone_count, None);

        let iter_order = |idx: usize| -> usize {
            if rig.transform_order.len() == total_transforms { rig.transform_order[idx] } else { idx }
        };
        for step in 0..total_transforms {
            let idx = iter_order(step);
            if idx < deformer_count {
                let d = &rig.deformers[idx];
                if !full_eval {
                    if d.parent.is_some_and(|p| p < total_transforms && dirty_transforms[p]) {
                        dirty_transforms[idx] = true;
                    }
                    if !dirty_transforms[idx] {
                        continue;
                    }
                    for &m in plan.transform_meshes(idx) {
                        dirty_meshes[m as usize] = true;
                    }
                }
                let arc = advanced.as_deref().and_then(|a| a.arc(rig, idx));
                let (parent_t, slot) = split_parent_child(&mut pose.deformers, d.parent, idx);
                let state = deformer_frame_in_place(d, parent_t, values, defaults, cells, scratch_base, arc, slot);
                let geom_in_range = match &d.kind {
                    DeformerKind::Warp { lattice, .. } => lattice.as_ref().map_or(true, |g| grid_in_range(g, values)),
                    DeformerKind::Rotation { pivot, .. } => pivot.as_ref().map_or(true, |g| grid_in_range(g, values)),
                };
                let parent_active = d.parent.map_or(true, |p| deformer_active[p]);
                let part_ok = if plan.has_part_channels {
                    d.part.map_or(true, |p| pose.part_active.get(p).copied().unwrap_or(true))
                } else {
                    true
                };
                let active = parent_active && geom_in_range && part_ok;
                deformer_active[idx] = active;

                let inherited_op = d.parent.map_or(1.0, |p| pose.deformer_opacity[p]);
                let inherited_mul = d.parent.map_or(WHITE, |p| pose.deformer_multiply[p]);
                let inherited_scr = d.parent.map_or(BLACK, |p| pose.deformer_screen[p]);
                pose.deformer_opacity[idx] = if active { state.opacity.max(0.0) * inherited_op } else { 0.0 };
                pose.deformer_multiply[idx] = multiply_rgb(clamp_rgb(state.multiply), inherited_mul);
                pose.deformer_screen[idx] = screen_rgb(clamp_rgb(state.screen), inherited_scr);
            } else {
                let bi = idx - deformer_count;
                let b = &rig.bones[bi];
                if !full_eval {
                    if b.parent.is_some_and(|p| p < total_transforms && dirty_transforms[p]) {
                        dirty_transforms[idx] = true;
                    }
                    if !dirty_transforms[idx] {
                        continue;
                    }
                    for &m in plan.transform_meshes(idx) {
                        dirty_meshes[m as usize] = true;
                    }
                }
                let parent_t = b.parent.map(|p| &pose.deformers[p]);
                pose.deformers[idx] = bone_frame(b, parent_t, values, defaults, cells);
                let geom_in_range = b.pivot.as_ref().map_or(true, |g| grid_in_range(g, values));
                let parent_active = b.parent.map_or(true, |p| deformer_active[p]);
                let part_ok = if plan.has_part_channels {
                    b.part.map_or(true, |p| pose.part_active.get(p).copied().unwrap_or(true))
                } else {
                    true
                };
                let active = b.enabled && parent_active && geom_in_range && part_ok;
                deformer_active[idx] = active;
                pose.deformer_opacity[idx] = if active { b.parent.map_or(1.0, |p| pose.deformer_opacity[p]) } else { 0.0 };
                pose.deformer_multiply[idx] = b.parent.map_or(WHITE, |p| pose.deformer_multiply[p]);
                pose.deformer_screen[idx] = b.parent.map_or(BLACK, |p| pose.deformer_screen[p]);
                bone_skins[bi] = if active && plan.bone_inv_binds[bi].valid {
                    Some(BoneSkinTransform::from_inv_bind(&plan.bone_inv_binds[bi], &pose.deformers[idx]))
                } else {
                    None
                };
            }
        }

        // Propagate dirty host meshes to any SurfaceSlice meshes referencing them.
        if !full_eval {
            for m in 0..mesh_count {
                if dirty_meshes[m] {
                    for &slice_m in plan.mesh_slices(m) {
                        dirty_meshes[slice_m as usize] = true;
                    }
                }
            }
        }

        // Step 3 & Step 4: Independent host mesh evaluation (with native INFL) + SLCE surface slice dispatch.
        pose.vertices.resize(mesh_count, Vec::new());
        pose.opacity.resize(mesh_count, 1.0);
        pose.draw_order.resize(mesh_count, 0.0);
        pose.multiply.resize(mesh_count, WHITE);
        pose.screen.resize(mesh_count, BLACK);
        pose.mesh_active.resize(mesh_count, true);
        base_mesh_opacity.resize(mesh_count, 1.0);
        base_mesh_draw_order.resize(mesh_count, 0.0);
        base_mesh_multiply.resize(mesh_count, WHITE);
        base_mesh_screen.resize(mesh_count, BLACK);

        for (m, mesh) in rig.meshes.iter().enumerate() {
            if !full_eval && !dirty_meshes[m] {
                pose.opacity[m] = base_mesh_opacity[m];
                pose.draw_order[m] = base_mesh_draw_order[m];
                pose.multiply[m] = base_mesh_multiply[m];
                pose.screen[m] = base_mesh_screen[m];
                continue;
            }
            if let Some(host) = mesh.slice_of {
                // Step 4: SLCE surface slice — shares host's deformed vertex buffer (zero vertex computation/copy).
                pose.vertices[m].clear();
                let mut state = mesh_state(mesh, values, cells);
                if !mesh.slice_shapes.is_empty() {
                    let base = mesh_state(mesh, defaults, cells);
                    let mut blend_do = 0.0f32;
                    let mut has_blend_do = false;
                    for binding in &mesh.slice_shapes {
                        let (blended, count) = blend(binding, values);
                        for (s, w) in blended[..count].iter().flatten() {
                            let d_do = s.draw_order - base.draw_order;
                            if d_do != 0.0 {
                                blend_do += d_do * *w;
                                has_blend_do = true;
                            }
                            toward(&mut state, &base, s.opacity, None, s.multiply, s.screen, *w);
                        }
                    }
                    if has_blend_do {
                        state.draw_order = (state.draw_order + 0.001).floor() + (blend_do + 0.001).floor();
                    }
                    state.opacity = state.opacity.clamp(0.0, 1.0);
                }
                let part_ok = if plan.has_part_channels {
                    plan.mesh_part[m].map_or(true, |p| pose.part_active[p])
                } else {
                    true
                };
                let active = pose.mesh_is_active(host) && part_ok;
                pose.mesh_active[m] = active;
                let host_parent = rig.meshes[host].parent;
                let inherited_op = host_parent.map_or(1.0, |p| pose.deformer_opacity[p]);
                let inherited_mul = host_parent.map_or(WHITE, |p| pose.deformer_multiply[p]);
                let inherited_scr = host_parent.map_or(BLACK, |p| pose.deformer_screen[p]);
                let op = if active { (state.opacity.max(0.0) * inherited_op).clamp(0.0, 1.0) } else { 0.0 };
                let draw_order = (state.draw_order.clamp(0.0, 1000.0) + 0.001).floor();
                let mul = multiply_rgb(clamp_rgb(state.multiply), inherited_mul);
                let scr = screen_rgb(clamp_rgb(state.screen), inherited_scr);
                pose.opacity[m] = op;
                pose.draw_order[m] = draw_order;
                pose.multiply[m] = mul;
                pose.screen[m] = scr;
                base_mesh_opacity[m] = op;
                base_mesh_draw_order[m] = draw_order;
                base_mesh_multiply[m] = mul;
                base_mesh_screen[m] = scr;
                continue;
            }

            let out = &mut pose.vertices[m];
            let state = mesh_local(mesh, values, defaults, cells, out);
            if let Some(a) = advanced.as_deref_mut() {
                a.correct_mesh(rig, m, values, defaults, out);
            }
            if let Some(parent) = mesh.parent {
                pose.deformers[parent].apply_slice(out);
            }
            if !mesh.influences.is_empty() {
                let base_positions = mesh.geometry.as_ref().map(|g| g.positions.as_slice()).unwrap_or(&[]);
                apply_influences(
                    base_positions,
                    out,
                    &mesh.influences,
                    &pose.deformers,
                    deformer_active,
                    bone_skins,
                    values,
                    defaults,
                    cells,
                    infl_scratch,
                );
            }
            let geom_in_range = mesh.offsets.as_ref().map_or(true, |g| grid_in_range(g, values));
            let parent_active = mesh.parent.map_or(true, |p| deformer_active[p]);
            let part_ok = if plan.has_part_channels {
                plan.mesh_part[m].map_or(true, |p| pose.part_active[p])
            } else {
                true
            };
            let active = parent_active && geom_in_range && part_ok;
            pose.mesh_active[m] = active;

            let inherited_op = mesh.parent.map_or(1.0, |p| pose.deformer_opacity[p]);
            let inherited_mul = mesh.parent.map_or(WHITE, |p| pose.deformer_multiply[p]);
            let inherited_scr = mesh.parent.map_or(BLACK, |p| pose.deformer_screen[p]);
            let op = if active { (state.opacity.max(0.0) * inherited_op).clamp(0.0, 1.0) } else { 0.0 };
            let draw_order = (state.draw_order.clamp(0.0, 1000.0) + 0.001).floor();
            let mul = multiply_rgb(clamp_rgb(state.multiply), inherited_mul);
            let scr = screen_rgb(clamp_rgb(state.screen), inherited_scr);
            pose.opacity[m] = op;
            pose.draw_order[m] = draw_order;
            pose.multiply[m] = mul;
            pose.screen[m] = scr;
            base_mesh_opacity[m] = op;
            base_mesh_draw_order[m] = draw_order;
            base_mesh_multiply[m] = mul;
            base_mesh_screen[m] = scr;
        }

        // Step 5: DRAW render tree & isolated Part composite states (including part.shapes deltas).
        pose.part_draw_order.resize(part_count, 0.0);
        pose.part_opacity.resize(part_count, 1.0);
        pose.part_multiply.resize(part_count, WHITE);
        pose.part_screen.resize(part_count, BLACK);
        for (p, part) in rig.parts.iter().enumerate() {
            if full_eval || dirty_parts[p] {
                let mut state = part_state(part, values, cells);
                if !part.shapes.is_empty() {
                    let base = part_state(part, defaults, cells);
                    let mut blend_do = 0.0f32;
                    let mut has_blend_do = false;
                    for binding in &part.shapes {
                        let (blended, count) = blend(binding, values);
                        for (s, w) in blended[..count].iter().flatten() {
                            let d_do = s.draw_order - base.draw_order;
                            if d_do != 0.0 {
                                blend_do += d_do * *w;
                                has_blend_do = true;
                            }
                            toward(&mut state, &base, s.opacity, None, s.multiply, s.screen, *w);
                        }
                    }
                    if has_blend_do {
                        state.draw_order = (state.draw_order + 0.001).floor() + (blend_do + 0.001).floor();
                    }
                }
                pose.part_draw_order[p] = state.draw_order;
            }
            if full_eval {
                pose.part_opacity[p] = part.composite.opacity.clamp(0.0, 1.0);
                pose.part_multiply[p] = clamp_rgb(part.composite.multiply);
                pose.part_screen[p] = clamp_rgb(part.composite.screen);
            }
        }
        if any_composite_dirty {
            composite_states(&rig.render, &rig.parts, values, defaults, cells, pose);
        }

        prev_values.clear();
        prev_values.extend_from_slice(values);
        self.has_prev_eval = true;
        self.last_advanced_enabled = advanced_enabled;
        pose
    }
}
