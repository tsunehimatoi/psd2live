//! Evaluates a rig at parameter values: keyform grids, blend shapes, the deformer chain and influences,
//! producing every mesh's vertices in canvas pixels (y down) with its opacity, colors and draw order.

use crate::advanced::{Advanced, SIM};
use crate::rig::*;
use crate::warp::Lattice;
use std::sync::Arc as StdArc;

/// One axis' bracketing keys and the weight of the upper one.
#[derive(Clone, Copy)]
pub(crate) struct Span {
    pub(crate) lo: usize,
    pub(crate) hi: usize,
    pub(crate) t: f32,
}

/// Keyform grids take a key exactly when the value is this close to it; blend shapes do not snap.
const KEY_SNAP: f32 = 0.001;
/// Adjacent keys closer than this span treat the interpolation fraction as zero (matching `IrKeyGridEval`).
const EPS_SPAN: f32 = 0.0015;

#[inline]
pub(crate) fn span(keys: &[f32], value: f32) -> Span {
    let len = keys.len();
    if len <= 1 || value < keys[0] + KEY_SNAP {
        return Span { lo: 0, hi: 0, t: 0.0 };
    }
    // Scan left-to-right for the first key whose snap window extends past `value`, so duplicate
    // or sub-`KEY_SNAP` adjacent keys always resolve to the leftmost matching key (matching `IrKeyGridEval`).
    let hi = if len <= 8 {
        let mut i = 1;
        while i < len && keys[i] + KEY_SNAP <= value {
            i += 1;
        }
        i
    } else {
        1 + keys[1..].partition_point(|&k| k + KEY_SNAP <= value)
    };
    if hi >= len {
        return Span { lo: len - 1, hi: len - 1, t: 0.0 };
    }
    if value <= keys[hi] - KEY_SNAP {
        let width = keys[hi] - keys[hi - 1];
        let t = if width >= EPS_SPAN { (value - keys[hi - 1]) / width } else { 0.0 };
        return Span { lo: hi - 1, hi, t };
    }
    Span { lo: hi, hi, t: 0.0 }
}

#[inline]
fn bracket_index(keys: &[f32], value: f32) -> usize {
    let last = keys.len() - 1;
    if keys.len() <= 8 {
        let mut j = 0;
        while j + 1 < last && keys[j + 1] <= value {
            j += 1;
        }
        j
    } else {
        // Binary search: largest j in 0..last with keys[j] <= value.
        let pos = keys.partition_point(|&k| k <= value);
        pos.saturating_sub(1).min(last - 1)
    }
}

#[inline]
fn span_exact(keys: &[f32], value: f32) -> Span {
    let last = keys.len() - 1;
    if last == 0 || value <= keys[0] {
        return Span { lo: 0, hi: 0, t: 0.0 };
    }
    if value >= keys[last] {
        return Span { lo: last, hi: last, t: 0.0 };
    }
    let j = bracket_index(keys, value);
    let width = keys[j + 1] - keys[j];
    let t = if width > 0.0 { (value - keys[j]) / width } else { 0.0 };
    Span { lo: j, hi: j + 1, t }
}

/// The cells of [grid] that contribute at [values] and their weights. A missing cell of a sparse grid
/// contributes a zero form: no offset for a mesh, the origin for a deformer's absolute forms.
///
/// Axes sitting directly on a key (`lo == hi`, `t == 0`, or `t == 1`) are folded into `base_index` up front,
/// so only strictly interpolated axes (`0 < t < 1`) expand corners (`2^k` instead of `2^n`).
///
/// Returns the weight that falls on missing cells.
fn weights<F>(grid: &Grid<F>, values: &[f32], out: &mut Vec<(usize, f32)>) -> f32 {
    out.clear();
    if grid.axes.is_empty() {
        out.push((0, 1.0));
        return 0.0;
    }
    let n = grid.axes.len().min(16);
    let mut base_index = 0usize;
    let mut active_deltas = [(0usize, 0.0f32); 16];
    let mut active_count = 0usize;

    for (i, axis) in grid.axes.iter().take(n).enumerate() {
        let s = span(&axis.keys, values[axis.parameter]);
        let stride = grid.strides[i];
        if s.lo == s.hi || s.t <= 0.0 {
            base_index += s.lo * stride;
        } else if s.t >= 1.0 {
            base_index += s.hi * stride;
        } else {
            base_index += s.lo * stride;
            active_deltas[active_count] = ((s.hi - s.lo) * stride, s.t);
            active_count += 1;
        }
    }

    if active_count == 0 {
        let cell = grid.dense[base_index];
        if cell == u32::MAX {
            return 1.0;
        }
        out.push((cell as usize, 1.0));
        return 0.0;
    }

    let mut missing = 0.0f32;
    for corner in 0..(1usize << active_count) {
        let mut weight = 1.0f32;
        let mut index = base_index;
        for (i, &(delta_stride, t)) in active_deltas[..active_count].iter().enumerate() {
            if (corner >> i) & 1 == 1 {
                weight *= t;
                index += delta_stride;
            } else {
                weight *= 1.0 - t;
            }
        }
        if weight <= 0.0 {
            continue;
        }
        let cell = grid.dense[index];
        if cell != u32::MAX {
            out.push((cell as usize, weight));
        } else {
            missing += weight;
        }
    }
    missing
}

/// Whether [value] lies within [keys]'s authored span (with `KEY_SNAP` tolerance at both ends), matching `bindBracket`.
#[inline]
fn axis_in_range(keys: &[f32], value: f32) -> bool {
    match keys.len() {
        0 => true,
        1 => value > keys[0] - KEY_SNAP && value < keys[0] + KEY_SNAP,
        n => value >= keys[0] - KEY_SNAP && value < keys[n - 1] + KEY_SNAP,
    }
}

/// Whether every controlling axis of [grid] is within its authored key range at [values].
#[inline]
fn grid_in_range<F>(grid: &Grid<F>, values: &[f32]) -> bool {
    grid.axes.iter().all(|axis| axis_in_range(&axis.keys, values[axis.parameter]))
}

#[inline]
fn clamp_rgb(c: Rgb) -> Rgb {
    [c[0].clamp(0.0, 1.0), c[1].clamp(0.0, 1.0), c[2].clamp(0.0, 1.0)]
}

#[inline]
fn multiply_rgb(local: Rgb, parent: Rgb) -> Rgb {
    [
        (local[0] * parent[0]).clamp(0.0, 1.0),
        (local[1] * parent[1]).clamp(0.0, 1.0),
        (local[2] * parent[2]).clamp(0.0, 1.0),
    ]
}

#[inline]
fn screen_rgb(local: Rgb, parent: Rgb) -> Rgb {
    [
        (local[0] + parent[0] - local[0] * parent[0]).clamp(0.0, 1.0),
        (local[1] + parent[1] - local[1] * parent[1]).clamp(0.0, 1.0),
        (local[2] + parent[2] - local[2] * parent[2]).clamp(0.0, 1.0),
    ]
}

/// The cell of a flag grid at or below [values] on every axis: flags hold until the next key.
fn floor_cell<F>(grid: &Grid<F>, values: &[f32]) -> Option<usize> {
    let mut index = 0;
    for (i, axis) in grid.axes.iter().enumerate() {
        let s = span(&axis.keys, values[axis.parameter]);
        index += s.lo * grid.strides[i];
    }
    let cell = grid.dense[index];
    if cell == u32::MAX {
        None
    } else {
        Some(cell as usize)
    }
}


/// Channel values of one object at a pose, starting from its static values.
#[derive(Clone, Copy)]
pub(crate) struct ChannelState {
    draw_order: f32,
    opacity: f32,
    multiply: Rgb,
    screen: Rgb,
    flip_x: bool,
    flip_y: bool,
}

fn apply_channels(channels: &Channels, values: &[f32], state: &mut ChannelState, scratch: &mut Vec<(usize, f32)>) {
    for (channel, grid) in channels {
        if !grid_in_range(grid, values) {
            continue;
        }
        if let Channel::FlipX | Channel::FlipY = channel {
            if let Some(cell) = floor_cell(grid, values) {
                if let ChannelValue::Flag(v) = grid.cells[cell].1 {
                    if *channel == Channel::FlipX {
                        state.flip_x = v
                    } else {
                        state.flip_y = v
                    }
                }
            }
            continue;
        }
        weights(grid, values, scratch);
        let mut scalar = 0.0;
        let mut color = [0.0f32; 3];
        for &(cell, w) in scratch.iter() {
            match grid.cells[cell].1 {
                ChannelValue::Scalar(v) => scalar += v * w,
                ChannelValue::Color(c) => {
                    for k in 0..3 {
                        color[k] += c[k] * w
                    }
                }
                ChannelValue::Flag(_) => {}
            }
        }
        match channel {
            Channel::DrawOrder => state.draw_order = scalar,
            Channel::Opacity => state.opacity = scalar,
            Channel::GlueIntensity => {}
            Channel::MultiplyColor => state.multiply = color,
            Channel::ScreenColor => state.screen = color,
            Channel::FlipX | Channel::FlipY => {}
        }
    }
}

/// Moves channel values toward a blend shape's targets by [w], from the values before any shape.
fn toward(state: &mut ChannelState, base: &ChannelState, opacity: f32, draw_order: Option<f32>, multiply: Rgb, screen: Rgb, w: f32) {
    state.opacity += (opacity - base.opacity) * w;
    if let Some(d) = draw_order {
        state.draw_order += (d - base.draw_order) * w;
    }
    for k in 0..3 {
        state.multiply[k] += (multiply[k] - base.multiply[k]) * w;
        state.screen[k] += (screen[k] - base.screen[k]) * w;
    }
}

fn piecewise(points: &[(f32, f32)], x: f32) -> f32 {
    match points {
        [] => 1.0,
        [only] => only.1,
        _ => {
            if x <= points[0].0 {
                return points[0].1;
            }
            if x >= points[points.len() - 1].0 {
                return points[points.len() - 1].1;
            }
            let mut lower = 0usize;
            while lower + 1 < points.len() && points[lower + 1].0 <= x {
                lower += 1;
            }
            if lower + 1 >= points.len() {
                return points[points.len() - 1].1;
            }
            let (x0, w0) = points[lower];
            let (x1, w1) = points[lower + 1];
            let width = x1 - x0;
            if width > 0.0 {
                w0 + ((x - x0) / width) * (w1 - w0)
            } else {
                w0
            }
        }
    }
}

/// The shapes a binding mixes at [values] with their weights (at most 2: lower and upper key), its limits applied.
/// Keys without a shape, and the neutral key, add nothing.
#[inline]
fn blend<'a, S>(binding: &'a Binding<S>, values: &[f32]) -> ([Option<(&'a S, f32)>; 2], usize) {
    let s = span_exact(&binding.keys, values[binding.parameter]);
    let limit: f32 = binding
        .limits
        .iter()
        .map(|l| piecewise(&l.points, values[l.parameter]))
        .fold(1.0f32, f32::min);
    if limit <= 0.0 {
        return ([None, None], 0);
    }
    let mut out = [None, None];
    let mut count = 0;
    for (i, (key, weight)) in [(s.lo, 1.0 - s.t), (s.hi, s.t)].into_iter().enumerate() {
        if weight <= 0.0 || key == binding.neutral || (i == 1 && s.hi == s.lo) {
            continue;
        }
        if let Some(shape) = &binding.shapes[key] {
            out[count] = Some((shape, weight * limit));
            count += 1;
        }
    }
    (out, count)
}

/// A draw order as the sort key: clamped to `[0, 1000]`, plus a thousandth, floored, so nearly tied blended orders tie.
#[inline]
fn order_key(value: f32) -> i64 {
    (value.clamp(0.0, 1000.0) + 0.001).floor() as i64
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
        && pose.mesh_active.get(m).copied().unwrap_or(true)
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
}

/// Precomputed inverse of a bone's static bind-pose world transform `T_bind^-1`,
/// so steady-state frames compute `S = T_posed * T_bind^-1` without re-evaluating the bind tree.
#[derive(Clone, Copy, Debug)]
struct InverseBind {
    valid: bool,
    inv00: f32,
    inv01: f32,
    inv10: f32,
    inv11: f32,
    inv_tx: f32,
    inv_ty: f32,
}

impl InverseBind {
    const INVALID: InverseBind = InverseBind {
        valid: false,
        inv00: 0.0,
        inv01: 0.0,
        inv10: 0.0,
        inv11: 0.0,
        inv_tx: 0.0,
        inv_ty: 0.0,
    };

    fn from_bind_transform(bind: &Transform) -> InverseBind {
        let Transform::Rotation { origin: bo, angle: ba, scale: bs, flip_x: bfx, flip_y: bfy } = bind else {
            return Self::INVALID;
        };
        let (bsn, bcs) = ba.to_radians().sin_cos();
        let (bfx_s, bfy_s) = (if *bfx { -1.0 } else { 1.0 }, if *bfy { -1.0 } else { 1.0 });
        let (bc12, bc13, bc14, bc15) = (bcs * bs * bfx_s, bfy_s * bcs * bs, bfx_s * bs * bsn, -bsn * bs * bfy_s);
        let det = bc12 * bc13 - bc15 * bc14;
        if det.abs() < 1e-12 {
            return Self::INVALID;
        }
        let inv_det = 1.0 / det;
        let (inv00, inv01, inv10, inv11) = (bc13 * inv_det, -bc15 * inv_det, -bc14 * inv_det, bc12 * inv_det);
        let inv_tx = -(inv00 * bo[0] + inv01 * bo[1]);
        let inv_ty = -(inv10 * bo[0] + inv11 * bo[1]);
        InverseBind { valid: true, inv00, inv01, inv10, inv11, inv_tx, inv_ty }
    }
}

/// Per-bone skinning delta transform `S = T_posed * T_bind^-1` in canvas space (Y down),
/// carrying both 2D affine coefficients (`SKIN_LBS`) and 2D unit dual quaternion + scale (`SKIN_DQS`).
#[derive(Clone, Copy, Debug)]
struct BoneSkinTransform {
    a00: f32, a01: f32, a10: f32, a11: f32, tx: f32, ty: f32,
    rw: f32, rz: f32, dx: f32, dy: f32, scale: f32,
}

impl BoneSkinTransform {
    const IDENTITY: BoneSkinTransform = BoneSkinTransform {
        a00: 1.0, a01: 0.0, a10: 0.0, a11: 1.0, tx: 0.0, ty: 0.0,
        rw: 1.0, rz: 0.0, dx: 0.0, dy: 0.0, scale: 1.0,
    };

    #[inline]
    fn apply_affine(&self, x: f32, y: f32) -> [f32; 2] {
        [self.a00 * x + self.a01 * y + self.tx, self.a10 * x + self.a11 * y + self.ty]
    }

    #[inline]
    fn from_inv_bind(inv: &InverseBind, posed: &Transform) -> BoneSkinTransform {
        if !inv.valid {
            return Self::IDENTITY;
        }
        let Transform::Rotation { origin: po, angle: pa, scale: ps, flip_x: pfx, flip_y: pfy } = posed else {
            return Self::IDENTITY;
        };
        let (psn, pcs) = pa.to_radians().sin_cos();
        let (pfx_s, pfy_s) = (if *pfx { -1.0 } else { 1.0 }, if *pfy { -1.0 } else { 1.0 });
        let (pc12, pc13, pc14, pc15) = (pcs * ps * pfx_s, pfy_s * pcs * ps, pfx_s * ps * psn, -psn * ps * pfy_s);

        let a00 = pc12 * inv.inv00 + pc15 * inv.inv10;
        let a01 = pc12 * inv.inv01 + pc15 * inv.inv11;
        let a10 = pc14 * inv.inv00 + pc13 * inv.inv10;
        let a11 = pc14 * inv.inv01 + pc13 * inv.inv11;
        let tx = pc12 * inv.inv_tx + pc15 * inv.inv_ty + po[0];
        let ty = pc14 * inv.inv_tx + pc13 * inv.inv_ty + po[1];

        let scale_raw = (a00 as f64).hypot(a10 as f64) as f32;
        let scale = if scale_raw > 1e-8 { scale_raw } else { 1.0 };
        let half = (a10 as f64).atan2(a00 as f64) * 0.5;
        let rw = half.cos() as f32;
        let rz = half.sin() as f32;
        let dx = 0.5 * (tx * rw + ty * rz);
        let dy = 0.5 * (ty * rw - tx * rz);
        BoneSkinTransform { a00, a01, a10, a11, tx, ty, rw, rz, dx, dy, scale }
    }
}

/// Borrows `(&transforms[parent], &mut transforms[idx])` without cloning any `Transform::Warp` buffer.
#[inline]
fn split_parent_child(transforms: &mut [Transform], parent: Option<usize>, idx: usize) -> (Option<&Transform>, &mut Transform) {
    match parent {
        None => (None, &mut transforms[idx]),
        Some(p) if p < idx => {
            let (left, right) = transforms.split_at_mut(idx);
            (Some(&left[p]), &mut right[0])
        }
        Some(p) if p > idx => {
            let (left, right) = transforms.split_at_mut(p);
            (Some(&right[0]), &mut left[idx])
        }
        // Degenerate self-parent guard (cannot happen in valid acyclic rigs).
        Some(_) => (None, &mut transforms[idx]),
    }
}

/// Structural fingerprint of a [`Rig`] used to detect rig swaps or in-place topology mutations in tests.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct RigFingerprint {
    rig_ptr: usize,
    params_ptr: usize,
    params_len: usize,
    deformers_ptr: usize,
    deformers_len: usize,
    bones_ptr: usize,
    bones_len: usize,
    meshes_ptr: usize,
    meshes_len: usize,
    parts_ptr: usize,
    parts_len: usize,
    transform_order_ptr: usize,
    transform_order_len: usize,
    ext_counts: (usize, usize, usize, usize),
    topology_hash: u64,
}

impl RigFingerprint {
    #[inline]
    fn mix(h: &mut u64, v: u64) {
        *h ^= v;
        *h = h.wrapping_mul(0x100000001b3);
    }

    fn of(rig: &Rig) -> RigFingerprint {
        let mut h = 0xcbf29ce484222325u64;
        for d in &rig.deformers {
            Self::mix(&mut h, d.parent.map_or(u64::MAX, |p| p as u64));
            Self::mix(&mut h, d.part.map_or(u64::MAX, |p| p as u64));
        }
        for b in &rig.bones {
            Self::mix(&mut h, b.parent.map_or(u64::MAX, |p| p as u64));
            Self::mix(&mut h, b.enabled as u64);
        }
        for m in &rig.meshes {
            Self::mix(&mut h, m.parent.map_or(u64::MAX, |p| p as u64));
            Self::mix(&mut h, m.slice_of.map_or(u64::MAX, |s| s as u64));
            Self::mix(&mut h, m.influences.len() as u64);
            Self::mix(&mut h, m.influences.as_ptr() as usize as u64);
        }
        RigFingerprint {
            rig_ptr: rig as *const Rig as usize,
            params_ptr: rig.parameters.as_ptr() as usize,
            params_len: rig.parameters.len(),
            deformers_ptr: rig.deformers.as_ptr() as usize,
            deformers_len: rig.deformers.len(),
            bones_ptr: rig.bones.as_ptr() as usize,
            bones_len: rig.bones.len(),
            meshes_ptr: rig.meshes.as_ptr() as usize,
            meshes_len: rig.meshes.len(),
            parts_ptr: rig.parts.as_ptr() as usize,
            parts_len: rig.parts.len(),
            transform_order_ptr: rig.transform_order.as_ptr() as usize,
            transform_order_len: rig.transform_order.len(),
            ext_counts: (
                rig.extensions.arcs.len(),
                rig.extensions.skins.len(),
                rig.extensions.simulations.len(),
                rig.extensions.virtual_bones.len(),
            ),
            topology_hash: h,
        }
    }
}

/// Static per-rig evaluation plan: precomputed inverse bind matrices and CSR parameter dependency tables.
/// Immutable once built and safe to share across [`Evaluator`] instances via `Arc<EvalPlan>`.
pub(crate) struct EvalPlan {
    defaults: Vec<f32>,
    bone_inv_binds: Vec<InverseBind>,
    param_transforms_offsets: Vec<u32>,
    param_transforms: Vec<u32>,
    param_meshes_offsets: Vec<u32>,
    param_meshes: Vec<u32>,
    param_parts_offsets: Vec<u32>,
    param_parts: Vec<u32>,
    param_affects_composite: Vec<bool>,
    transform_meshes_offsets: Vec<u32>,
    transform_meshes: Vec<u32>,
    mesh_slices_offsets: Vec<u32>,
    mesh_slices: Vec<u32>,
    sim_target_meshes: Vec<u32>,
    has_part_channels: bool,
    part_parent: Vec<Option<usize>>,
    part_topo: Vec<usize>,
    mesh_part: Vec<Option<usize>>,
}

fn flatten_csr(mut lists: Vec<Vec<u32>>) -> (Vec<u32>, Vec<u32>) {
    let mut offsets = Vec::with_capacity(lists.len() + 1);
    let mut total = 0usize;
    for list in &mut lists {
        list.sort_unstable();
        list.dedup();
        total += list.len();
    }
    let mut data = Vec::with_capacity(total);
    offsets.push(0);
    for list in lists {
        data.extend_from_slice(&list);
        offsets.push(data.len() as u32);
    }
    (offsets, data)
}

fn visit_grid_params<F>(grid: &Grid<F>, visit: &mut impl FnMut(usize)) {
    for axis in &grid.axes {
        visit(axis.parameter);
    }
}

fn visit_channels_params(channels: &Channels, visit: &mut impl FnMut(usize)) {
    for (_, grid) in channels {
        visit_grid_params(grid, visit);
    }
}

fn visit_bindings_params<S>(bindings: &[Binding<S>], visit: &mut impl FnMut(usize)) {
    for b in bindings {
        visit(b.parameter);
        for lim in &b.limits {
            visit(lim.parameter);
        }
    }
}

fn visit_deformer_params(d: &Deformer, visit: &mut impl FnMut(usize)) {
    visit_channels_params(&d.channels, visit);
    match &d.kind {
        DeformerKind::Warp { lattice, shapes, .. } => {
            if let Some(g) = lattice {
                visit_grid_params(g, visit);
            }
            visit_bindings_params(shapes, visit);
        }
        DeformerKind::Rotation { pivot, shapes, .. } => {
            if let Some(g) = pivot {
                visit_grid_params(g, visit);
            }
            visit_bindings_params(shapes, visit);
        }
    }
}

impl EvalPlan {
    pub(crate) fn build(rig: &Rig) -> EvalPlan {
        let param_count = rig.parameters.len();
        let deformer_count = rig.deformers.len();
        let bone_count = rig.bones.len();
        let total_transforms = deformer_count + bone_count;
        let mesh_count = rig.meshes.len();

        let defaults: Vec<f32> = rig.parameters.iter().map(|p| p.normalize(p.default)).collect();

        // Precompute static bind-pose inverse matrices once per rig when native bones exist.
        let bone_inv_binds = if bone_count > 0 {
            let mut bind_transforms = Vec::with_capacity(total_transforms);
            for _ in 0..total_transforms {
                bind_transforms.push(Transform::Rotation {
                    origin: [0.0, 0.0],
                    angle: 0.0,
                    scale: 1.0,
                    flip_x: false,
                    flip_y: false,
                });
            }
            let mut cells = Vec::new();
            let mut scratch_base = Vec::new();
            let mut bind_active = vec![true; total_transforms];
            let iter_order = |idx: usize| -> usize {
                if rig.transform_order.len() == total_transforms {
                    rig.transform_order[idx]
                } else {
                    idx
                }
            };
            for step in 0..total_transforms {
                let idx = iter_order(step);
                if idx < deformer_count {
                    let d = &rig.deformers[idx];
                    let safe_parent = d.parent.filter(|&p| p < total_transforms);
                    let (parent_t, slot) = split_parent_child(&mut bind_transforms, safe_parent, idx);
                    deformer_frame_in_place(d, parent_t, &defaults, &defaults, &mut cells, &mut scratch_base, None, slot);
                    let geom_in_range = match &d.kind {
                        DeformerKind::Warp { lattice, .. } => lattice.as_ref().map_or(true, |g| grid_in_range(g, &defaults)),
                        DeformerKind::Rotation { pivot, .. } => pivot.as_ref().map_or(true, |g| grid_in_range(g, &defaults)),
                    };
                    let parent_active = safe_parent.map_or(true, |p| bind_active[p]);
                    bind_active[idx] = parent_active && geom_in_range;
                } else if idx < total_transforms {
                    let b = &rig.bones[idx - deformer_count];
                    let safe_parent = b.parent.filter(|&p| p < total_transforms);
                    let parent_t = safe_parent.map(|p| &bind_transforms[p]);
                    bind_transforms[idx] = bone_frame(b, parent_t, &defaults, &defaults, &mut cells);
                    let geom_in_range = b.pivot.as_ref().map_or(true, |g| grid_in_range(g, &defaults));
                    let parent_active = safe_parent.map_or(true, |p| bind_active[p]);
                    bind_active[idx] = b.enabled && parent_active && geom_in_range;
                }
            }
            (0..bone_count)
                .map(|bi| {
                    if bind_active[deformer_count + bi] {
                        InverseBind::from_bind_transform(&bind_transforms[deformer_count + bi])
                    } else {
                        InverseBind::INVALID
                    }
                })
                .collect()
        } else {
            Vec::new()
        };

        let mut p_transforms: Vec<Vec<u32>> = vec![Vec::new(); param_count];
        let mut p_meshes: Vec<Vec<u32>> = vec![Vec::new(); param_count];
        let mut p_parts: Vec<Vec<u32>> = vec![Vec::new(); param_count];
        let mut param_affects_composite = vec![false; param_count];
        let mut t_meshes: Vec<Vec<u32>> = vec![Vec::new(); total_transforms];
        let mut m_slices: Vec<Vec<u32>> = vec![Vec::new(); mesh_count];

        // 1. Deformer & Bone parameter dependencies.
        for (i, d) in rig.deformers.iter().enumerate() {
            visit_deformer_params(d, &mut |p| {
                if p < param_count {
                    p_transforms[p].push(i as u32);
                }
            });
        }
        for (bi, b) in rig.bones.iter().enumerate() {
            let idx = (deformer_count + bi) as u32;
            if let Some(g) = &b.pivot {
                visit_grid_params(g, &mut |p| {
                    if p < param_count {
                        p_transforms[p].push(idx);
                    }
                });
            }
            visit_bindings_params(&b.shapes, &mut |p| {
                if p < param_count {
                    p_transforms[p].push(idx);
                }
            });
        }
        for arc in &rig.extensions.arcs {
            if arc.deformer < deformer_count && arc.parameter < param_count {
                p_transforms[arc.parameter].push(arc.deformer as u32);
            }
        }

        // 2. Mesh parameter, transform, influence, and slice dependencies.
        for (m, mesh) in rig.meshes.iter().enumerate() {
            let m_u32 = m as u32;
            visit_channels_params(&mesh.channels, &mut |p| {
                if p < param_count {
                    p_meshes[p].push(m_u32);
                }
            });
            if let Some(host) = mesh.slice_of {
                visit_bindings_params(&mesh.slice_shapes, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
                if host < mesh_count {
                    m_slices[host].push(m_u32);
                    if let Some(hp) = rig.meshes[host].parent {
                        if hp < total_transforms {
                            t_meshes[hp].push(m_u32);
                        }
                    }
                }
                continue;
            }
            if let Some(g) = &mesh.offsets {
                visit_grid_params(g, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
            }
            visit_bindings_params(&mesh.shapes, &mut |p| {
                if p < param_count {
                    p_meshes[p].push(m_u32);
                }
            });
            if let Some(parent) = mesh.parent {
                if parent < total_transforms {
                    t_meshes[parent].push(m_u32);
                }
            }
            for inf in &mesh.influences {
                for track in &inf.intensity_channels {
                    visit_grid_params(track, &mut |p| {
                        if p < param_count {
                            p_meshes[p].push(m_u32);
                        }
                    });
                }
                for m_mod in &inf.intensity_modulators {
                    if let Some(g) = &m_mod.track {
                        visit_grid_params(g, &mut |p| {
                            if p < param_count {
                                p_meshes[p].push(m_u32);
                            }
                        });
                    }
                    visit_bindings_params(&m_mod.shapes, &mut |p| {
                        if p < param_count {
                            p_meshes[p].push(m_u32);
                        }
                    });
                }
                if let Some(g) = &inf.local_offsets {
                    visit_grid_params(g, &mut |p| {
                        if p < param_count {
                            p_meshes[p].push(m_u32);
                        }
                    });
                }
                visit_bindings_params(&inf.local_shapes, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
                match inf.source {
                    InfluenceSource::Bone(bi) => {
                        let t_idx = deformer_count + bi;
                        if t_idx < total_transforms {
                            t_meshes[t_idx].push(m_u32);
                        }
                    }
                    InfluenceSource::DeformerChain(Some(t_idx)) => {
                        if t_idx < total_transforms {
                            t_meshes[t_idx].push(m_u32);
                        }
                    }
                    InfluenceSource::DeformerChain(None) => {}
                }
            }
        }

        // 3. Advanced extensions (SKIN axes/bones/virtual_bones, SIM statics & target meshes).
        let total_with_vb = rig.deformer_count_with_bones();
        let mut vb_stack = Vec::new();
        let mut vb_seen = Vec::new();
        for skin in &rig.extensions.skins {
            let m = skin.mesh;
            if m >= mesh_count {
                continue;
            }
            let m_u32 = m as u32;
            for &(p, _) in &skin.axes {
                if p < param_count {
                    p_meshes[p].push(m_u32);
                }
            }
            vb_stack.clear();
            vb_stack.extend_from_slice(&skin.bones);
            if let Some(home) = rig.meshes[m].parent {
                vb_stack.push(home);
            }
            vb_seen.clear();
            vb_seen.resize(total_with_vb, false);
            while let Some(d_idx) = vb_stack.pop() {
                if d_idx >= total_with_vb || vb_seen[d_idx] {
                    continue;
                }
                vb_seen[d_idx] = true;
                let d = rig.deformer_or_bone(d_idx);
                visit_deformer_params(d, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
                for arc in &rig.extensions.arcs {
                    if arc.deformer == d_idx && arc.parameter < param_count {
                        p_meshes[arc.parameter].push(m_u32);
                    }
                }
                if let Some(parent) = d.parent {
                    vb_stack.push(parent);
                }
            }
        }

        let mut sim_target_meshes = Vec::new();
        for sim in &rig.extensions.simulations {
            for &(target_mesh, _) in &sim.targets {
                let host = rig.host_mesh_index(target_mesh);
                if host < mesh_count {
                    sim_target_meshes.push(host as u32);
                }
            }
            for (param, _, offsets) in &sim.statics {
                if *param < param_count {
                    for &(m, _) in offsets {
                        if m < mesh_count {
                            p_meshes[*param].push(m as u32);
                        }
                    }
                }
            }
        }
        sim_target_meshes.sort_unstable();
        sim_target_meshes.dedup();

        // 4. Part & isolated RenderGroup composite parameter dependencies + part hierarchy tables.
        let part_count = rig.parts.len();
        let has_part_channels = rig.parts.iter().any(|p| !p.channels.is_empty());
        let mut part_parent: Vec<Option<usize>> = Vec::new();
        let mut part_topo: Vec<usize> = Vec::new();
        let mut mesh_part: Vec<Option<usize>> = Vec::new();
        if has_part_channels {
            part_parent.resize(part_count, None);
            mesh_part.resize(mesh_count, None);
            for (pt, part) in rig.parts.iter().enumerate() {
                for child in &part.children {
                    match *child {
                        Child::Part(sub) if sub < part_count && sub != pt => {
                            if part_parent[sub].is_none() {
                                part_parent[sub] = Some(pt);
                            }
                        }
                        Child::Mesh(m) if m < mesh_count => {
                            if mesh_part[m].is_none() {
                                mesh_part[m] = Some(pt);
                            }
                        }
                        _ => {}
                    }
                }
            }
            // Topological parent-before-child order for parts (cycle-safe).
            let mut visited = vec![0u8; part_count];
            part_topo.reserve(part_count);
            fn topo_visit(
                p: usize,
                part_parent: &[Option<usize>],
                visited: &mut [u8],
                out: &mut Vec<usize>,
            ) {
                if visited[p] != 0 {
                    return;
                }
                visited[p] = 1;
                if let Some(par) = part_parent[p] {
                    topo_visit(par, part_parent, visited, out);
                }
                visited[p] = 2;
                out.push(p);
            }
            for p in 0..part_count {
                topo_visit(p, &part_parent, &mut visited, &mut part_topo);
            }
        }
        let mut part_deformers: Vec<Vec<u32>> = Vec::new();
        if has_part_channels {
            part_deformers.resize_with(part_count, Vec::new);
            for (di, d) in rig.deformers.iter().enumerate() {
                if let Some(p) = d.part {
                    if p < part_count {
                        part_deformers[p].push(di as u32);
                    }
                }
            }
            for (bi, b) in rig.bones.iter().enumerate() {
                if let Some(p) = b.part {
                    if p < part_count {
                        part_deformers[p].push((deformer_count + bi) as u32);
                    }
                }
            }
        }
        let mut desc_meshes = Vec::new();
        let mut desc_transforms = Vec::new();
        let mut desc_stack = Vec::new();
        let mut desc_seen = Vec::new();
        for (pt, part) in rig.parts.iter().enumerate() {
            let pt_u32 = pt as u32;
            if !part.channels.is_empty() {
                desc_meshes.clear();
                desc_transforms.clear();
                desc_stack.clear();
                desc_seen.clear();
                desc_seen.resize(part_count, false);
                desc_stack.push(pt);
                while let Some(cur) = desc_stack.pop() {
                    if cur >= part_count || std::mem::replace(&mut desc_seen[cur], true) {
                        continue;
                    }
                    desc_transforms.extend_from_slice(&part_deformers[cur]);
                    for child in &rig.parts[cur].children {
                        match *child {
                            Child::Mesh(m) if m < mesh_count => desc_meshes.push(m as u32),
                            Child::Part(sub) if sub < part_count => desc_stack.push(sub),
                            _ => {}
                        }
                    }
                }
                visit_channels_params(&part.channels, &mut |p| {
                    if p < param_count {
                        p_parts[p].push(pt_u32);
                        p_meshes[p].extend_from_slice(&desc_meshes);
                        p_transforms[p].extend_from_slice(&desc_transforms);
                    }
                });
            }
            visit_bindings_params(&part.shapes, &mut |p| {
                if p < param_count {
                    p_parts[p].push(pt_u32);
                }
            });
        }
        fn collect_composite_deps(
            g: &RenderGroup,
            parts: &[Part],
            param_affects_composite: &mut [bool],
        ) {
            if let (Some(pt), Some(_)) = (g.part, &g.composite) {
                visit_channels_params(&g.channels, &mut |p| {
                    if let Some(slot) = param_affects_composite.get_mut(p) {
                        *slot = true;
                    }
                });
                if let Some(part) = parts.get(pt) {
                    visit_bindings_params(&part.shapes, &mut |p| {
                        if let Some(slot) = param_affects_composite.get_mut(p) {
                            *slot = true;
                        }
                    });
                }
            }
            for child in &g.children {
                if let RenderNode::Group(cg) = child {
                    collect_composite_deps(cg, parts, param_affects_composite);
                }
            }
        }
        collect_composite_deps(&rig.render, &rig.parts, &mut param_affects_composite);

        let (param_transforms_offsets, param_transforms) = flatten_csr(p_transforms);
        let (param_meshes_offsets, param_meshes) = flatten_csr(p_meshes);
        let (param_parts_offsets, param_parts) = flatten_csr(p_parts);
        let (transform_meshes_offsets, transform_meshes) = flatten_csr(t_meshes);
        let (mesh_slices_offsets, mesh_slices) = flatten_csr(m_slices);

        EvalPlan {
            defaults,
            bone_inv_binds,
            param_transforms_offsets,
            param_transforms,
            param_meshes_offsets,
            param_meshes,
            param_parts_offsets,
            param_parts,
            param_affects_composite,
            transform_meshes_offsets,
            transform_meshes,
            mesh_slices_offsets,
            mesh_slices,
            sim_target_meshes,
            has_part_channels,
            part_parent,
            part_topo,
            mesh_part,
        }
    }

    #[inline]
    fn param_transforms(&self, p: usize) -> &[u32] {
        let s = self.param_transforms_offsets[p] as usize;
        let e = self.param_transforms_offsets[p + 1] as usize;
        &self.param_transforms[s..e]
    }

    #[inline]
    fn param_meshes(&self, p: usize) -> &[u32] {
        let s = self.param_meshes_offsets[p] as usize;
        let e = self.param_meshes_offsets[p + 1] as usize;
        &self.param_meshes[s..e]
    }

    #[inline]
    fn param_parts(&self, p: usize) -> &[u32] {
        let s = self.param_parts_offsets[p] as usize;
        let e = self.param_parts_offsets[p + 1] as usize;
        &self.param_parts[s..e]
    }

    #[inline]
    fn transform_meshes(&self, t: usize) -> &[u32] {
        let s = self.transform_meshes_offsets[t] as usize;
        let e = self.transform_meshes_offsets[t + 1] as usize;
        &self.transform_meshes[s..e]
    }

    #[inline]
    fn mesh_slices(&self, m: usize) -> &[u32] {
        let s = self.mesh_slices_offsets[m] as usize;
        let e = self.mesh_slices_offsets[m + 1] as usize;
        &self.mesh_slices[s..e]
    }
}

/// Per-vertex accumulator for Dual Quaternion Skinning (`SKIN_DQS`), packed for cache locality.
#[derive(Clone, Copy, Default)]
struct DqsAccum {
    total_w: f32,
    rw: f32,
    rz: f32,
    dx: f32,
    dy: f32,
    scale: f32,
    ref_rw: f32,
    ref_rz: f32,
    has_ref: bool,
}

/// Reusable scratch buffers for [`apply_influences`] so steady-state skinning and weighted-sum passes allocate nothing.
#[derive(Default)]
struct InfluenceScratch {
    phis: Vec<f32>,
    dqs: Vec<DqsAccum>,
    lbs_w: Vec<f32>,
    lbs_accum: Vec<f32>,
    delta_accum: Vec<f32>,
    /// The vertices one influence moves, in its source's space.
    local: Vec<f32>,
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
    /// `apply_pose_overrides` mutations between frames never accumulate or stick.
    base_mesh_opacity: Vec<f32>,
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
        base_mesh_multiply.resize(mesh_count, WHITE);
        base_mesh_screen.resize(mesh_count, BLACK);

        for (m, mesh) in rig.meshes.iter().enumerate() {
            if !full_eval && !dirty_meshes[m] {
                pose.opacity[m] = base_mesh_opacity[m];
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
                let active = pose.mesh_active.get(host).copied().unwrap_or(true) && part_ok;
                pose.mesh_active[m] = active;
                let host_parent = rig.meshes[host].parent;
                let inherited_op = host_parent.map_or(1.0, |p| pose.deformer_opacity[p]);
                let inherited_mul = host_parent.map_or(WHITE, |p| pose.deformer_multiply[p]);
                let inherited_scr = host_parent.map_or(BLACK, |p| pose.deformer_screen[p]);
                let op = if active { (state.opacity.max(0.0) * inherited_op).clamp(0.0, 1.0) } else { 0.0 };
                let mul = multiply_rgb(clamp_rgb(state.multiply), inherited_mul);
                let scr = screen_rgb(clamp_rgb(state.screen), inherited_scr);
                pose.opacity[m] = op;
                pose.draw_order[m] = (state.draw_order.clamp(0.0, 1000.0) + 0.001).floor();
                pose.multiply[m] = mul;
                pose.screen[m] = scr;
                base_mesh_opacity[m] = op;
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
            let mul = multiply_rgb(clamp_rgb(state.multiply), inherited_mul);
            let scr = screen_rgb(clamp_rgb(state.screen), inherited_scr);
            pose.opacity[m] = op;
            pose.draw_order[m] = (state.draw_order.clamp(0.0, 1000.0) + 0.001).floor();
            pose.multiply[m] = mul;
            pose.screen[m] = scr;
            base_mesh_opacity[m] = op;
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

/// Evaluates [d] directly into an existing [slot], reusing `Transform::Warp`'s `Vec<f32>` buffer across frames.
fn deformer_frame_in_place(
    d: &Deformer,
    parent: Option<&Transform>,
    values: &[f32],
    defaults: &[f32],
    cells: &mut Vec<(usize, f32)>,
    scratch_base: &mut Vec<f32>,
    arc: Option<&Arc>,
    slot: &mut Transform,
) -> ChannelState {
    let mut state = deformer_state(d, values, cells);
    match &d.kind {
        DeformerKind::Warp { columns, rows, bilinear, lattice, shapes } => {
            let len = (columns + 1) * (rows + 1) * 2;
            let parent_scale = match parent {
                Some(Transform::Warp { scale, .. }) | Some(Transform::Rotation { scale, .. }) => *scale,
                None => 1.0,
            };
            if !matches!(slot, Transform::Warp { .. }) {
                *slot = Transform::Warp { points: Vec::with_capacity(len), columns: *columns, rows: *rows, bilinear: *bilinear, scale: parent_scale };
            }
            if let Transform::Warp { points, columns: sc, rows: sr, bilinear: sb, scale: ss } = slot {
                *sc = *columns;
                *sr = *rows;
                *sb = *bilinear;
                *ss = parent_scale;
                lattice_points_into(lattice.as_ref(), len, values, cells, points);
                if !shapes.is_empty() {
                    let base = deformer_state(d, defaults, cells);
                    if lattice.as_ref().is_some_and(|g| grid_in_range(g, defaults)) {
                        lattice_points_into(lattice.as_ref(), len, defaults, cells, scratch_base);
                    } else {
                        scratch_base.clear();
                        scratch_base.resize(len, 0.0);
                    }
                    for binding in shapes {
                        let (blended, count) = blend(binding, values);
                        for (s, w) in blended[..count].iter().flatten() {
                            for ((o, v), b) in points.iter_mut().zip(&s.points).zip(&*scratch_base) {
                                *o += (v - b) * *w;
                            }
                            toward(&mut state, &base, s.opacity, None, s.multiply, s.screen, *w);
                        }
                    }
                    state.opacity = state.opacity.clamp(0.0, 1.0);
                }
                if let Some(parent) = parent {
                    parent.apply_slice(points);
                }
            }
        }
        DeformerKind::Rotation { base_angle, pivot, shapes, .. } => {
            let mut p = pivot_at(pivot.as_ref(), values, cells);
            if !shapes.is_empty() {
                let base = deformer_state(d, defaults, cells);
                let b = if pivot.as_ref().is_some_and(|g| grid_in_range(g, defaults)) {
                    pivot_at(pivot.as_ref(), defaults, cells)
                } else {
                    Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }
                };
                for binding in shapes {
                    let (blended, count) = blend(binding, values);
                    for (s, w) in blended[..count].iter().flatten() {
                        p.x += (s.pivot.x - b.x) * *w;
                        p.y += (s.pivot.y - b.y) * *w;
                        p.angle += (s.pivot.angle - b.angle) * *w;
                        p.scale += (s.pivot.scale - b.scale) * *w;
                        toward(&mut state, &base, s.opacity, None, s.multiply, s.screen, *w);
                    }
                }
                state.opacity = state.opacity.clamp(0.0, 1.0);
            }
            if let (Some(arc), Some(grid)) = (arc, pivot) {
                along_arc(grid, arc, values, &mut p);
            }
            *slot = rotation_frame(parent, p, *base_angle, state.flip_x, state.flip_y);
        }
    }
    state
}

/// A deformer's frame and channel state at [values], under its parent's frame. With an [arc], its keyed pivot
/// positions are interpolated along that circle.
pub(crate) fn deformer_frame(
    d: &Deformer, parent: Option<&Transform>, values: &[f32], defaults: &[f32], cells: &mut Vec<(usize, f32)>, arc: Option<&Arc>,
) -> (Transform, ChannelState) {
    let mut slot = Transform::Rotation { origin: [0.0, 0.0], angle: 0.0, scale: 1.0, flip_x: false, flip_y: false };
    let mut scratch_base = Vec::new();
    let state = deformer_frame_in_place(d, parent, values, defaults, cells, &mut scratch_base, arc, &mut slot);
    (slot, state)
}

/// Moves a pivot from the chord between its two bracketing keys onto the circle about [arc]'s center,
/// turning and scaling the radius in step with the key weight.
fn along_arc(grid: &Grid<Pivot>, arc: &Arc, values: &[f32], p: &mut Pivot) {
    let s = span(&grid.axes[0].keys, values[arc.parameter]);
    let (lo, hi) = (grid.dense[s.lo], grid.dense[s.hi]);
    if s.lo == s.hi || lo == u32::MAX || hi == u32::MAX {
        return;
    }
    let (a, b) = (grid.cells[lo as usize].1, grid.cells[hi as usize].1);
    let [cx, cy] = arc.center;
    let (ra, rb) = ((a.x - cx).hypot(a.y - cy), (b.x - cx).hypot(b.y - cy));
    let start = (a.y - cy).atan2(a.x - cx);
    let mut turn = (b.y - cy).atan2(b.x - cx) - start;
    if turn > std::f32::consts::PI {
        turn -= std::f32::consts::TAU;
    } else if turn < -std::f32::consts::PI {
        turn += std::f32::consts::TAU;
    }
    let (angle, radius) = (start + turn * s.t, ra + (rb - ra) * s.t);
    let chord = (a.x + (b.x - a.x) * s.t, a.y + (b.y - a.y) * s.t);
    p.x += cx + radius * angle.cos() - chord.0;
    p.y += cy + radius * angle.sin() - chord.1;
}

/// Moves vertices from rest by weighted offsets: `rest + Σ wᵢ·Δᵢ`, where the weights add up to 1.
///
/// A rest and its offsets can be thousands of pixels large while the place they add up to is a lattice coordinate
/// within 0..1: rigs imported from `.cmo3` rest in canvas pixels under a warp too. Added one by one, they would leave
/// the rounding of those pixels on the coordinate, and the warp scales it up to a pixel. So the sum is taken around the
/// first offsets, `(rest + Δ₀) + Σ wᵢ·(Δᵢ - Δ₀)`: the pixels cancel before anything is weighted.
struct OffsetSum<'o, 'r> {
    /// The vertices, at rest until the first pass over them.
    out: &'o mut [f32],
    first: Option<&'r [f32]>,
    /// The share of `first` the next pass adds: all of it once, less the weight of keys without offsets, which hold
    /// the vertices at rest. Exactly 1 when every key has offsets, so no rounding of the weights reaches the pixels.
    share: f32,
    /// The other offsets the next pass adds, with their weights.
    batch: [(&'r [f32], f32); OFFSETS_PER_PASS],
    batched: usize,
}

/// The offsets [OffsetSum] adds in one pass over the vertices, besides the first.
const OFFSETS_PER_PASS: usize = 4;

impl<'o, 'r> OffsetSum<'o, 'r> {
    fn new(out: &'o mut [f32]) -> Self {
        OffsetSum { out, first: None, share: 0.0, batch: [(&[], 0.0); OFFSETS_PER_PASS], batched: 0 }
    }

    /// A key without offsets.
    #[inline]
    fn hold(&mut self, weight: f32) {
        self.share -= weight;
    }

    #[inline]
    fn add(&mut self, offsets: &'r [f32], weight: f32) {
        let Some(offsets) = offsets.get(..self.out.len()) else {
            // None at all, or not for every vertex: what is missing stays at rest.
            self.hold(weight);
            for (o, d) in self.out.iter_mut().zip(offsets) {
                *o += d * weight;
            }
            return;
        };
        if self.first.is_none() {
            self.first = Some(offsets);
            self.share += 1.0;
            return;
        }
        self.batch[self.batched] = (offsets, weight);
        self.batched += 1;
        if self.batched == OFFSETS_PER_PASS {
            self.pass();
        }
    }

    /// Adds [scale] of what [grid] holds at [values].
    fn add_grid(&mut self, grid: &'r Grid<Vec<f32>>, values: &[f32], scale: f32, cells: &mut Vec<(usize, f32)>) {
        let missing = weights(grid, values, cells);
        self.hold(missing * scale);
        for &(cell, w) in cells.iter() {
            self.add(&grid.cells[cell].1, w * scale);
        }
    }

    /// Takes the default pose's offsets back out [weight] times: a blend shape's offsets are targets that replace them.
    fn replace_default(&mut self, grid: Option<&'r Grid<Vec<f32>>>, defaults: &[f32], weight: f32, cells: &mut Vec<(usize, f32)>) {
        if weight == 0.0 {
            return;
        }
        match grid {
            Some(grid) if grid_in_range(grid, defaults) => self.add_grid(grid, defaults, -weight, cells),
            _ => self.hold(-weight),
        }
    }

    fn finish(mut self) {
        if self.batched > 0 || self.share != 0.0 {
            self.pass();
        }
    }

    fn pass(&mut self) {
        let Some(first) = self.first else { return };
        let share = std::mem::take(&mut self.share);
        let batch = self.batch;
        match std::mem::take(&mut self.batched) {
            0 => add_around(self.out, first, share, []),
            1 => add_around(self.out, first, share, [batch[0]]),
            2 => add_around(self.out, first, share, [batch[0], batch[1]]),
            3 => add_around(self.out, first, share, [batch[0], batch[1], batch[2]]),
            _ => add_around(self.out, first, share, batch),
        }
    }
}

/// `out += share·first + Σ wᵢ·(Δᵢ - first)` over the [offsets], in one loop the compiler vectorizes.
fn add_around<const N: usize>(out: &mut [f32], first: &[f32], share: f32, offsets: [(&[f32], f32); N]) {
    let len = out.len();
    let first = &first[..len];
    let offsets = offsets.map(|(d, w)| (&d[..len], w));
    for k in 0..len {
        let mut sum = out[k] + first[k] * share;
        for (d, w) in &offsets {
            sum += (d[k] - first[k]) * w;
        }
        out[k] = sum;
    }
}

/// Moves [out] from rest by what [grid] holds at [values]. The sum of an [OffsetSum], without gathering what to add
/// first where the vertices are on a key or between those of up to three axes, as most meshes are.
fn add_keys(out: &mut [f32], grid: &Grid<Vec<f32>>, values: &[f32], cells: &mut Vec<(usize, f32)>) {
    let missing = weights(grid, values, cells);
    let key = |i: usize| (grid.cells[cells[i].0].1.as_slice(), cells[i].1);
    if cells.iter().all(|&(cell, _)| grid.cells[cell].1.len() >= out.len()) {
        let share = 1.0 - missing;
        match cells.len() {
            1 => return add_around(out, key(0).0, share, []),
            2 => return add_around(out, key(0).0, share, [key(1)]),
            4 => return add_around(out, key(0).0, share, [key(1), key(2), key(3)]),
            8 => return add_around(out, key(0).0, share, std::array::from_fn::<_, 7, _>(|i| key(i + 1))),
            _ => {}
        }
    }
    let mut sum = OffsetSum::new(out);
    sum.hold(missing);
    for i in 0..cells.len() {
        let (offsets, weight) = key(i);
        sum.add(offsets, weight);
    }
    sum.finish();
}

/// A mesh's vertices in its parent's space at [values] - rest positions, keyform offsets and blend shapes - and
/// its channel state.
pub(crate) fn mesh_local(mesh: &Mesh, values: &[f32], defaults: &[f32], cells: &mut Vec<(usize, f32)>, out: &mut Vec<f32>) -> ChannelState {
    let mut state = mesh_state(mesh, values, cells);
    out.clear();
    if let Some(geometry) = &mesh.geometry {
        out.extend_from_slice(&geometry.positions);
    }
    if mesh.shapes.is_empty() {
        if let Some(grid) = &mesh.offsets {
            add_keys(out, grid, values, cells);
        }
    } else {
        let mut sum = OffsetSum::new(out);
        match &mesh.offsets {
            Some(grid) => sum.add_grid(grid, values, 1.0, cells),
            None => sum.hold(1.0),
        }
        let base = mesh_state(mesh, defaults, cells);
        let mut shaped = 0.0f32;
        let mut blend_do = 0.0f32;
        let mut has_blend_do = false;
        for binding in &mesh.shapes {
            let (blended, count) = blend(binding, values);
            for (s, w) in blended[..count].iter().flatten() {
                sum.add(&s.deltas, *w);
                shaped += *w;
                let d_do = s.draw_order - base.draw_order;
                if d_do != 0.0 {
                    blend_do += d_do * *w;
                    has_blend_do = true;
                }
                toward(&mut state, &base, s.opacity, None, s.multiply, s.screen, *w);
            }
        }
        sum.replace_default(mesh.offsets.as_ref(), defaults, shaped, cells);
        sum.finish();
        if has_blend_do {
            state.draw_order = (state.draw_order + 0.001).floor() + (blend_do + 0.001).floor();
        }
        state.opacity = state.opacity.clamp(0.0, 1.0);
    }
    state
}

fn deformer_state(d: &Deformer, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
    let mut state = ChannelState { draw_order: 0.0, opacity: d.opacity, multiply: d.multiply, screen: d.screen, flip_x: false, flip_y: false };
    if let DeformerKind::Rotation { flip_x, flip_y, .. } = d.kind {
        state.flip_x = flip_x;
        state.flip_y = flip_y;
    }
    apply_channels(&d.channels, values, &mut state, cells);
    state
}

/// Each isolated group's composite state into [pose]: the group's channels and part blend shapes over its composite's statics.
fn composite_states(
    g: &RenderGroup,
    parts: &[Part],
    values: &[f32],
    defaults: &[f32],
    cells: &mut Vec<(usize, f32)>,
    pose: &mut Pose,
) {
    if let (Some(p), Some(c)) = (g.part, &g.composite) {
        if p < pose.part_opacity.len() {
            let mut state = ChannelState {
                draw_order: 0.0, opacity: c.opacity, multiply: c.multiply, screen: c.screen, flip_x: false, flip_y: false,
            };
            apply_channels(&g.channels, values, &mut state, cells);
            if let Some(part) = parts.get(p) {
                if !part.shapes.is_empty() {
                    let mut base = ChannelState {
                        draw_order: 0.0, opacity: c.opacity, multiply: c.multiply, screen: c.screen, flip_x: false, flip_y: false,
                    };
                    apply_channels(&g.channels, defaults, &mut base, cells);
                    for binding in &part.shapes {
                        let (blended, count) = blend(binding, values);
                        for (s, w) in blended[..count].iter().flatten() {
                            toward(&mut state, &base, s.opacity, None, s.multiply, s.screen, *w);
                        }
                    }
                }
            }
            pose.part_opacity[p] = state.opacity.clamp(0.0, 1.0);
            pose.part_multiply[p] = clamp_rgb(state.multiply);
            pose.part_screen[p] = clamp_rgb(state.screen);
        }
    }
    for child in &g.children {
        if let RenderNode::Group(child) = child {
            composite_states(child, parts, values, defaults, cells, pose);
        }
    }
}

/// Evaluates a native [Bone]'s world transform given its parent transform.
pub(crate) fn bone_frame(bone: &Bone, parent: Option<&Transform>, values: &[f32], defaults: &[f32], cells: &mut Vec<(usize, f32)>) -> Transform {
    let mut p = if bone.pivot.is_some() {
        pivot_at(bone.pivot.as_ref(), values, cells)
    } else {
        Pivot { x: bone.rest_x, y: bone.rest_y, angle: 0.0, scale: 1.0 }
    };
    if !bone.shapes.is_empty() {
        let b = if bone.pivot.as_ref().is_some_and(|g| grid_in_range(g, defaults)) {
            pivot_at(bone.pivot.as_ref(), defaults, cells)
        } else {
            Pivot { x: bone.rest_x, y: bone.rest_y, angle: 0.0, scale: 1.0 }
        };
        for binding in &bone.shapes {
            let (blended, count) = blend(binding, values);
            for (s, w) in blended[..count].iter().flatten() {
                p.x += (s.pivot.x - b.x) * *w;
                p.y += (s.pivot.y - b.y) * *w;
                p.angle += (s.pivot.angle - b.angle) * *w;
                p.scale += (s.pivot.scale - b.scale) * *w;
            }
        }
    }
    rotation_frame(parent, p, bone.rest_angle, bone.flip_x, bone.flip_y)
}

#[inline]
fn eval_scalar_grid(grid: &Grid<f32>, values: &[f32], cells: &mut Vec<(usize, f32)>, fallback: f32) -> f32 {
    if !grid_in_range(grid, values) {
        return fallback;
    }
    weights(grid, values, cells);
    if cells.is_empty() {
        return fallback;
    }
    let mut sum = 0.0f32;
    for &(cell, w) in cells.iter() {
        sum += grid.cells[cell].1 * w;
    }
    sum
}

/// Applies per-mesh independent [DeformInfluence] bindings in canvas space (Y down):
/// 1. Bone skinning (`SKIN_DQS` or `SKIN_LBS`);
/// 2. Residual affine weighted sum (`WEIGHTED_SUM`): `P' = P_self + sum_k w_k * phi_k * (F_k - P_self)`.
#[allow(clippy::too_many_arguments)]
fn apply_influences(
    base: &[f32],
    world: &mut [f32],
    influences: &[DeformInfluence],
    transforms: &[Transform],
    deformer_active: &[bool],
    bone_skins: &[Option<BoneSkinTransform>],
    values: &[f32],
    defaults: &[f32],
    cells: &mut Vec<(usize, f32)>,
    scratch: &mut InfluenceScratch,
) {
    let vertex_count = world.len() / 2;
    if vertex_count == 0 {
        return;
    }
    let mut has_lbs = false;
    let mut has_dqs = false;
    scratch.phis.clear();
    scratch.phis.reserve(influences.len());
    for inf in influences {
        let mut phi = inf.intensity;
        for track in &inf.intensity_channels {
            phi *= eval_scalar_grid(track, values, cells, 1.0);
        }
        for m_mod in &inf.intensity_modulators {
            let base_val = m_mod.track.as_ref().map_or(m_mod.base, |g| eval_scalar_grid(g, values, cells, m_mod.base));
            let ref_val = m_mod.track.as_ref().map_or(m_mod.base, |g| eval_scalar_grid(g, defaults, cells, m_mod.base));
            let mut eff = base_val;
            for binding in &m_mod.shapes {
                let (blended, count) = blend(binding, values);
                for (s, w) in blended[..count].iter().flatten() {
                    eff += (*s - ref_val) * *w;
                }
            }
            phi *= eff.clamp(0.0, 1.0);
        }
        let source_active = match inf.source {
            InfluenceSource::Bone(bi) => bone_skins.get(bi).and_then(|s| *s).is_some(),
            InfluenceSource::DeformerChain(Some(d_idx)) => {
                transforms.get(d_idx).is_some()
                    && deformer_active.get(d_idx).copied().unwrap_or(true)
            }
            InfluenceSource::DeformerChain(None) => true,
        };
        if !source_active {
            phi = 0.0;
        }
        scratch.phis.push(phi);
        if phi != 0.0 {
            match inf.blend_mode {
                InfluenceBlendMode::SkinLbs => has_lbs = true,
                InfluenceBlendMode::SkinDqs => has_dqs = true,
                InfluenceBlendMode::WeightedSum => {}
            }
        }
    }

    // 1. Bone skinning pass (DQS or LBS).
    if has_dqs {
        scratch.dqs.clear();
        scratch.dqs.resize(vertex_count, DqsAccum::default());
        for (inf, &phi) in influences.iter().zip(&scratch.phis) {
            if phi == 0.0 || !matches!(inf.blend_mode, InfluenceBlendMode::SkinDqs | InfluenceBlendMode::SkinLbs) {
                continue;
            }
            let InfluenceSource::Bone(bi) = inf.source else { continue };
            let Some(skin) = bone_skins.get(bi).and_then(|s| s.as_ref()) else { continue };
            let is_sparse = !inf.vertex_indices.is_empty();
            let count = if is_sparse { inf.vertex_indices.len() } else { vertex_count }.min(inf.weights.len());
            for i in 0..count {
                let alpha = inf.weights[i] * phi;
                if alpha == 0.0 {
                    continue;
                }
                let v = if is_sparse { inf.vertex_indices[i] as usize } else { i };
                if v >= vertex_count {
                    continue;
                }
                let (mut rw, mut rz, mut dx, mut dy) = (skin.rw, skin.rz, skin.dx, skin.dy);
                let acc = &mut scratch.dqs[v];
                if !acc.has_ref {
                    acc.ref_rw = rw;
                    acc.ref_rz = rz;
                    acc.has_ref = true;
                } else if rw * acc.ref_rw + rz * acc.ref_rz < 0.0 {
                    rw = -rw;
                    rz = -rz;
                    dx = -dx;
                    dy = -dy;
                }
                acc.rw += alpha * rw;
                acc.rz += alpha * rz;
                acc.dx += alpha * dx;
                acc.dy += alpha * dy;
                acc.scale += alpha * skin.scale;
                acc.total_w += alpha;
            }
        }
        for (v, acc) in scratch.dqs.iter().enumerate() {
            let w_sum = acc.total_w;
            if w_sum == 0.0 {
                continue;
            }
            let (mut rw, mut rz, mut dx, mut dy, mut scale) = (acc.rw, acc.rz, acc.dx, acc.dy, acc.scale);
            let rem = 1.0 - w_sum;
            if rem > 1e-6 {
                let sign = if acc.ref_rw < 0.0 { -1.0 } else { 1.0 };
                rw += rem * sign;
                scale += rem;
            } else if w_sum > 1.0 {
                scale /= w_sum;
            }
            let norm = (rw * rw + rz * rz).sqrt();
            if norm < 1e-8 {
                continue;
            }
            let inv = 1.0 / norm;
            rw *= inv;
            rz *= inv;
            dx *= inv;
            dy *= inv;
            let cos_a = rw * rw - rz * rz;
            let sin_a = 2.0 * rw * rz;
            let tx = 2.0 * (dx * rw - dy * rz);
            let ty = 2.0 * (dy * rw + dx * rz);
            let vx = v * 2;
            let (px, py) = (world[vx], world[vx + 1]);
            world[vx] = scale * (cos_a * px - sin_a * py) + tx;
            world[vx + 1] = scale * (sin_a * px + cos_a * py) + ty;
        }
    } else if has_lbs {
        scratch.lbs_w.clear();
        scratch.lbs_w.resize(vertex_count, 0.0);
        scratch.lbs_accum.clear();
        scratch.lbs_accum.resize(world.len(), 0.0);
        for (inf, &phi) in influences.iter().zip(&scratch.phis) {
            if phi == 0.0 || inf.blend_mode != InfluenceBlendMode::SkinLbs {
                continue;
            }
            let InfluenceSource::Bone(bi) = inf.source else { continue };
            let Some(skin) = bone_skins.get(bi).and_then(|s| s.as_ref()) else { continue };
            let is_sparse = !inf.vertex_indices.is_empty();
            let count = if is_sparse { inf.vertex_indices.len() } else { vertex_count }.min(inf.weights.len());
            for i in 0..count {
                let alpha = inf.weights[i] * phi;
                if alpha == 0.0 {
                    continue;
                }
                let v = if is_sparse { inf.vertex_indices[i] as usize } else { i };
                if v >= vertex_count {
                    continue;
                }
                let vx = v * 2;
                let p = skin.apply_affine(world[vx], world[vx + 1]);
                scratch.lbs_accum[vx] += alpha * p[0];
                scratch.lbs_accum[vx + 1] += alpha * p[1];
                scratch.lbs_w[v] += alpha;
            }
        }
        for v in 0..vertex_count {
            let w = scratch.lbs_w[v];
            if w == 0.0 {
                continue;
            }
            let rem = 1.0 - w;
            let vx = v * 2;
            world[vx] = rem * world[vx] + scratch.lbs_accum[vx];
            world[vx + 1] = rem * world[vx + 1] + scratch.lbs_accum[vx + 1];
        }
    }

    // 2. WEIGHTED_SUM pass: P' = P_self + sum_k w_k * phi_k * (F_k - P_self).
    let mut has_delta = false;
    for (inf, &phi) in influences.iter().zip(&scratch.phis) {
        if phi == 0.0 || inf.blend_mode != InfluenceBlendMode::WeightedSum {
            continue;
        }
        let is_sparse = !inf.vertex_indices.is_empty();
        let count = if is_sparse { inf.vertex_indices.len() } else { vertex_count }.min(inf.weights.len());
        if count == 0 {
            continue;
        }

        // Where the vertices are before the source's deformer moves them: at rest, by entry of the influence or by vertex
        // of the mesh, unless the source has keys or shapes of its own.
        let own_rest = inf.source_rest_positions.as_deref().unwrap_or(&[]);
        let mut by_entry = own_rest.len() >= count * 2;
        let keyed = inf.local_offsets.is_some() || !inf.local_shapes.is_empty();
        let placed = matches!(inf.source, InfluenceSource::DeformerChain(_)) && (keyed || !by_entry && (!own_rest.is_empty() || base.len() < world.len()));
        if placed {
            scratch.local.clear();
            scratch.local.extend_from_slice(&own_rest[..own_rest.len().min(count * 2) & !1]);
            for i in scratch.local.len() / 2..count {
                let v = if is_sparse { inf.vertex_indices[i] as usize } else { i };
                let at = |points: &[f32]| points.get(v * 2..v * 2 + 2).map(|p| [p[0], p[1]]);
                scratch.local.extend(at(base).or_else(|| at(world)).unwrap_or([0.0; 2]));
            }
            by_entry = true;
            let mut sum = OffsetSum::new(&mut scratch.local);
            match &inf.local_offsets {
                Some(grid) if grid_in_range(grid, values) => sum.add_grid(grid, values, 1.0, cells),
                _ => sum.hold(1.0),
            }
            let mut shaped = 0.0f32;
            for binding in &inf.local_shapes {
                let (blended, bcount) = blend(binding, values);
                for (s, w) in blended[..bcount].iter().flatten() {
                    sum.add(&s.deltas, *w);
                    shaped += *w;
                }
            }
            sum.replace_default(inf.local_offsets.as_ref(), defaults, shaped, cells);
            sum.finish();
        }

        if !has_delta {
            scratch.delta_accum.clear();
            scratch.delta_accum.resize(world.len(), 0.0);
            has_delta = true;
        }
        let acc = &mut scratch.delta_accum;
        let from = if placed { &scratch.local } else if by_entry { own_rest } else { base };
        for i in 0..count {
            let alpha = inf.weights[i] * phi;
            if alpha == 0.0 {
                continue;
            }
            let v = if is_sparse { inf.vertex_indices[i] as usize } else { i };
            if v >= vertex_count {
                continue;
            }
            let vx = v * 2;
            let (self_x, self_y) = (world[vx], world[vx + 1]);
            let [fx, fy] = match inf.source {
                InfluenceSource::Bone(bi) => {
                    let Some(skin) = bone_skins.get(bi).and_then(|s| s.as_ref()) else { continue };
                    skin.apply_affine(self_x, self_y)
                }
                InfluenceSource::DeformerChain(def_opt) => {
                    let k = if by_entry { i * 2 } else { vx };
                    let (lx, ly) = (from[k], from[k + 1]);
                    if let Some(d_idx) = def_opt {
                        if let Some(t) = transforms.get(d_idx) {
                            t.apply(lx, ly)
                        } else {
                            continue;
                        }
                    } else {
                        [lx, ly]
                    }
                }
            };
            acc[vx] += alpha * (fx - self_x);
            acc[vx + 1] += alpha * (fy - self_y);
        }
    }
    if has_delta {
        for (w, d) in world.iter_mut().zip(&scratch.delta_accum) {
            *w += *d;
        }
    }
}

fn part_state(part: &Part, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
    let mut state = ChannelState {
        draw_order: part.draw_order as f32, opacity: 1.0, multiply: WHITE, screen: BLACK, flip_x: false, flip_y: false,
    };
    apply_channels(&part.channels, values, &mut state, cells);
    state
}

fn mesh_state(mesh: &Mesh, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
    let mut state = ChannelState {
        draw_order: mesh.draw_order, opacity: mesh.opacity, multiply: mesh.multiply, screen: mesh.screen, flip_x: false, flip_y: false,
    };
    apply_channels(&mesh.channels, values, &mut state, cells);
    state
}

/// A lattice's control points at [values] written into [points] without reallocating; without keyforms, all at the origin.
fn lattice_points_into(grid: Option<&Grid<Vec<f32>>>, len: usize, values: &[f32], cells: &mut Vec<(usize, f32)>, points: &mut Vec<f32>) {
    points.clear();
    points.resize(len, 0.0);
    if let Some(grid) = grid {
        weights(grid, values, cells);
        for &(cell, w) in cells.iter() {
            for (o, v) in points.iter_mut().zip(&grid.cells[cell].1) {
                *o += v * w;
            }
        }
    }
}

/// A rotation's pivot at [values]; without keyforms, the identity at the origin.
fn pivot_at(grid: Option<&Grid<Pivot>>, values: &[f32], cells: &mut Vec<(usize, f32)>) -> Pivot {
    let Some(grid) = grid else { return Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 } };
    weights(grid, values, cells);
    let mut p = Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 0.0 };
    for &(cell, w) in cells.iter() {
        let c = grid.cells[cell].1;
        p.x += c.x * w;
        p.y += c.y * w;
        p.angle += c.angle * w;
        p.scale += c.scale * w;
    }
    p
}

/// The frame a rotation deformer gives its children, from its pivot in its parent's space.
fn rotation_frame(parent: Option<&Transform>, mut p: Pivot, base_angle: f32, flip_x: bool, flip_y: bool) -> Transform {
    // The base angle turns the frame on top of the keyed angle.
    p.angle += base_angle;
    match parent {
        None => Transform::Rotation { origin: [p.x, p.y], angle: p.angle, scale: p.scale, flip_x, flip_y },
        Some(Transform::Rotation { angle, scale, flip_y: parent_flip_y, .. }) => {
            // The parent's flips place the pivot but do not mirror this frame: a vertical flip turns it
            // half way round, a horizontal one leaves it.
            let origin = parent.unwrap().apply(p.x, p.y);
            // A negative parent scale turns the measured direction half way round as well, which keeps
            // the child upright overall.
            let half = if *parent_flip_y { 180.0 } else { 0.0 } + if *scale < 0.0 { 180.0 } else { 0.0 };
            Transform::Rotation { origin, angle: angle + p.angle + half, scale: scale * p.scale, flip_x, flip_y }
        }
        Some(warp @ Transform::Warp { scale, .. }) => {
            // The frame stays rigid: it turns with the lattice's direction along v, with degenerate-warp
            // fallback probing ±disp * probe_scale (up to 10 iterations) matching `IrDeformEval`.
            let origin = warp.apply(p.x, p.y);
            let disp = -0.1f32;
            let mut dx = 0.0f32;
            let mut dy = 0.0f32;
            let mut found = false;
            let ulp = |v: f32| -> f32 {
                let a = v.abs();
                if !a.is_finite() {
                    return 0.0;
                }
                let next = f32::from_bits(a.to_bits() + 1);
                next - a
            };
            let eps_x = 4.0 * ulp(origin[0]);
            let eps_y = 4.0 * ulp(origin[1]);
            let mut probe_scale = 1.0f32;
            for _ in 0..10 {
                let probe = warp.apply(p.x, p.y + disp * probe_scale);
                dx = probe[0] - origin[0];
                dy = probe[1] - origin[1];
                if dx.abs() > eps_x || dy.abs() > eps_y {
                    found = true;
                    break;
                }
                let probe_neg = warp.apply(p.x, p.y - disp * probe_scale);
                dx = origin[0] - probe_neg[0];
                dy = origin[1] - probe_neg[1];
                if dx.abs() > eps_x || dy.abs() > eps_y {
                    found = true;
                    break;
                }
                probe_scale *= 0.1;
            }
            let mut inherited = if !found {
                0.0
            } else {
                (disp as f64).atan2(0.0) as f32 - (dy as f64).atan2(dx as f64) as f32
            };
            while inherited > std::f32::consts::PI {
                inherited -= std::f32::consts::TAU;
            }
            while inherited < -std::f32::consts::PI {
                inherited += std::f32::consts::TAU;
            }
            Transform::Rotation { origin, angle: p.angle - inherited.to_degrees(), scale: p.scale * scale, flip_x, flip_y }
        }
    }
}

#[cfg(test)]
mod skin_dqs_tests {
    use super::*;

    const POSITIONS: [f32; 6] = [50.0, -10.0, 100.0, 0.0, 30.0, 20.0];

    fn rotation(angle: f32, scale: f32) -> Transform {
        Transform::Rotation { origin: [50.0, 0.0], angle, scale, flip_x: false, flip_y: false }
    }

    fn skin_dqs(weights: &[f32], posed: &Transform) -> Vec<f32> {
        let bind = rotation(0.0, 1.0);
        let inv_bind = InverseBind::from_bind_transform(&bind);
        let skins: Vec<Option<BoneSkinTransform>> = weights.iter().map(|_| Some(BoneSkinTransform::from_inv_bind(&inv_bind, posed))).collect();
        let influences: Vec<DeformInfluence> = weights
            .iter()
            .enumerate()
            .map(|(i, &w)| DeformInfluence {
                source: InfluenceSource::Bone(i),
                blend_mode: InfluenceBlendMode::SkinDqs,
                intensity: 1.0,
                weights: vec![w; POSITIONS.len() / 2],
                vertex_indices: Vec::new(),
                intensity_channels: Vec::new(),
                intensity_modulators: Vec::new(),
                source_rest_positions: None,
                local_offsets: None,
                local_shapes: Vec::new(),
            })
            .collect();
        let base = POSITIONS.to_vec();
        let mut world = POSITIONS.to_vec();
        let mut cells = Vec::new();
        let mut infl_scratch = InfluenceScratch::default();
        apply_influences(&base, &mut world, &influences, &[], &[], &skins, &[], &[], &mut cells, &mut infl_scratch);
        world
    }

    #[test]
    fn overweight_dqs_keeps_rest_pose() {
        for weights in [[0.8f32, 0.8], [1.0, 0.6]] {
            let out = skin_dqs(&weights, &rotation(0.0, 1.0));
            for (a, e) in out.iter().zip(POSITIONS.iter()) {
                assert!((a - e).abs() < 1e-5, "{weights:?}: got {out:?}, expected {POSITIONS:?}");
            }
        }
    }

    #[test]
    fn overweight_dqs_matches_unit_weight_when_posed() {
        for posed in [rotation(90.0, 1.0), rotation(30.0, 2.0), rotation(-45.0, 0.5)] {
            let expected = skin_dqs(&[1.0], &posed);
            for weights in [[0.8f32, 0.8], [1.0, 0.6]] {
                let out = skin_dqs(&weights, &posed);
                for (a, e) in out.iter().zip(expected.iter()) {
                    assert!((a - e).abs() < 1e-4, "{weights:?} {posed:?}: got {out:?}, expected {expected:?}");
                }
            }
        }
        // 90 degrees around (50, 0): (100, 0) -> (50, 50) in canvas space (Y down).
        let bent = skin_dqs(&[0.8, 0.8], &rotation(90.0, 1.0));
        assert!((bent[2] - 50.0).abs() < 1e-3 && (bent[3] - 50.0).abs() < 1e-3, "{bent:?}");
    }

    fn minimal_rig(parameters: Vec<Parameter>, deformers: Vec<Deformer>, bones: Vec<Bone>, meshes: Vec<Mesh>) -> Rig {
        let transform_order = Rig::compute_transform_order(&deformers, &bones).unwrap();
        let children = (0..meshes.len()).map(RenderNode::Mesh).collect();
        Rig {
            canvas: Canvas { width: 200.0, height: 200.0, origin_x: 0.0, origin_y: 0.0, pixels_per_unit: None },
            parameters,
            deformers,
            bones,
            parts: vec![],
            meshes,
            surface_slices: vec![],
            glues: vec![],
            render: RenderGroup { part: None, draw_order: 500, channels: vec![], composite: None, children },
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
            hit_areas: vec![],
            user_data: vec![],
            poses: vec![],
            pose_fade_in: 0.0,
            transform_order,
        }
    }

    #[test]
    fn disabled_bones_are_skipped_in_dqs_lbs_and_weighted_sum() {
        let p = Parameter { id: "Angle".into(), name: "Angle".into(), min: -90.0, max: 90.0, default: 0.0, blend: false, repeat: false };
        let pivot_grid = Grid::new(
            vec![Axis { parameter: 0, keys: vec![0.0, 90.0] }],
            vec![
                (vec![0], Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                (vec![1], Pivot { x: 0.0, y: 0.0, angle: 90.0, scale: 1.0 }),
            ],
        )
        .unwrap();
        let enabled_bone = Bone {
            id: "B_on".into(), name: "B_on".into(), parent: None, part: None, visible: true, enabled: true,
            flip_x: false, flip_y: false, rest_x: 0.0, rest_y: 0.0, rest_angle: 0.0, length: 50.0,
            pivot: Some(pivot_grid.clone()), shapes: vec![],
        };
        let disabled_bone = Bone {
            id: "B_off".into(), name: "B_off".into(), parent: None, part: None, visible: true, enabled: false,
            flip_x: false, flip_y: false, rest_x: 0.0, rest_y: 0.0, rest_angle: 0.0, length: 50.0,
            pivot: Some(pivot_grid), shapes: vec![],
        };

        for mode in [InfluenceBlendMode::SkinDqs, InfluenceBlendMode::SkinLbs, InfluenceBlendMode::WeightedSum] {
            let mesh_only_disabled = Mesh {
                id: "m".into(), name: "m".into(), parent: None, blend: 0, alpha_blend: 0,
                masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
                geometry: Some(Geometry { positions: vec![100.0, 0.0], uvs: vec![0.0, 0.0], indices: vec![] }),
                offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
                shapes: vec![],
                influences: vec![DeformInfluence {
                    source: InfluenceSource::Bone(1),
                    blend_mode: mode,
                    intensity: 1.0,
                    weights: vec![1.0],
                    vertex_indices: vec![],
                    intensity_channels: vec![],
                    intensity_modulators: vec![],
                    source_rest_positions: None,
                    local_offsets: None,
                    local_shapes: vec![],
                }],
                slice_of: None, slice_shapes: vec![],
            };
            let rig = minimal_rig(vec![p.clone()], vec![], vec![enabled_bone.clone(), disabled_bone.clone()], vec![mesh_only_disabled]);
            let mut ev = Evaluator::new();
            let pose = ev.evaluate(&rig, &[90.0]);
            assert!(
                (pose.vertices[0][0] - 100.0).abs() < 1e-4 && pose.vertices[0][1].abs() < 1e-4,
                "disabled bone should leave vertex unchanged for {mode:?}, got {:?}",
                pose.vertices[0]
            );
        }

        // Mixed enabled (w=0.8) + disabled (w=0.8) in DQS: skipping the disabled bone gives w_sum=0.8
        // (0.8 * rot90 + 0.2 * identity), NOT normalized 0.5/0.5 as if the disabled bone contributed identity.
        let mk_mixed = |include_disabled: bool| {
            let mut infs = vec![DeformInfluence {
                source: InfluenceSource::Bone(0),
                blend_mode: InfluenceBlendMode::SkinDqs,
                intensity: 1.0,
                weights: vec![0.8],
                vertex_indices: vec![],
                intensity_channels: vec![],
                intensity_modulators: vec![],
                source_rest_positions: None,
                local_offsets: None,
                local_shapes: vec![],
            }];
            if include_disabled {
                infs.push(DeformInfluence {
                    source: InfluenceSource::Bone(1),
                    blend_mode: InfluenceBlendMode::SkinDqs,
                    intensity: 1.0,
                    weights: vec![0.8],
                    vertex_indices: vec![],
                    intensity_channels: vec![],
                    intensity_modulators: vec![],
                    source_rest_positions: None,
                    local_offsets: None,
                    local_shapes: vec![],
                });
            }
            let mesh = Mesh {
                id: "m".into(), name: "m".into(), parent: None, blend: 0, alpha_blend: 0,
                masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
                geometry: Some(Geometry { positions: vec![100.0, 0.0], uvs: vec![0.0, 0.0], indices: vec![] }),
                offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
                shapes: vec![], influences: infs, slice_of: None, slice_shapes: vec![],
            };
            minimal_rig(vec![p.clone()], vec![], vec![enabled_bone.clone(), disabled_bone.clone()], vec![mesh])
        };
        let mut ev_with = Evaluator::new();
        let mut ev_without = Evaluator::new();
        let v_with = ev_with.evaluate(&mk_mixed(true), &[90.0]).vertices[0].clone();
        let v_without = ev_without.evaluate(&mk_mixed(false), &[90.0]).vertices[0].clone();
        assert!((v_with[0] - v_without[0]).abs() < 1e-4 && (v_with[1] - v_without[1]).abs() < 1e-4, "with={v_with:?} without={v_without:?}");
    }

    #[test]
    fn out_of_range_deformer_chain_influence_is_skipped() {
        let p = Parameter { id: "Gate".into(), name: "Gate".into(), min: 0.0, max: 1.0, default: 0.0, blend: false, repeat: false };
        // Rotation deformer whose authored key range is [0.5, 1.0] (out of range at Gate = 0.0).
        let gated_rot = Deformer {
            id: "R".into(), parent: None, part: None, visible: true, enabled: true,
            opacity: 1.0, multiply: WHITE, screen: BLACK, channels: vec![],
            kind: DeformerKind::Rotation {
                base_angle: 0.0,
                pivot: Some(
                    Grid::new(
                        vec![Axis { parameter: 0, keys: vec![0.5, 1.0] }],
                        vec![
                            (vec![0], Pivot { x: 40.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                            (vec![1], Pivot { x: 80.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                        ],
                    )
                    .unwrap(),
                ),
                flip_x: false,
                flip_y: false,
                shapes: vec![],
            },
        };
        let mesh = Mesh {
            id: "M".into(), name: "M".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![10.0, 5.0], uvs: vec![0.0, 0.0], indices: vec![] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![],
            influences: vec![DeformInfluence {
                source: InfluenceSource::DeformerChain(Some(0)),
                blend_mode: InfluenceBlendMode::WeightedSum,
                intensity: 1.0,
                weights: vec![1.0],
                vertex_indices: vec![],
                intensity_channels: vec![],
                intensity_modulators: vec![],
                source_rest_positions: Some(vec![10.0, 5.0]),
                local_offsets: None,
                local_shapes: vec![],
            }],
            slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p], vec![gated_rot], vec![], vec![mesh]);
        let mut ev = Evaluator::new();

        // Out of range (Gate = 0.0): DeformerChain influence must be skipped -> vertex stays at (10, 5).
        let out_of_range = ev.evaluate(&rig, &[0.0]).vertices[0].clone();
        assert!((out_of_range[0] - 10.0).abs() < 1e-4 && (out_of_range[1] - 5.0).abs() < 1e-4, "out_of_range={out_of_range:?}");

        // Move in range (Gate = 0.5): DeformerChain applies (+40, 0) -> vertex becomes (50, 5).
        let in_range = ev.evaluate(&rig, &[0.5]).vertices[0].clone();
        assert!((in_range[0] - 50.0).abs() < 1e-4 && (in_range[1] - 5.0).abs() < 1e-4, "in_range={in_range:?}");

        // Move back out of range incrementally (Gate = 0.0): influence skipped again -> (10, 5).
        let back_out = ev.evaluate(&rig, &[0.0]).vertices[0].clone();
        assert!((back_out[0] - 10.0).abs() < 1e-4 && (back_out[1] - 5.0).abs() < 1e-4, "back_out={back_out:?}");
    }

    #[test]
    fn span_left_to_right_snaps_tight_and_duplicate_keys() {
        // Sub-KEY_SNAP adjacent pair: value 0.0 sits within KEY_SNAP of index 1 (-1e-6), so leftmost key 1 wins.
        let tight = [-60.0, -1e-6, 0.0, 60.0];
        let s1 = span(&tight, 0.0);
        assert_eq!((s1.lo, s1.hi, s1.t), (1, 1, 0.0));

        // Duplicate endpoint key: value 60.0 must snap to leftmost 60.0 (index 2), not index 3.
        let dup_end = [-60.0, 0.0, 60.0, 60.0];
        let s2 = span(&dup_end, 60.0);
        assert_eq!((s2.lo, s2.hi, s2.t), (2, 2, 0.0));
        // Out of range above still clamps to the last key.
        let s2_over = span(&dup_end, 61.0);
        assert_eq!((s2_over.lo, s2_over.hi, s2_over.t), (3, 3, 0.0));

        // Long (>8) key array exercises the binary-search path with identical left-to-right tie-breaking.
        let long = [-10.0, -5.0, -2.0, -1.0, -1e-6, 0.0, 1.0, 2.0, 5.0, 10.0, 10.0];
        let s3 = span(&long, 0.0);
        assert_eq!((s3.lo, s3.hi, s3.t), (4, 4, 0.0));
        let s4 = span(&long, 10.0);
        assert_eq!((s4.lo, s4.hi, s4.t), (9, 9, 0.0));
    }

    #[test]
    fn out_of_range_part_keyforms_hide_subtree_and_restore_incrementally() {
        let p_gate = Parameter { id: "Gate".into(), name: "Gate".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: false };
        let tri = Geometry {
            positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0],
            uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0],
            indices: vec![0, 1, 2],
        };
        let mesh_a = Mesh {
            id: "DirectMesh".into(), name: "DirectMesh".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(tri.clone()), offsets: None, channels: vec![],
            draw_order: 400.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let mesh_b = Mesh { id: "NestedMesh".into(), name: "NestedMesh".into(), ..mesh_a.clone() };
        let part_channels = vec![(
            Channel::DrawOrder,
            Grid::new(vec![Axis { parameter: 0, keys: vec![1.0] }], vec![(vec![0], ChannelValue::Scalar(500.0))]).unwrap(),
        )];
        let comp = Composite {
            blend: 0, alpha_blend: 0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
        };
        let parent_part = Part {
            id: "GatedPart".into(), name: "GatedPart".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500, channels: part_channels, shapes: vec![],
            composite: comp.clone(),
            children: vec![Child::Mesh(0), Child::Part(1)],
        };
        let child_part = Part {
            id: "ChildPart".into(), name: "ChildPart".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500, channels: vec![], shapes: vec![],
            composite: comp,
            children: vec![Child::Mesh(1)],
        };
        let mut rig = minimal_rig(vec![p_gate], vec![], vec![], vec![mesh_a, mesh_b]);
        rig.parts = vec![parent_part, child_part];

        let mut ev = Evaluator::new();
        // Gate = 0.0 -> GatedPart's [1.0] keyform is out of range: both direct and nested meshes hidden.
        let pose0 = ev.evaluate(&rig, &[0.0]);
        assert_eq!(pose0.opacity[0], 0.0);
        assert_eq!(pose0.opacity[1], 0.0);
        assert!(render_order(&rig, pose0).is_empty());

        // Incrementally move Gate = 1.0 -> both meshes become active and enter render_order.
        let pose1 = ev.evaluate(&rig, &[1.0]);
        assert_eq!(pose1.opacity[0], 1.0);
        assert_eq!(pose1.opacity[1], 1.0);
        assert_eq!(render_order(&rig, pose1), vec![0, 1]);

        // Incrementally return to Gate = 0.0 -> hidden again.
        let pose2 = ev.evaluate(&rig, &[0.0]);
        assert_eq!(pose2.opacity[0], 0.0);
        assert_eq!(pose2.opacity[1], 0.0);
        assert!(render_order(&rig, pose2).is_empty());
    }

    #[test]
    fn over_unity_mesh_opacity_multiplies_parent_opacity_before_final_clamp() {
        let p = Parameter { id: "Fade".into(), name: "Fade".into(), min: 0.0, max: 1.0, default: 0.5, repeat: false, blend: false };
        let parent = Deformer {
            id: "D0".into(), parent: None, part: None, visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![(
                Channel::Opacity,
                Grid::new(vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }], vec![
                    (vec![0], ChannelValue::Scalar(0.0)),
                    (vec![1], ChannelValue::Scalar(1.0)),
                ]).unwrap(),
            )],
            opacity: 1.0, multiply: WHITE, screen: BLACK,
        };
        let mesh = Mesh {
            id: "M0".into(), name: "M0".into(), parent: Some(0), blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.5, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p], vec![parent], vec![], vec![mesh]);
        let mut ev = Evaluator::new();
        // At Fade=0.5, raw 1.5 * 0.5 = 0.75 (not 1.0.clamp * 0.5 = 0.5).
        assert!((ev.evaluate(&rig, &[0.5]).opacity[0] - 0.75).abs() < 1e-6);
        // At Fade=1.0, raw 1.5 * 1.0 clamps to 1.0 at final output.
        assert!((ev.evaluate(&rig, &[1.0]).opacity[0] - 1.0).abs() < 1e-6);

        // Over-unity plain deformer opacity multiplies child deformers/meshes before final clamp (1.5 * 0.5 = 0.75).
        let d_over = Deformer {
            id: "Over".into(), parent: None, part: None, visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![], opacity: 1.5, multiply: WHITE, screen: BLACK,
        };
        let d_half = Deformer {
            id: "Half".into(), parent: Some(0), part: None, visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![], opacity: 0.5, multiply: WHITE, screen: BLACK,
        };
        let m_under = Mesh {
            id: "Under".into(), name: "Under".into(), parent: Some(1), blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let rig2 = minimal_rig(vec![], vec![d_over, d_half], vec![], vec![m_under]);
        let mut ev2 = Evaluator::new();
        assert!((ev2.evaluate(&rig2, &[]).opacity[0] - 0.75).abs() < 1e-6);
    }

    #[test]
    fn deformer_owning_part_out_of_range_cascades_to_cross_part_child_mesh() {
        let p_layer = Parameter { id: "Layer".into(), name: "Layer".into(), min: -2.0, max: 1.0, default: 0.0, repeat: false, blend: false };
        let comp = Composite {
            blend: 0, alpha_blend: 0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
        };
        // Part 0 has keyform span [-1.0, 1.0]; Part 1 has full span [-2.0, 1.0].
        let part_gated = Part {
            id: "GatedOwner".into(), name: "GatedOwner".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500,
            channels: vec![(
                Channel::DrawOrder,
                Grid::new(vec![Axis { parameter: 0, keys: vec![-1.0, 1.0] }], vec![
                    (vec![0], ChannelValue::Scalar(400.0)),
                    (vec![1], ChannelValue::Scalar(500.0)),
                ]).unwrap(),
            )],
            shapes: vec![], composite: comp.clone(), children: vec![],
        };
        let part_other = Part {
            id: "MeshPart".into(), name: "MeshPart".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500, channels: vec![], shapes: vec![], composite: comp,
            children: vec![Child::Mesh(0)],
        };
        // Deformer belongs to GatedOwner (part = Some(0)), while Mesh belongs to MeshPart (part 1)
        // and is parented to that deformer.
        let def = Deformer {
            id: "ArmDef".into(), parent: None, part: Some(0), visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![], opacity: 1.0, multiply: WHITE, screen: BLACK,
        };
        let mesh = Mesh {
            id: "CrossPartMesh".into(), name: "CrossPartMesh".into(), parent: Some(0), blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let mut rig = minimal_rig(vec![p_layer], vec![def], vec![], vec![mesh]);
        rig.parts = vec![part_gated, part_other];

        let mut ev = Evaluator::new();
        // Layer = 0.0 (in [-1, 1]): active and rendered.
        let pose_in = ev.evaluate(&rig, &[0.0]);
        assert_eq!(pose_in.opacity[0], 1.0);
        assert_eq!(render_order(&rig, pose_in), vec![0]);

        // Incrementally move Layer = -1.5 (out of GatedOwner's [-1, 1]): deformer deactivates -> mesh hides.
        let pose_out = ev.evaluate(&rig, &[-1.5]);
        assert_eq!(pose_out.opacity[0], 0.0);
        assert!(render_order(&rig, pose_out).is_empty());

        // Incrementally return to Layer = 0.5: mesh becomes visible again.
        let pose_back = ev.evaluate(&rig, &[0.5]);
        assert_eq!(pose_back.opacity[0], 1.0);
        assert_eq!(render_order(&rig, pose_back), vec![0]);
    }

    #[test]
    fn blend_shape_draw_order_floors_base_and_delta_separately() {
        let p_base = Parameter { id: "Base".into(), name: "Base".into(), min: -1.0, max: 0.0, default: 0.0, repeat: false, blend: false };
        let p_bs = Parameter { id: "Morph".into(), name: "Morph".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: true };
        let mesh = Mesh {
            id: "OrderMesh".into(), name: "OrderMesh".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None,
            channels: vec![(
                Channel::DrawOrder,
                Grid::new(vec![Axis { parameter: 0, keys: vec![-0.5, 0.0] }], vec![
                    (vec![0], ChannelValue::Scalar(470.0)),
                    (vec![1], ChannelValue::Scalar(500.0)),
                ]).unwrap(),
            )],
            draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![Binding {
                parameter: 1,
                keys: vec![0.0, 1.0],
                neutral: 0,
                shapes: vec![
                    None,
                    Some(MeshShape { deltas: vec![0.0; 6], draw_order: 460.0, opacity: 1.0, multiply: WHITE, screen: BLACK }),
                ],
                limits: vec![],
            }],
            influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p_base, p_bs], vec![], vec![], vec![mesh]);
        let mut ev = Evaluator::new();
        // Base=-0.105 -> 493.7 (floor=493), Morph=0.505 -> delta=-20.2 (floor=-21) => 493 - 21 = 472 (not floor(473.5)=473).
        assert_eq!(ev.evaluate(&rig, &[-0.105, 0.505]).draw_order[0], 472.0);
        // Morph=0.0 -> base 493.7 alone floors to 493.
        assert_eq!(ev.evaluate(&rig, &[-0.105, 0.0]).draw_order[0], 493.0);
        // Exact integer sum: Base=-0.1 -> 494.0, Morph=0.5 -> delta=-20.0 => 474.
        assert_eq!(ev.evaluate(&rig, &[-0.1, 0.5]).draw_order[0], 474.0);
    }

    #[test]
    fn intensity_modulator_blends_and_clamps_incrementally() {
        let p_morph = Parameter { id: "Morph".into(), name: "Morph".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: true };
        let p_boost = Parameter { id: "Boost".into(), name: "Boost".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: true };
        let modulator = IntensityModulator {
            base: 0.5,
            track: None,
            shapes: vec![
                Binding { parameter: 0, keys: vec![0.0, 1.0], neutral: 0, shapes: vec![None, Some(-0.5)], limits: vec![] },
                Binding { parameter: 1, keys: vec![0.0, 1.0], neutral: 0, shapes: vec![None, Some(1.5)], limits: vec![] },
            ],
        };
        let mesh = Mesh {
            id: "ModMesh".into(), name: "ModMesh".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![],
            influences: vec![DeformInfluence {
                source: InfluenceSource::DeformerChain(None),
                blend_mode: InfluenceBlendMode::WeightedSum,
                intensity: 1.0,
                weights: vec![0.5, 0.5, 0.5],
                vertex_indices: vec![0, 1, 2],
                intensity_channels: vec![],
                intensity_modulators: vec![modulator],
                source_rest_positions: Some(vec![100.0, 0.0, 110.0, 0.0, 100.0, 10.0]),
                local_offsets: None,
                local_shapes: vec![],
            }],
            slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p_morph, p_boost], vec![], vec![], vec![mesh]);
        let mut ev = Evaluator::new();
        // Neutral (0, 0): base=0.5 -> v0.x = 0 + 0.5 * 0.5 * 100 = 25.0.
        assert!((ev.evaluate(&rig, &[0.0, 0.0]).vertices[0][0] - 25.0).abs() < 1e-4);
        // Morph=0.5 -> raw=0.0 -> v0.x = 0.0 (incremental dirty tracking on Morph).
        assert!((ev.evaluate(&rig, &[0.5, 0.0]).vertices[0][0] - 0.0).abs() < 1e-4);
        // Morph=1.0 -> raw=-0.5 clamped to 0.0 -> v0.x = 0.0.
        assert!((ev.evaluate(&rig, &[1.0, 0.0]).vertices[0][0] - 0.0).abs() < 1e-4);
        // Boost=0.5 -> raw=1.0 -> v0.x = 50.0.
        assert!((ev.evaluate(&rig, &[0.0, 0.5]).vertices[0][0] - 50.0).abs() < 1e-4);
        // Boost=1.0 -> raw=1.5 clamped to 1.0 -> v0.x = 50.0.
        assert!((ev.evaluate(&rig, &[0.0, 1.0]).vertices[0][0] - 50.0).abs() < 1e-4);
    }

    #[test]
    fn intensity_modulator_out_of_range_track_falls_back_to_mod_base_and_bone_part_gates_active() {
        let p_track = Parameter { id: "PTrack".into(), name: "Track".into(), min: -1.0, max: 2.0, default: 0.0, blend: false, repeat: false };
        let p_part = Parameter { id: "PPart".into(), name: "Part".into(), min: 0.0, max: 2.0, default: 0.0, blend: false, repeat: false };
        let track_grid = Grid::new(
            vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
            vec![(vec![0], 0.9), (vec![1], 0.9)],
        ).unwrap();
        let modulator = crate::rig::IntensityModulator {
            base: 0.2,
            track: Some(track_grid),
            shapes: vec![],
        };
        let bone = Bone {
            id: "Bone0".into(), name: "Bone0".into(), parent: None, part: Some(0),
            rest_x: 0.0, rest_y: 0.0, rest_angle: 0.0, length: 20.0,
            pivot: Some(Grid::new(
                vec![Axis { parameter: 0, keys: vec![-1.0, 0.0, 2.0] }],
                vec![
                    (vec![0], Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                    (vec![1], Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                    (vec![2], Pivot { x: 0.0, y: 0.0, angle: 90.0, scale: 1.0 }),
                ],
            ).unwrap()),
            shapes: vec![], flip_x: false, flip_y: false, visible: true, enabled: true,
        };
        let mesh = Mesh {
            id: "M0".into(), name: "M0".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![10.0, 0.0, 20.0, 0.0, 10.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![],
            influences: vec![
                DeformInfluence {
                    source: InfluenceSource::Bone(0),
                    blend_mode: InfluenceBlendMode::SkinLbs,
                    intensity: 1.0,
                    weights: vec![1.0, 1.0, 1.0],
                    vertex_indices: vec![],
                    intensity_channels: vec![],
                    intensity_modulators: vec![],
                    source_rest_positions: None,
                    local_offsets: None,
                    local_shapes: vec![],
                },
                DeformInfluence {
                    source: InfluenceSource::DeformerChain(None),
                    blend_mode: InfluenceBlendMode::WeightedSum,
                    intensity: 1.0,
                    weights: vec![1.0],
                    vertex_indices: vec![0],
                    intensity_channels: vec![],
                    intensity_modulators: vec![modulator],
                    source_rest_positions: Some(vec![110.0, 0.0]),
                    local_offsets: None,
                    local_shapes: vec![],
                },
            ],
            slice_of: None, slice_shapes: vec![],
        };
        let part = Part {
            id: "Part0".into(), name: "Part0".into(),
            children: vec![],
            visible: true,
            sketch: false,
            channels: vec![(
                Channel::Opacity,
                Grid::new(
                    vec![Axis { parameter: 1, keys: vec![0.0, 1.0] }],
                    vec![(vec![0], ChannelValue::Scalar(1.0)), (vec![1], ChannelValue::Scalar(1.0))],
                ).unwrap(),
            )],
            draw_order: 500,
            group_mode: 0,
            composite: Composite {
                blend: 0, alpha_blend: 0, opacity: 1.0, multiply: WHITE, screen: BLACK,
                masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
            },
            shapes: vec![],
        };
        let mut rig = minimal_rig(vec![p_track, p_part], vec![], vec![bone], vec![mesh]);
        rig.parts = vec![part];
        let mut ev = Evaluator::new();
        // Track out of range (-0.5) -> fallback must be mod.base=0.2 (not 1.0): x = 10 + 0.2*(110-10) = 30.0.
        let pose_oor = ev.evaluate(&rig, &[-0.5, 0.0]);
        assert!((pose_oor.vertices[0][0] - 30.0).abs() < 1e-4, "expected 30.0, got {}", pose_oor.vertices[0][0]);
        // Part0 out of range (PPart=2.0) -> Bone0 deactivates even when PTrack=2.0 (90 deg), so bone does not rotate vertex 0!
        let pose_part_oor = ev.evaluate(&rig, &[2.0, 2.0]);
        assert!((pose_part_oor.vertices[0][0] - 30.0).abs() < 1e-4, "expected bone inactive at PPart=2.0, got {}", pose_part_oor.vertices[0][0]);
    }
}

#[cfg(test)]
mod collapsed_warp_rotation_tests {
    use super::*;

    #[test]
    fn collapsed_parent_warp_inherits_zero_angle_not_ninety() {
        let collapsed = Transform::Warp {
            columns: 1,
            rows: 1,
            bilinear: true,
            points: vec![120.0, 80.0, 120.0, 80.0, 120.0, 80.0, 120.0, 80.0],
            scale: 1.0,
        };
        let pivot = Pivot { x: 0.5, y: 0.5, angle: 30.0, scale: 1.0 };
        match rotation_frame(Some(&collapsed), pivot, 15.0, false, false) {
            Transform::Rotation { origin, angle, scale, .. } => {
                assert!((origin[0] - 120.0).abs() < 1e-4 && (origin[1] - 80.0).abs() < 1e-4, "origin={origin:?}");
                assert!((angle - 45.0).abs() < 1e-4, "expected 45 deg (0 inherited), got {angle}");
                assert!((scale - 1.0).abs() < 1e-4, "scale={scale}");
            }
            other => panic!("expected Rotation transform, got {other:?}"),
        }
    }

    #[test]
    fn rotated_non_degenerate_parent_warp_still_inherits_angle() {
        // 1x1 warp rotated +90 deg in canvas space: +u -> (0, +100), +v -> (-100, 0).
        let rotated = Transform::Warp {
            columns: 1,
            rows: 1,
            bilinear: true,
            points: vec![100.0, 0.0, 100.0, 100.0, 0.0, 0.0, 0.0, 100.0],
            scale: 1.0,
        };
        let pivot = Pivot { x: 0.5, y: 0.5, angle: 0.0, scale: 1.0 };
        match rotation_frame(Some(&rotated), pivot, 0.0, false, false) {
            Transform::Rotation { angle, .. } => {
                assert!((angle - 90.0).abs() < 1e-3, "expected 90 deg inherited angle, got {angle}");
            }
            other => panic!("expected Rotation transform, got {other:?}"),
        }
    }
}
