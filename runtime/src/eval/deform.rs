//! Keyform grid sampling, blend shapes, deformer/bone frame kernels, color channels, and influence skinning.

use super::plan::BoneSkinTransform;
use super::{Pose, Transform};
use crate::rig::*;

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
pub(super) fn grid_in_range<F>(grid: &Grid<F>, values: &[f32]) -> bool {
    grid.axes.iter().all(|axis| axis_in_range(&axis.keys, values[axis.parameter]))
}

#[inline]
pub(super) fn clamp_rgb(c: Rgb) -> Rgb {
    [c[0].clamp(0.0, 1.0), c[1].clamp(0.0, 1.0), c[2].clamp(0.0, 1.0)]
}

#[inline]
pub(super) fn multiply_rgb(local: Rgb, parent: Rgb) -> Rgb {
    [
        (local[0] * parent[0]).clamp(0.0, 1.0),
        (local[1] * parent[1]).clamp(0.0, 1.0),
        (local[2] * parent[2]).clamp(0.0, 1.0),
    ]
}

#[inline]
pub(super) fn screen_rgb(local: Rgb, parent: Rgb) -> Rgb {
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
    pub(super) draw_order: f32,
    pub(super) opacity: f32,
    pub(super) multiply: Rgb,
    pub(super) screen: Rgb,
    pub(super) flip_x: bool,
    pub(super) flip_y: bool,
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
pub(super) fn toward(state: &mut ChannelState, base: &ChannelState, opacity: f32, draw_order: Option<f32>, multiply: Rgb, screen: Rgb, w: f32) {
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
pub(super) fn blend<'a, S>(binding: &'a Binding<S>, values: &[f32]) -> ([Option<(&'a S, f32)>; 2], usize) {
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
pub(super) struct InfluenceScratch {
    phis: Vec<f32>,
    dqs: Vec<DqsAccum>,
    lbs_w: Vec<f32>,
    lbs_accum: Vec<f32>,
    delta_accum: Vec<f32>,
    /// The vertices one influence moves, in its source's space.
    local: Vec<f32>,
}

/// Evaluates [d] directly into an existing [slot], reusing `Transform::Warp`'s `Vec<f32>` buffer across frames.
pub(super) fn deformer_frame_in_place(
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
pub(super) fn composite_states(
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
pub(super) fn apply_influences(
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

pub(super) fn part_state(part: &Part, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
    let mut state = ChannelState {
        draw_order: part.draw_order as f32, opacity: 1.0, multiply: WHITE, screen: BLACK, flip_x: false, flip_y: false,
    };
    apply_channels(&part.channels, values, &mut state, cells);
    state
}

pub(super) fn mesh_state(mesh: &Mesh, values: &[f32], cells: &mut Vec<(usize, f32)>) -> ChannelState {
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
pub(super) fn rotation_frame(parent: Option<&Transform>, mut p: Pivot, base_angle: f32, flip_x: bool, flip_y: bool) -> Transform {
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
