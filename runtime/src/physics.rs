//! Pendulum physics in the manner of Cubism's runtime (physics3.json): each group hangs a strand of
//! particles from a root that its inputs push sideways and tilt, and its outputs read the strand back
//! into parameters. Steps run at the rig's rate with inputs interpolated between frames, and outputs
//! interpolate between the last two steps; at an unlimited rate the outputs lag one frame. Both
//! translation rotations reuse the already rotated x, as that runtime does.

use crate::rig::{PhysicsGroup, PhysicsOutput, PhysicsSource, Rig};

const AIR_RESISTANCE: f32 = 5.0;
const MAXIMUM_WEIGHT: f32 = 100.0;
const MOVEMENT_THRESHOLD: f32 = 0.001;
const MAX_DELTA_TIME: f32 = 5.0;

#[derive(Debug, Clone, Copy, Default)]
struct V2 {
    x: f32,
    y: f32,
}

impl V2 {
    fn new(x: f32, y: f32) -> V2 {
        V2 { x, y }
    }
    fn add(self, o: V2) -> V2 {
        V2::new(self.x + o.x, self.y + o.y)
    }
    fn sub(self, o: V2) -> V2 {
        V2::new(self.x - o.x, self.y - o.y)
    }
    fn scale(self, s: f32) -> V2 {
        V2::new(self.x * s, self.y * s)
    }
    fn normalized(self) -> V2 {
        let length = (self.x * self.x + self.y * self.y).sqrt();
        if length == 0.0 || !length.is_finite() {
            V2::new(0.0, 0.0)
        } else {
            V2::new(self.x / length, self.y / length)
        }
    }
}

/// The signed angle from [from] to [to], in (-π, π].
fn direction_to_radian(from: V2, to: V2) -> f32 {
    let mut r = to.y.atan2(to.x) - from.y.atan2(from.x);
    while r < -std::f32::consts::PI {
        r += 2.0 * std::f32::consts::PI;
    }
    while r > std::f32::consts::PI {
        r -= 2.0 * std::f32::consts::PI;
    }
    r
}

#[derive(Debug, Clone)]
struct Particle {
    radius: f32,
    mobility: f32,
    delay: f32,
    acceleration: f32,
    position: V2,
    last_position: V2,
    last_gravity: V2,
    velocity: V2,
}

#[derive(Debug, Clone)]
struct Strand {
    particles: Vec<Particle>,
    current: Vec<f32>,
    previous: Vec<f32>,
}

impl Strand {
    fn new(group: &PhysicsGroup, base_gravity: V2) -> Strand {
        let g = if base_gravity.x == 0.0 && base_gravity.y == 0.0 { V2::new(0.0, 1.0) } else { base_gravity.normalized() };
        let mut particles = Vec::with_capacity(group.segments.len() + 1);
        let root = Particle {
            radius: 0.0, mobility: 0.0, delay: 0.0, acceleration: 0.0,
            position: V2::default(), last_position: V2::default(), last_gravity: g, velocity: V2::default(),
        };
        particles.push(root);
        for s in &group.segments {
            let above = particles.last().unwrap().position;
            let position = above.add(g.scale(s.length));
            particles.push(Particle {
                radius: s.length, mobility: s.mobility, delay: s.delay, acceleration: s.acceleration,
                position, last_position: position, last_gravity: g, velocity: V2::default(),
            });
        }
        Strand { particles, current: vec![0.0; group.outputs.len()], previous: vec![0.0; group.outputs.len()] }
    }

    fn rotated_gravity(base_gravity: V2, total_angle: f32) -> V2 {
        let radian = total_angle.to_radians();
        let (sin, cos) = radian.sin_cos();
        let g = if base_gravity.x == 0.0 && base_gravity.y == 0.0 { V2::new(0.0, 1.0) } else { base_gravity };
        V2::new(g.x * cos + g.y * sin, -g.x * sin + g.y * cos).normalized()
    }

    fn update(&mut self, translation: V2, total_angle: f32, base_gravity: V2, wind: V2, threshold: f32, dt: f32) {
        let p = &mut self.particles;
        p[0].position = translation;
        let gravity = Self::rotated_gravity(base_gravity, total_angle);
        for i in 1..p.len() {
            let force = gravity.scale(p[i].acceleration).add(wind);
            p[i].last_position = p[i].position;
            let delay = p[i].delay * dt * 30.0;
            let mut direction = p[i].position.sub(p[i - 1].position);
            let r = direction_to_radian(p[i].last_gravity, gravity) / AIR_RESISTANCE;
            direction.x = r.cos() * direction.x - direction.y * r.sin();
            direction.y = r.sin() * direction.x + direction.y * r.cos();
            p[i].position = p[i - 1].position.add(direction);
            let velocity = p[i].velocity.scale(delay);
            let pull = force.scale(delay * delay);
            p[i].position = p[i].position.add(velocity).add(pull);
            let new_direction = p[i].position.sub(p[i - 1].position).normalized();
            p[i].position = p[i - 1].position.add(new_direction.scale(p[i].radius));
            if p[i].position.x.abs() < threshold {
                p[i].position.x = 0.0;
            }
            if delay != 0.0 {
                p[i].velocity = p[i].position.sub(p[i].last_position).scale(1.0 / delay * p[i].mobility);
            }
            p[i].last_gravity = gravity;
        }
    }

    /// Hangs the strand at rest from [translation]: each particle along the force it feels, still, as Cubism's
    /// stabilization places it.
    fn settle(&mut self, translation: V2, total_angle: f32, base_gravity: V2, wind: V2, threshold: f32) {
        let p = &mut self.particles;
        p[0].position = translation;
        p[0].last_position = translation;
        let gravity = Self::rotated_gravity(base_gravity, total_angle);
        for i in 1..p.len() {
            let force = gravity.scale(p[i].acceleration).add(wind);
            let direction = if force.x == 0.0 && force.y == 0.0 { gravity } else { force.normalized() };
            p[i].position = p[i - 1].position.add(direction.scale(p[i].radius));
            if p[i].position.x.abs() < threshold {
                p[i].position.x = 0.0;
            }
            p[i].last_position = p[i].position;
            p[i].velocity = V2::default();
            p[i].last_gravity = gravity;
        }
    }

    /// The raw output of vertex [index]: its sideways or vertical offset, or its angle against the segment above.
    fn output(&self, o: &PhysicsOutput) -> Option<f32> {
        let i = o.vertex;
        if i < 1 || i >= self.particles.len() {
            return None;
        }
        let translation = self.particles[i].position.sub(self.particles[i - 1].position);
        let value = match o.source {
            PhysicsSource::X => translation.x,
            PhysicsSource::Y => translation.y,
            PhysicsSource::Angle => {
                let parent = if i >= 2 { self.particles[i - 1].position.sub(self.particles[i - 2].position) } else { V2::new(0.0, 1.0) };
                direction_to_radian(parent, translation)
            }
        };
        Some(if o.reflect { -value } else { value })
    }
}

/// [value] mapped from the parameter's range, split at its midpoint, onto the normalization range split
/// at its default; negated unless inverted.
fn normalize(value: f32, min: f32, max: f32, norm_min: f32, norm_max: f32, norm_default: f32, inverted: bool) -> f32 {
    let (lo, hi) = (min.min(max), min.max(max));
    let value = value.clamp(lo, hi);
    let (norm_lo, norm_hi) = (norm_min.min(norm_max), norm_min.max(norm_max));
    let middle = lo + (hi - lo) / 2.0;
    let offset = value - middle;
    let result = if offset > 0.0 {
        let p = hi - middle;
        if p != 0.0 { offset * ((norm_hi - norm_default) / p) + norm_default } else { 0.0 }
    } else if offset < 0.0 {
        let p = lo - middle;
        if p != 0.0 { offset * ((norm_lo - norm_default) / p) + norm_default } else { 0.0 }
    } else {
        norm_default
    };
    if inverted { result } else { -result }
}

/// Writes a scaled output into [value]: clamped to the range, then mixed in by the output's weight. Only
/// angle outputs carry a scale; translation outputs scale by zero, as in that runtime.
fn write_output(value: &mut f32, min: f32, max: f32, raw: f32, o: &PhysicsOutput) {
    let scale = if o.source == PhysicsSource::Angle { o.scale } else { 0.0 };
    let v = (raw * scale).clamp(min.min(max), max.max(min));
    let weight = o.weight / MAXIMUM_WEIGHT;
    *value = if weight >= 1.0 { v } else { *value * (1.0 - weight) + v * weight };
}

/// The physics state of one rig.
#[derive(Debug, Clone)]
pub struct Physics {
    strands: Vec<Strand>,
    input_caches: Option<Vec<f32>>,
    caches: Vec<f32>,
    remain: f32,
    /// Base gravity direction in strand space (x right, y down); default `(0.0, 1.0)`.
    pub gravity: (f32, f32),
    /// What every strand feels besides gravity, in the strands' units (x right, y down), as Cubism's wind.
    pub wind: (f32, f32),
}

/// What [group]'s inputs make of [values]: the root's translation, turned by the tilt, and the tilt in degrees.
fn inputs(rig: &Rig, group: &PhysicsGroup, values: &[f32]) -> (V2, f32) {
    let mut translation = V2::default();
    let mut angle = 0.0f32;
    for i in &group.inputs {
        let p = &rig.parameters[i.parameter];
        let w = i.weight / MAXIMUM_WEIGHT;
        let n = &group.normalization;
        let value = values[i.parameter];
        match i.source {
            PhysicsSource::X => translation.x += normalize(value, p.min, p.max, n.position_min, n.position_max, n.position_default, i.reflect) * w,
            PhysicsSource::Y => translation.y += normalize(value, p.min, p.max, n.position_min, n.position_max, n.position_default, i.reflect) * w,
            PhysicsSource::Angle => angle += normalize(value, p.min, p.max, n.angle_min, n.angle_max, n.angle_default, i.reflect) * w,
        }
    }
    let r = (-angle).to_radians();
    translation.x = translation.x * r.cos() - translation.y * r.sin();
    translation.y = translation.x * r.sin() + translation.y * r.cos();
    (translation, angle)
}

impl Physics {
    pub fn new(rig: &Rig) -> Physics {
        let gravity = (rig.physics_gravity[0], -rig.physics_gravity[1]);
        let base_g = V2::new(gravity.0, gravity.1);
        let wind = (rig.physics_wind[0], -rig.physics_wind[1]);
        Physics {
            strands: rig.physics.iter().map(|g| Strand::new(g, base_g)).collect(),
            input_caches: None,
            caches: Vec::new(),
            remain: 0.0,
            gravity,
            wind,
        }
    }

    /// Whether every pendulum strand has come to rest (velocities and last step displacements negligible).
    pub fn is_settled(&self) -> bool {
        if self.strands.is_empty() {
            return true;
        }
        if self.input_caches.is_none() {
            return false;
        }
        self.strands.iter().all(|strand| {
            strand.particles.iter().skip(1).all(|p| {
                let dx = (p.position.x - p.last_position.x).abs();
                let dy = (p.position.y - p.last_position.y).abs();
                let vx = p.velocity.x.abs();
                let vy = p.velocity.y.abs();
                dx <= 1e-4 && dy <= 1e-4 && vx <= 1e-3 && vy <= 1e-3
            }) && strand.current.iter().zip(&strand.previous).all(|(a, b)| (a - b).abs() <= 1e-4)
        })
    }

    /// Puts every strand at rest under the pose [values] (one per parameter) and writes its outputs into them,
    /// so physics starts from equilibrium instead of swinging into it.
    pub fn stabilize(&mut self, rig: &Rig, values: &mut [f32]) {
        let base_g = V2::new(self.gravity.0, self.gravity.1);
        let wind = V2::new(self.wind.0, self.wind.1);
        for (group, strand) in rig.physics.iter().zip(self.strands.iter_mut()) {
            let (translation, angle) = inputs(rig, group, values);
            strand.settle(translation, angle, base_g, wind, MOVEMENT_THRESHOLD * group.normalization.position_max);
            for (k, o) in group.outputs.iter().enumerate() {
                if let Some(raw) = strand.output(o) {
                    strand.current[k] = raw;
                    strand.previous[k] = raw;
                    let p = &rig.parameters[o.parameter];
                    write_output(&mut values[o.parameter], p.min, p.max, raw, o);
                }
            }
        }
        self.input_caches = Some(values.to_vec());
        self.caches = values.to_vec();
        self.remain = 0.0;
    }

    /// Advances by [dt] seconds from [values], one per parameter, and writes the outputs into them.
    pub fn step(&mut self, rig: &Rig, dt: f32, values: &mut [f32]) {
        self.step_skipping(rig, dt, values, &[]);
    }

    /// [step] with the groups [skip] marks left out: neither moved nor written.
    pub fn step_skipping(&mut self, rig: &Rig, dt: f32, values: &mut [f32], skip: &[bool]) {
        if !(dt > 0.0) || self.strands.is_empty() {
            return;
        }
        self.remain += dt;
        if self.remain > MAX_DELTA_TIME {
            self.remain = 0.0;
        }
        let input = self.input_caches.get_or_insert_with(|| values.to_vec());
        self.caches.resize(values.len(), 0.0);
        let h = if rig.physics_fps > 0.0 { 1.0 / rig.physics_fps } else { dt };
        let base_g = V2::new(self.gravity.0, self.gravity.1);
        let wind = V2::new(self.wind.0, self.wind.1);
        while self.remain >= h {
            let weight = h / self.remain;
            for j in 0..values.len() {
                self.caches[j] = input[j] * (1.0 - weight) + values[j] * weight;
                input[j] = self.caches[j];
            }
            for (g, (group, strand)) in rig.physics.iter().zip(self.strands.iter_mut()).enumerate() {
                if skip.get(g) == Some(&true) {
                    continue;
                }
                strand.previous.copy_from_slice(&strand.current);
                let (translation, angle) = inputs(rig, group, &self.caches);
                strand.update(translation, angle, base_g, wind, MOVEMENT_THRESHOLD * group.normalization.position_max, h);
                for (k, o) in group.outputs.iter().enumerate() {
                    if let Some(raw) = strand.output(o) {
                        strand.current[k] = raw;
                        let p = &rig.parameters[o.parameter];
                        write_output(&mut self.caches[o.parameter], p.min, p.max, raw, o);
                    }
                }
            }
            self.remain -= h;
        }
        let alpha = self.remain / h;
        for (g, (group, strand)) in rig.physics.iter().zip(&self.strands).enumerate() {
            if skip.get(g) == Some(&true) {
                continue;
            }
            for (k, o) in group.outputs.iter().enumerate() {
                if o.vertex < 1 || o.vertex >= strand.particles.len() {
                    continue;
                }
                let p = &rig.parameters[o.parameter];
                let raw = strand.previous[k] * (1.0 - alpha) + strand.current[k] * alpha;
                write_output(&mut values[o.parameter], p.min, p.max, raw, o);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rig::{Normalization, PhysicsGroup, PhysicsSegment};

    #[test]
    fn zero_length_segment_stays_finite() {
        let group = PhysicsGroup {
            id: "p".into(),
            name: "p".into(),
            inputs: vec![],
            outputs: vec![],
            segments: vec![PhysicsSegment { length: 0.0, mobility: 1.0, delay: 1.0, acceleration: 1.0 }],
            normalization: Normalization {
                position_min: -10.0,
                position_default: 0.0,
                position_max: 10.0,
                angle_min: -10.0,
                angle_default: 0.0,
                angle_max: 10.0,
            },
        };
        let mut strand = Strand::new(&group, V2::new(0.0, 1.0));
        strand.update(V2::new(0.0, 0.0), 0.0, V2::new(0.0, 1.0), V2::new(0.0, 0.0), 0.001, 1.0 / 30.0);
        assert!(strand.particles.iter().all(|particle| particle.position.x.is_finite() && particle.position.y.is_finite()));
    }

    #[test]
    fn high_link_counts_anchor_only_out_of_range_vertex_and_zero_norm_stay_safe() {
        use crate::rig::{PhysicsInput, PhysicsOutput};
        let inputs: Vec<PhysicsInput> = (0..18)
            .map(|i| PhysicsInput { parameter: i, weight: 50.0, source: PhysicsSource::Angle, reflect: false })
            .collect();
        let outputs: Vec<PhysicsOutput> = (0..20)
            .map(|i| PhysicsOutput { parameter: i, vertex: i + 1, scale: 1.0, weight: 100.0, source: PhysicsSource::Angle, reflect: false })
            .collect();
        let many = PhysicsGroup {
            id: "many".into(),
            name: "many".into(),
            inputs,
            outputs,
            segments: vec![PhysicsSegment { length: 5.0, mobility: 0.9, delay: 0.9, acceleration: 1.2 }; 18],
            normalization: Normalization {
                position_min: 0.0,
                position_default: 0.0,
                position_max: 0.0,
                angle_min: 0.0,
                angle_default: 0.0,
                angle_max: 0.0,
            },
        };
        let anchor_only = PhysicsGroup {
            id: "anchor".into(),
            name: "anchor".into(),
            inputs: vec![PhysicsInput { parameter: 0, weight: 100.0, source: PhysicsSource::Angle, reflect: false }],
            outputs: vec![PhysicsOutput { parameter: 21, vertex: 1, scale: 1.0, weight: 100.0, source: PhysicsSource::Angle, reflect: false }],
            segments: vec![],
            normalization: Normalization {
                position_min: -10.0,
                position_default: 0.0,
                position_max: 10.0,
                angle_min: -10.0,
                angle_default: 0.0,
                angle_max: 10.0,
            },
        };
        let mut strand_many = Strand::new(&many, V2::new(0.0, 1.0));
        strand_many.update(V2::new(1.0, 0.0), 10.0, V2::new(0.0, 1.0), V2::new(0.0, 0.0), 0.001, 1.0 / 30.0);
        assert!(strand_many.output(&many.outputs[17]).is_some());
        assert!(strand_many.output(&many.outputs[18]).is_none());
        assert!(strand_many.output(&many.outputs[19]).is_none());

        let mut strand_anchor = Strand::new(&anchor_only, V2::new(0.0, 1.0));
        strand_anchor.update(V2::new(1.0, 0.0), 10.0, V2::new(0.0, 1.0), V2::new(0.0, 0.0), 0.001, 1.0 / 30.0);
        assert!(strand_anchor.output(&anchor_only.outputs[0]).is_none());

        // Zero-width normalization evaluates cleanly to 0 without NaN.
        let n = normalize(15.0, -30.0, 30.0, 0.0, 0.0, 0.0, false);
        assert!(n.is_finite() && n == 0.0);
    }
}
