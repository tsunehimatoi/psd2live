//! Evaluates a rig at parameter values: keyform grids, blend shapes, the deformer chain and glue,
//! producing every mesh's vertices in canvas pixels (y down) with its opacity, colors and draw order.

use crate::advanced::Advanced;
use crate::rig::*;
use crate::warp::Lattice;

/// One axis' bracketing keys and the weight of the upper one.
#[derive(Clone, Copy)]
pub(crate) struct Span {
    pub(crate) lo: usize,
    pub(crate) hi: usize,
    pub(crate) t: f32,
}

/// Keyform grids take a key exactly when the value is this close to it; blend shapes do not snap.
const KEY_SNAP: f32 = 0.001;

#[inline]
pub(crate) fn span(keys: &[f32], value: f32) -> Span {
    let last = keys.len() - 1;
    if last == 0 {
        return Span { lo: 0, hi: 0, t: 0.0 };
    }
    if value <= keys[0] {
        return Span { lo: 0, hi: 0, t: 0.0 };
    }
    if value >= keys[last] {
        if (value - keys[last]).abs() < KEY_SNAP {
            return span_exact(keys, keys[last]);
        }
        return Span { lo: last, hi: last, t: 0.0 };
    }
    let j = bracket_index(keys, value);
    // Check lower key first to preserve left-to-right tie-breaking if two keys sit within 2 * KEY_SNAP.
    if (value - keys[j]).abs() < KEY_SNAP {
        return span_exact(keys, keys[j]);
    }
    if (value - keys[j + 1]).abs() < KEY_SNAP {
        return span_exact(keys, keys[j + 1]);
    }
    let width = keys[j + 1] - keys[j];
    let t = if width > 0.0 { (value - keys[j]) / width } else { 0.0 };
    Span { lo: j, hi: j + 1, t }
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
fn weights<F>(grid: &Grid<F>, values: &[f32], out: &mut Vec<(usize, f32)>) {
    out.clear();
    if grid.axes.is_empty() {
        out.push((0, 1.0));
        return;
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
        if cell != u32::MAX {
            out.push((cell as usize, 1.0));
        }
        return;
    }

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
        }
    }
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
    glue_intensity: f32,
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
            Channel::GlueIntensity => state.glue_intensity = scalar,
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
            for w in points.windows(2) {
                if x <= w[1].0 {
                    let width = w[1].0 - w[0].0;
                    let t = if width > 0.0 { (x - w[0].0) / width } else { 1.0 };
                    return w[0].1 + (w[1].1 - w[0].1) * t;
                }
            }
            points[points.len() - 1].1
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

/// A draw order as the sort key: plus a thousandth, truncated, so nearly tied blended orders tie.
#[inline]
fn order_key(value: f32) -> i64 {
    (value + 0.001).floor() as i64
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
fn collect_part_hidden_meshes(rig: &Rig, hidden: &mut Vec<bool>) -> bool {
    if rig.parts.iter().all(|p| p.visible) {
        hidden.clear();
        return false;
    }
    hidden.clear();
    hidden.resize(rig.meshes.len(), false);
    let mut seen_parts = vec![false; rig.parts.len()];
    let mut stack = Vec::new();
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

#[inline]
fn mesh_draws_in_pose(rig: &Rig, pose: &Pose, m: usize, part_hidden: &[bool]) -> bool {
    rig.meshes[m].visible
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
        if g.part.is_some_and(|p| rig.parts.get(p).is_some_and(|pt| !pt.visible)) {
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
        scratch[start..end].sort_by_key(|c| c.0);
        for pos in start..end {
            let child_idx = scratch[pos].1;
            match &g.children[child_idx] {
                RenderNode::Mesh(m) => {
                    if mesh_draws_in_pose(rig, pose, *m, part_hidden) {
                        visit(*m as i32)
                    }
                }
                RenderNode::Group(child) => {
                    if child.part.is_some_and(|p| rig.parts.get(p).is_some_and(|pt| !pt.visible)) {
                        continue;
                    }
                    match (child.part, &child.composite) {
                        (Some(p), Some(_)) => {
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

/// The first hit area (in file order) one of whose visible meshes covers canvas point ([x], [y]) in [pose].
pub fn hit_area_at(rig: &Rig, pose: &Pose, x: f32, y: f32) -> Option<usize> {
    let mut part_hidden = Vec::new();
    let has_hidden = collect_part_hidden_meshes(rig, &mut part_hidden);
    let hidden_slice = if has_hidden { &part_hidden[..] } else { &[][..] };
    let covers = |m: usize| -> bool {
        let (Some(g), Some(v)) = (&rig.meshes[m].geometry, pose.vertices.get(m)) else { return false };
        if !mesh_draws_in_pose(rig, pose, m, hidden_slice) || pose.opacity.get(m).map_or(true, |o| *o <= 0.0) {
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
    /// Whether each mesh's own keyform grid and ancestor deformer grids are in range at this pose.
    pub(crate) mesh_active: Vec<bool>,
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

#[derive(Default)]
pub struct Evaluator {
    values: Vec<f32>,
    defaults: Vec<f32>,
    cells: Vec<(usize, f32)>,
    scratch_base: Vec<f32>,
    deformer_active_scratch: Vec<bool>,
    part_hidden_scratch: Vec<bool>,
    render_sort_scratch: Vec<(i64, usize)>,
    pub pose: Pose,
}

impl Evaluator {
    pub fn new() -> Evaluator {
        Evaluator::default()
    }

    /// Populates both [commands] (`p2l_render_commands`) and [order] (`p2l_render_order`) in a single
    /// allocation-free walk over [rig]'s render tree.
    pub fn fill_render_lists(&mut self, rig: &Rig, commands: &mut Vec<i32>, order: &mut Vec<u32>) {
        commands.clear();
        order.clear();
        commands.reserve(rig.meshes.len());
        order.reserve(rig.meshes.len());
        let has_hidden = collect_part_hidden_meshes(rig, &mut self.part_hidden_scratch);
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
        self.values.clear();
        self.defaults.clear();
        self.values.reserve(rig.parameters.len());
        self.defaults.reserve(rig.parameters.len());
        for (i, p) in rig.parameters.iter().enumerate() {
            self.values.push(p.normalize(parameters.get(i).copied().unwrap_or(p.default)));
            self.defaults.push(p.normalize(p.default));
        }
        if let Some(a) = advanced.as_deref_mut() {
            a.override_parameters(rig, &mut self.values, &self.defaults);
        }
        let (values, defaults, cells, scratch_base, deformer_active) = (
            &self.values,
            &self.defaults,
            &mut self.cells,
            &mut self.scratch_base,
            &mut self.deformer_active_scratch,
        );
        let pose = &mut self.pose;

        // Reuse existing Transform::Warp lattice allocations across frames instead of dropping and reallocating.
        let deformer_count = rig.deformers.len();
        if pose.deformers.len() > deformer_count {
            pose.deformers.truncate(deformer_count);
        }
        pose.deformer_opacity.clear();
        pose.deformer_multiply.clear();
        pose.deformer_screen.clear();
        deformer_active.clear();
        pose.deformer_opacity.reserve(deformer_count);
        pose.deformer_multiply.reserve(deformer_count);
        pose.deformer_screen.reserve(deformer_count);
        deformer_active.reserve(deformer_count);
        for (i, d) in rig.deformers.iter().enumerate() {
            let arc = advanced.as_deref().and_then(|a| a.arc(rig, i));
            let state = if i < pose.deformers.len() {
                let (head, tail) = pose.deformers.split_at_mut(i);
                let parent = d.parent.map(|p| &head[p]);
                deformer_frame_in_place(d, parent, values, defaults, cells, scratch_base, arc, &mut tail[0])
            } else {
                let parent = d.parent.map(|p| &pose.deformers[p]);
                let (transform, st) = deformer_frame(d, parent, values, defaults, cells, arc);
                pose.deformers.push(transform);
                st
            };
            let geom_in_range = match &d.kind {
                DeformerKind::Warp { lattice, .. } => lattice.as_ref().map_or(true, |g| grid_in_range(g, values)),
                DeformerKind::Rotation { pivot, .. } => pivot.as_ref().map_or(true, |g| grid_in_range(g, values)),
            };
            let parent_active = d.parent.map_or(true, |p| deformer_active[p]);
            let active = parent_active && geom_in_range;
            deformer_active.push(active);

            let inherited_op = d.parent.map_or(1.0, |p| pose.deformer_opacity[p]);
            let inherited_mul = d.parent.map_or(WHITE, |p| pose.deformer_multiply[p]);
            let inherited_scr = d.parent.map_or(BLACK, |p| pose.deformer_screen[p]);
            // Each stage clamps, so blend shapes cannot carry an object outside [0, 1].
            let op = if active { state.opacity.clamp(0.0, 1.0) * inherited_op } else { 0.0 };
            pose.deformer_opacity.push(op);
            pose.deformer_multiply.push(multiply_rgb(clamp_rgb(state.multiply), inherited_mul));
            pose.deformer_screen.push(screen_rgb(clamp_rgb(state.screen), inherited_scr));
        }

        let mesh_count = rig.meshes.len();
        pose.vertices.resize(mesh_count, Vec::new());
        pose.opacity.clear();
        pose.draw_order.clear();
        pose.multiply.clear();
        pose.screen.clear();
        pose.mesh_active.clear();
        pose.opacity.reserve(mesh_count);
        pose.draw_order.reserve(mesh_count);
        pose.multiply.reserve(mesh_count);
        pose.screen.reserve(mesh_count);
        pose.mesh_active.reserve(mesh_count);
        for (m, mesh) in rig.meshes.iter().enumerate() {
            let out = &mut pose.vertices[m];
            let state = mesh_local_with_scratch(mesh, values, defaults, cells, scratch_base, out);
            if let Some(a) = advanced.as_deref_mut() {
                a.correct_mesh(rig, m, values, defaults, out);
            }
            if let Some(parent) = mesh.parent {
                pose.deformers[parent].apply_slice(out);
            }
            let geom_in_range = mesh.offsets.as_ref().map_or(true, |g| grid_in_range(g, values));
            let parent_active = mesh.parent.map_or(true, |p| deformer_active[p]);
            let active = parent_active && geom_in_range;
            pose.mesh_active.push(active);

            let inherited_op = mesh.parent.map_or(1.0, |p| pose.deformer_opacity[p]);
            let inherited_mul = mesh.parent.map_or(WHITE, |p| pose.deformer_multiply[p]);
            let inherited_scr = mesh.parent.map_or(BLACK, |p| pose.deformer_screen[p]);
            let op = if active { state.opacity.clamp(0.0, 1.0) * inherited_op } else { 0.0 };
            pose.opacity.push(op);
            pose.draw_order.push(state.draw_order);
            pose.multiply.push(multiply_rgb(clamp_rgb(state.multiply), inherited_mul));
            pose.screen.push(screen_rgb(clamp_rgb(state.screen), inherited_scr));
        }

        pose.part_draw_order.clear();
        pose.part_draw_order.reserve(rig.parts.len());
        for part in &rig.parts {
            let mut state = part_state(part, values, cells);
            if !part.shapes.is_empty() {
                let base = part_state(part, defaults, cells);
                for binding in &part.shapes {
                    let (blended, count) = blend(binding, values);
                    for (s, w) in blended[..count].iter().flatten() {
                        toward(&mut state, &base, s.opacity, Some(s.draw_order), s.multiply, s.screen, *w);
                    }
                }
            }
            pose.part_draw_order.push(state.draw_order);
        }
        pose.part_opacity.clear();
        pose.part_multiply.clear();
        pose.part_screen.clear();
        pose.part_opacity.reserve(rig.parts.len());
        pose.part_multiply.reserve(rig.parts.len());
        pose.part_screen.reserve(rig.parts.len());
        for part in &rig.parts {
            pose.part_opacity.push(part.composite.opacity.clamp(0.0, 1.0));
            pose.part_multiply.push(part.composite.multiply);
            pose.part_screen.push(part.composite.screen);
        }
        composite_states(&rig.render, values, cells, pose);

        for glue in &rig.glues {
            let mut state = ChannelState {
                draw_order: 0.0, opacity: 1.0, multiply: WHITE, screen: BLACK, flip_x: false, flip_y: false, glue_intensity: glue.intensity,
            };
            apply_channels(&glue.channels, values, &mut state, cells);
            let intensity = state.glue_intensity;
            if glue.mesh_a == glue.mesh_b {
                let vertices = &mut pose.vertices[glue.mesh_a];
                for pair in &glue.pairs {
                    for k in 0..2 {
                        let a = pair.a * 2 + k;
                        let b = pair.b * 2 + k;
                        let (pa, pb) = (vertices[a], vertices[b]);
                        vertices[a] = pa + (pb - pa) * pair.weight_a * intensity;
                        vertices[b] = pb + (pa - pb) * pair.weight_b * intensity;
                    }
                }
                continue;
            }
            let (a, b) = if glue.mesh_a < glue.mesh_b {
                let (left, right) = pose.vertices.split_at_mut(glue.mesh_b);
                (&mut left[glue.mesh_a], &mut right[0])
            } else {
                let (left, right) = pose.vertices.split_at_mut(glue.mesh_a);
                (&mut right[0], &mut left[glue.mesh_b])
            };
            for pair in &glue.pairs {
                let (pa, pb) = ([a[pair.a * 2], a[pair.a * 2 + 1]], [b[pair.b * 2], b[pair.b * 2 + 1]]);
                for k in 0..2 {
                    a[pair.a * 2 + k] = pa[k] + (pb[k] - pa[k]) * pair.weight_a * intensity;
                    b[pair.b * 2 + k] = pb[k] + (pa[k] - pb[k]) * pair.weight_b * intensity;
                }
            }
        }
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

/// A mesh's vertices in its parent's space at [values] - rest positions, keyform offsets and blend shapes - and
/// its channel state.
#[allow(dead_code)]
pub(crate) fn mesh_local(mesh: &Mesh, values: &[f32], defaults: &[f32], cells: &mut Vec<(usize, f32)>, out: &mut Vec<f32>) -> ChannelState {
    let mut scratch_base = Vec::new();
    mesh_local_with_scratch(mesh, values, defaults, cells, &mut scratch_base, out)
}

fn mesh_local_with_scratch(
    mesh: &Mesh,
    values: &[f32],
    defaults: &[f32],
    cells: &mut Vec<(usize, f32)>,
    base_offsets: &mut Vec<f32>,
    out: &mut Vec<f32>,
) -> ChannelState {
    let mut state = mesh_state(mesh, values, cells);
    out.clear();
    if let Some(geometry) = &mesh.geometry {
        out.extend_from_slice(&geometry.positions);
        if let Some(grid) = &mesh.offsets {
            weights(grid, values, cells);
            for &(cell, w) in cells.iter() {
                for (o, d) in out.iter_mut().zip(&grid.cells[cell].1) {
                    *o += d * w;
                }
            }
        }
    }
    if !mesh.shapes.is_empty() {
        let base = mesh_state(mesh, defaults, cells);
        // Shape deltas are target offsets: they replace the offsets the default pose has.
        base_offsets.clear();
        base_offsets.resize(out.len(), 0.0);
        if let Some(grid) = &mesh.offsets {
            if grid_in_range(grid, defaults) {
                weights(grid, defaults, cells);
                for &(cell, w) in cells.iter() {
                    for (o, d) in base_offsets.iter_mut().zip(&grid.cells[cell].1) {
                        *o += d * w;
                    }
                }
            }
        }
        for binding in &mesh.shapes {
            let (blended, count) = blend(binding, values);
            for (s, w) in blended[..count].iter().flatten() {
                for ((o, d), b) in out.iter_mut().zip(&s.deltas).zip(&*base_offsets) {
                    *o += (d - b) * *w;
                }
                toward(&mut state, &base, s.opacity, Some(s.draw_order), s.multiply, s.screen, *w);
            }
        }
    }
    state
}

fn deformer_state(d: &Deformer, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
    let mut state = ChannelState { draw_order: 0.0, opacity: d.opacity, multiply: d.multiply, screen: d.screen, flip_x: false, flip_y: false, glue_intensity: 1.0 };
    if let DeformerKind::Rotation { flip_x, flip_y, .. } = d.kind {
        state.flip_x = flip_x;
        state.flip_y = flip_y;
    }
    apply_channels(&d.channels, values, &mut state, cells);
    state
}

/// Each isolated group's composite state into [pose]: the group's channels over its composite's statics.
fn composite_states(g: &RenderGroup, values: &[f32], cells: &mut Vec<(usize, f32)>, pose: &mut Pose) {
    if let (Some(p), Some(c)) = (g.part, &g.composite) {
        if p < pose.part_opacity.len() {
            let mut state = ChannelState {
                draw_order: 0.0, opacity: c.opacity, multiply: c.multiply, screen: c.screen, flip_x: false, flip_y: false, glue_intensity: 1.0,
            };
            apply_channels(&g.channels, values, &mut state, cells);
            pose.part_opacity[p] = state.opacity.clamp(0.0, 1.0);
            pose.part_multiply[p] = state.multiply;
            pose.part_screen[p] = state.screen;
        }
    }
    for child in &g.children {
        if let RenderNode::Group(child) = child {
            composite_states(child, values, cells, pose);
        }
    }
}

fn part_state(part: &Part, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
    let mut state = ChannelState {
        draw_order: part.draw_order as f32, opacity: 1.0, multiply: WHITE, screen: BLACK, flip_x: false, flip_y: false, glue_intensity: 1.0,
    };
    apply_channels(&part.channels, values, &mut state, cells);
    state
}

fn mesh_state(mesh: &Mesh, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
    let mut state = ChannelState {
        draw_order: mesh.draw_order, opacity: mesh.opacity, multiply: mesh.multiply, screen: mesh.screen, flip_x: false, flip_y: false, glue_intensity: 1.0,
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
            // The frame stays rigid: it turns with the lattice's direction along v, measured from a point
            // a tenth of the lattice above the pivot, and keeps the scale of the rotation above the lattice.
            let origin = warp.apply(p.x, p.y);
            let above = warp.apply(p.x, p.y - 0.1);
            // Measured toward the point above, so a collapsed lattice turns by a quarter.
            let turn = (above[1] - origin[1]).atan2(above[0] - origin[0]).to_degrees() + 90.0;
            Transform::Rotation { origin, angle: p.angle + turn, scale: p.scale * scale, flip_x, flip_y }
        }
    }
}
