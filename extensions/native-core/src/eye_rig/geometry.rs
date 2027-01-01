//! Eyelid opening curves, hermite eye bands, biharmonic field solver, and vertex displacement rig.

#![allow(dead_code, non_camel_case_types)]

use super::{EyeFit, EyePoint, EyePrimitive, EyeRegion, EyeStroke};
use std::collections::{HashMap, HashSet};

pub struct EyelidModel {
    centre_y: f32,
    corner_depth: f32,
}

impl EyelidModel {
    pub fn new(radius: f32, centre_y: f32) -> Self {
        let corner_depth = (radius * radius - 0.25 - centre_y * centre_y).max(1e-4).sqrt();
        Self {
            centre_y,
            corner_depth,
        }
    }

    pub fn edge(&self, u: f32, angle: f32) -> f32 {
        let b = 2.0 * (self.centre_y * angle.cos() + self.corner_depth * angle.sin());
        let c = (u - 0.5) * (u - 0.5) - 0.25;
        let root = (b * b - 4.0 * c).max(0.0).sqrt();
        let s = if angle.sin() >= 0.0 {
            (-b + root) * 0.5
        } else {
            (-b - root) * 0.5
        };
        -s * angle.cos()
    }

    pub fn angle_for(&self, height: f32) -> f32 {
        let mut lo = 0.05f32;
        let mut hi = 2.6f32;
        let rising = self.edge(0.5, lo) < self.edge(0.5, hi);
        for _ in 0..48 {
            let mid = (lo + hi) * 0.5;
            if (self.edge(0.5, mid) < height) == rising {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        (lo + hi) * 0.5
    }
}

const EYE_OPENING_CURVES: [[f32; 5]; 4] = [
    [
        -0.020840220153331757,
        0.04423410817980766,
        -0.020951110869646072,
        0.0021297826897352934,
        0.002628128742799163,
    ],
    [
        -0.8473459482192993,
        0.03265843167901039,
        0.20850403606891632,
        -0.04963310807943344,
        0.05584998056292534,
    ],
    [
        0.0030613390263170004,
        0.06932855397462845,
        -0.03216902166604996,
        -0.022964660078287125,
        -0.010055518709123135,
    ],
    [
        0.10951793938875198,
        -0.04601138457655907,
        -0.5181517004966736,
        0.029036708176136017,
        -0.17435814440250397,
    ],
];

fn eye_opening_model_at(u: f32, strength: f32) -> [f32; 4] {
    let x = 2.0 * u.clamp(0.0, 1.0) - 1.0;
    let mut out = [0.0f32; 4];
    for (idx, c) in EYE_OPENING_CURVES.iter().enumerate() {
        let mut b1 = 0.0f32;
        let mut b2 = 0.0f32;
        for j in (1..c.len()).rev() {
            let b = c[j] + 2.0 * x * b1 - b2;
            b2 = b1;
            b1 = b;
        }
        out[idx] = (c[0] + x * b1 - b2) * strength;
    }
    out
}

pub fn hump(u: f32) -> f32 {
    (std::f32::consts::PI * u.clamp(0.0, 1.0)).sin()
}

pub struct EyeBand {
    fit: EyeFit,
    stroke: EyeStroke,
    roundness: f32,
    smile_arc: f32,
    centres: Vec<f32>,
    pub half_width: f32,
    closed_override: Option<Vec<f32>>,
    closed_smile_override: Option<Vec<f32>>,
}

impl EyeBand {
    pub fn sample_hermite(values: &[f32], u: f32) -> f32 {
        let last = values.len() - 1;
        let tangent = |k: usize| -> f32 {
            if k == 0 {
                values[1] - values[0]
            } else if k == last {
                values[k] - values[k - 1]
            } else {
                (values[k + 1] - values[k - 1]) * 0.5
            }
        };
        if u < 0.0 {
            return values[0] + tangent(0) * u * last as f32;
        }
        if u > 1.0 {
            return values[last] + tangent(last) * (u - 1.0) * last as f32;
        }
        let x = u * last as f32;
        let i = (x as usize).min(last - 1);
        let t = x - i as f32;
        let t2 = t * t;
        let t3 = t2 * t;
        (2.0 * t3 - 3.0 * t2 + 1.0) * values[i]
            + (t3 - 2.0 * t2 + t) * tangent(i)
            + (-2.0 * t3 + 3.0 * t2) * values[i + 1]
            + (t3 - t2) * tangent(i + 1)
    }

    pub fn new(fit: &EyeFit, stroke: &EyeStroke, roundness: f32, smile_arc: f32) -> Self {
        let n = EyeFit::SAMPLES;
        let mut centres = Vec::with_capacity(n);
        for i in 0..n {
            let u = i as f32 / (n - 1) as f32;
            let radius = stroke.half_width(u).max(1.0 / (n - 1) as f32);
            let mut sum = 0.0f32;
            let mut cnt = 0usize;
            for p in &stroke.points {
                if (p.x - u).abs() <= radius && (0.0..=1.0).contains(&p.x) {
                    sum += p.y;
                    cnt += 1;
                }
            }
            centres.push(if cnt == 0 {
                stroke.at(u).y
            } else {
                sum / cnt as f32
            });
        }
        let mut hws: Vec<f32> = stroke
            .half_widths
            .iter()
            .enumerate()
            .filter(|&(i, _)| stroke.observed[i] && (0.2..=0.8).contains(&stroke.points[i].x))
            .map(|(_, &w)| w)
            .collect();
        hws.sort_by(|a, b| a.total_cmp(b));
        let half_width = if hws.is_empty() {
            1.0 / fit.width
        } else {
            hws[hws.len() / 2]
        }
        .max(0.5 / fit.width);
        Self {
            fit: fit.clone(),
            stroke: stroke.clone(),
            roundness,
            smile_arc,
            centres,
            half_width,
            closed_override: None,
            closed_smile_override: None,
        }
    }

    pub fn with_closed_override(mut self, normal: Vec<f32>, smile: Vec<f32>) -> Self {
        self.closed_override = Some(normal);
        self.closed_smile_override = Some(smile);
        self
    }

    pub fn centre(&self, u: f32) -> f32 {
        Self::sample_hermite(&self.centres, u)
    }

    pub fn slope(&self, u: f32) -> f32 {
        (self.centre(u + 0.001) - self.centre(u - 0.001)) / 0.002
    }

    pub fn closed(&self, u: f32, smile: bool) -> f32 {
        if let Some(ref ov) = if smile {
            &self.closed_smile_override
        } else {
            &self.closed_override
        } {
            return Self::sample_hermite(ov, u);
        }
        if !smile {
            if let Some(ref closed) = self.fit.closed {
                let corr = self
                    .fit
                    .upper_correction
                    .as_ref()
                    .map(|c| Self::sample_hermite(c, u))
                    .unwrap_or(0.0);
                return Self::sample_hermite(closed, u) + corr;
            }
        }
        let x = u.clamp(0.0, 1.0);
        let tilt = self.fit.corner_v();
        let midpoint = if smile {
            self.fit.baseline(0.5) - self.smile_arc
        } else {
            EyeFit::sample(&self.fit.lower, 0.5) - self.half_width * 2.0
        };
        let depth = if smile {
            -self.smile_arc
        } else {
            self.half_width * self.roundness
        };
        let end_slope = tilt + depth * 4.0 * (1.0 - 2.0 * x);
        let corr = self
            .fit
            .upper_correction
            .as_ref()
            .map(|c| Self::sample_hermite(c, u))
            .unwrap_or(0.0);
        midpoint + tilt * (x - 0.5) + depth * (4.0 * x * (1.0 - x) - 1.0) + (u - x) * end_slope + corr
    }

    pub fn move_pt(
        &self,
        u: f32,
        v: f32,
        open: f32,
        smile: bool,
        turn_tuft: bool,
        tooth_weight: f32,
    ) -> EyePoint {
        let o = open.clamp(0.0, 1.0);
        let rest = self.centre(u);
        let offset = v - rest;
        let target = self.closed(u, smile);
        let source_slope = self.slope(u);
        let target_slope =
            (self.closed(u + 0.001, smile) - self.closed(u - 0.001, smile)) / 0.002;
        let angle = (source_slope * o + target_slope * (1.0 - o)).atan() - source_slope.atan();
        let exposed = (-offset - self.half_width).max(0.0);
        let t = (exposed / self.half_width).clamp(0.0, 1.0);
        let blend = t * t * (3.0 - 2.0 * t);
        let tooth = if turn_tuft && !smile {
            2.0 * exposed * blend * (1.0 - o) * tooth_weight
        } else {
            0.0
        };
        let side = (offset - self.half_width).max(0.0);
        let retract = if self.stroke.region == EyeRegion::UPPER {
            side * side / (side + self.half_width) * (1.0 - o)
        } else {
            0.0
        };
        let dy = (target - rest) * (1.0 - o) + offset * (angle.cos() - 1.0) + tooth - retract;
        EyePoint {
            x: u - offset * angle.sin(),
            y: v + dy,
        }
    }
}

pub struct BiharmonicField {
    columns: usize,
    rows: usize,
    left: f32,
    top: f32,
    right: f32,
    bottom: f32,
    field: [Vec<f32>; 2],
}

impl BiharmonicField {
    pub fn new(
        columns: usize,
        rows: usize,
        left: f32,
        top: f32,
        right: f32,
        bottom: f32,
        fixed: &HashMap<usize, (f32, f32)>,
    ) -> Self {
        let n = columns * rows;
        let mut field = [vec![0.0f32; n], vec![0.0f32; n]];
        for axis in 0..2 {
            let mut value = vec![0.0f64; n];
            let mut is_fixed = vec![false; n];
            for (&node, &(vx, vy)) in fixed {
                is_fixed[node] = true;
                value[node] = if axis == 0 { vx as f64 } else { vy as f64 };
            }
            let laplacian = |d: &[f64]| -> Vec<f64> {
                let mut out = vec![0.0f64; n];
                for r in 0..rows {
                    for c in 0..columns {
                        let i = r * columns + c;
                        let mut s = -4.0 * d[i];
                        if c > 0 {
                            s += d[i - 1];
                        }
                        if c + 1 < columns {
                            s += d[i + 1];
                        }
                        if r > 0 {
                            s += d[i - columns];
                        }
                        if r + 1 < rows {
                            s += d[i + columns];
                        }
                        out[i] = s;
                    }
                }
                out
            };
            let normal = |d: &[f64]| -> Vec<f64> { laplacian(&laplacian(d)) };
            let mut rhs = normal(&value);
            for i in 0..n {
                rhs[i] = if is_fixed[i] { 0.0 } else { -rhs[i] };
            }
            let mut x = vec![0.0f64; n];
            let mut r = rhs.clone();
            let mut p = r.clone();
            let mut rr: f64 = r.iter().map(|v| v * v).sum();
            let rhs_norm: f64 = rhs.iter().map(|v| v * v).sum();
            let tolerance = 1e-10 * rhs_norm.max(1e-30);
            let mut iter = 0;
            while rr > tolerance && iter < 4 * n {
                let mut masked = vec![0.0f64; n];
                for i in 0..n {
                    if !is_fixed[i] {
                        masked[i] = p[i];
                    }
                }
                let mut ap = normal(&masked);
                for i in 0..n {
                    if is_fixed[i] {
                        ap[i] = 0.0;
                    }
                }
                let pap: f64 = p.iter().zip(&ap).map(|(a, b)| a * b).sum();
                if pap <= 0.0 {
                    break;
                }
                let alpha = rr / pap;
                for i in 0..n {
                    x[i] += alpha * p[i];
                    r[i] -= alpha * ap[i];
                }
                let next: f64 = r.iter().map(|v| v * v).sum();
                let beta = next / rr;
                for i in 0..n {
                    p[i] = r[i] + beta * p[i];
                }
                rr = next;
                iter += 1;
            }
            for i in 0..n {
                field[axis][i] = if is_fixed[i] { value[i] } else { x[i] } as f32;
            }
        }
        Self {
            columns,
            rows,
            left,
            top,
            right,
            bottom,
            field,
        }
    }

    pub fn nearest(columns: usize, rows: usize, left: f32, top: f32, right: f32, bottom: f32, x: f32, y: f32) -> usize {
        let col = (((x - left) / (right - left) * (columns - 1) as f32).round() as isize)
            .clamp(0, (columns - 1) as isize) as usize;
        let row = (((y - top) / (bottom - top) * (rows - 1) as f32).round() as isize)
            .clamp(0, (rows - 1) as isize) as usize;
        row * columns + col
    }

    pub fn at(&self, x: f32, y: f32) -> (f32, f32) {
        let fx = (x - self.left) / (self.right - self.left) * (self.columns - 1) as f32;
        let fy = (y - self.top) / (self.bottom - self.top) * (self.rows - 1) as f32;
        if fx < 0.0 || fy < 0.0 || fx > (self.columns - 1) as f32 || fy > (self.rows - 1) as f32 {
            return (0.0, 0.0);
        }
        let c = (fx.floor() as usize).min(self.columns - 2);
        let r = (fy.floor() as usize).min(self.rows - 2);
        let tx = fx - c as f32;
        let ty = fy - r as f32;
        let lerp = |axis: usize| -> f32 {
            let f = &self.field[axis];
            let top = f[r * self.columns + c] * (1.0 - tx) + f[r * self.columns + c + 1] * tx;
            let bottom =
                f[(r + 1) * self.columns + c] * (1.0 - tx) + f[(r + 1) * self.columns + c + 1] * tx;
            top * (1.0 - ty) + bottom * ty
        };
        (lerp(0), lerp(1))
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub enum EyeMesh {
    WHITE,
    UPPER_LASH,
    LOWER_LASH,
    SKIN,
}

pub fn mesh_of(tag: &str, role: Option<&str>) -> Option<EyeMesh> {
    if tag == "EYEWHITE" {
        Some(EyeMesh::WHITE)
    } else if tag != "EYELASH" {
        None
    } else if role == Some("LOWER") {
        Some(EyeMesh::LOWER_LASH)
    } else if role == Some("LID") || role == Some("SHADOW") {
        Some(EyeMesh::SKIN)
    } else {
        Some(EyeMesh::UPPER_LASH)
    }
}

#[derive(Clone)]
pub struct EyePose {
    pub upper: Vec<f32>,
    pub lower: Vec<f32>,
    pub fold: f32,
    pub lashes: f32,
    pub upper_dx: Option<Vec<f32>>,
    pub lower_dx: Option<Vec<f32>>,
    pub open: Option<f32>,
    pub smiling: bool,
}

#[derive(Clone, Copy, Default)]
pub struct EyeOptions {
    pub smile: bool,
    pub smile_arc: f32,
    pub smile_push: f32,
    pub wide: bool,
    pub wide_lift: f32,
    pub gaze: bool,
    pub gaze_follow: f32,
    pub emotion: bool,
    pub emotion_strength: f32,
    pub lid_fade: bool,
    pub aftershock: bool,
    pub softness: f32,
    pub highlight: bool,
    pub parallax: f32,
    pub squash: bool,
    pub brow_coupling: bool,
    pub brow_strength: f32,
    pub cheek_push: bool,
    pub cheek_strength: f32,
}

impl EyeOptions {
    pub fn defaults() -> Self {
        Self {
            smile_arc: 0.12,
            smile_push: 0.5,
            wide_lift: 0.1,
            gaze_follow: 1.0,
            emotion_strength: 1.0,
            softness: 1.0,
            parallax: 1.0,
            brow_strength: 1.0,
            cheek_strength: 1.0,
            ..Default::default()
        }
    }
}

pub struct EyeRig {
    pub fit: EyeFit,
    share: f32,
    squash: f32,
    smile_arc: f32,
    smile_push: f32,
    wide_lift: f32,
    model: EyelidModel,
    closed_target: Vec<f32>,
    open_rise: f32,
    closed_rise: f32,
    open_angle: f32,
    pub crease: f32,
    pub opening: f32,
    pub keys: Vec<f32>,
    upper_band: Option<EyeBand>,
    lower_band: Option<EyeBand>,
    smile_closed: Vec<f32>,
    pub(super) smile_stroke_closed: Vec<f32>,
    fields: std::cell::RefCell<HashMap<Vec<u32>, BiharmonicField>>,
}

impl EyeRig {
    pub const SWAP: f32 = 0.06;
    pub const CREASE: f32 = 0.15;
    pub const LATEST_CREASE: f32 = 0.25;
    const TAIL: f32 = 0.12;
    const TUCK: f32 = 0.03;
    const WING_DROOP: f32 = 0.35;
    const TIP: f32 = 0.04;

    pub fn new(
        fit: EyeFit,
        lower_share: f32,
        roundness: f32,
        lash_squash: f32,
        smile_arc: f32,
        smile_push: f32,
        wide_lift: f32,
    ) -> Self {
        let model = EyelidModel::new(0.5 + 0.18 * roundness, -0.18 * roundness);
        let mid = EyeFit::SAMPLES / 2;
        let closed_target: Vec<f32> = match &fit.closed {
            Some(c) => c.clone(),
            None => (0..EyeFit::SAMPLES)
                .map(|k| fit.lower[k] - 0.15 * (fit.lower[k] - fit.upper[k]))
                .collect(),
        };
        let rise = |curve: &[f32], k: usize| curve[k] - fit.baseline(EyeFit::u(k));
        let open_rise = rise(&fit.upper, mid);
        let closed_rise = rise(&closed_target, mid);
        let open_angle = model.angle_for(open_rise);
        let crease = (closed_rise / (closed_rise - open_rise).max(1e-3))
            .clamp(Self::CREASE, Self::LATEST_CREASE);
        let opening = fit.lower[mid] - fit.upper[mid];
        let keys = vec![
            0.0,
            if fit.closed.is_some() {
                Self::SWAP
            } else {
                crease * 0.5
            },
            crease,
            crease + (1.0 - crease) / 3.0,
            crease + 2.0 * (1.0 - crease) / 3.0,
            1.0,
        ];
        let upper_band = fit.artwork.as_ref().and_then(|art| {
            let obs = art.upper.observed.iter().filter(|&&y| y).count();
            if obs >= art.upper.points.len() / 3 {
                Some(EyeBand::new(&fit, &art.upper, roundness, smile_arc))
            } else {
                None
            }
        });
        let smile_closed: Vec<f32> = (0..EyeFit::SAMPLES)
            .map(|k| {
                let u = EyeFit::u(k);
                if let Some(ref band) = upper_band {
                    band.closed(u, true) + band.half_width
                } else {
                    fit.baseline(u) - smile_arc * 4.0 * u * (1.0 - u)
                }
            })
            .collect();
        let smile_stroke_closed: Vec<f32> = if let Some(ref band) = upper_band {
            (0..EyeFit::SAMPLES)
                .map(|k| band.closed(EyeFit::u(k), true))
                .collect()
        } else {
            smile_closed.clone()
        };

        let mut rig = Self {
            fit: fit.clone(),
            share: lower_share,
            squash: lash_squash,
            smile_arc,
            smile_push,
            wide_lift,
            model,
            closed_target,
            open_rise,
            closed_rise,
            open_angle,
            crease,
            opening,
            keys,
            upper_band,
            lower_band: None,
            smile_closed,
            smile_stroke_closed,
            fields: std::cell::RefCell::new(HashMap::new()),
        };

        let upper_zero = rig.upper(0.0);
        let lower_band = fit.artwork.as_ref().and_then(|art| {
            if art.lower.observed.iter().any(|&y| y) {
                let closed_norm: Vec<f32> = (0..EyeFit::SAMPLES)
                    .map(|k| {
                        let u = EyeFit::u(k);
                        rig.upper_band
                            .as_ref()
                            .map(|b| b.closed(u, false))
                            .unwrap_or_else(|| EyeFit::sample(&upper_zero, u))
                    })
                    .collect();
                let closed_sm: Vec<f32> = (0..EyeFit::SAMPLES)
                    .map(|k| {
                        let u = EyeFit::u(k);
                        rig.upper_band
                            .as_ref()
                            .map(|b| b.closed(u, true))
                            .unwrap_or_else(|| EyeFit::sample(&upper_zero, u))
                    })
                    .collect();
                Some(
                    EyeBand::new(&fit, &art.lower, roundness, smile_arc)
                        .with_closed_override(closed_norm, closed_sm),
                )
            } else {
                None
            }
        });
        rig.lower_band = lower_band;
        rig
    }

    fn expanded(&self, open: f32) -> EyePose {
        let mut upper = Vec::with_capacity(EyeFit::SAMPLES);
        let mut lower = Vec::with_capacity(EyeFit::SAMPLES);
        let mut u_dx = Vec::with_capacity(EyeFit::SAMPLES);
        let mut l_dx = Vec::with_capacity(EyeFit::SAMPLES);
        for k in 0..EyeFit::SAMPLES {
            let m = eye_opening_model_at(EyeFit::u(k), self.wide_lift * (open - 1.0));
            upper.push(self.fit.upper[k] + m[1] * self.opening);
            lower.push(self.fit.lower[k] + m[3] * self.opening);
            u_dx.push(m[0]);
            l_dx.push(m[2]);
        }
        EyePose {
            upper,
            lower,
            fold: 0.0,
            lashes: 1.0,
            upper_dx: Some(u_dx),
            lower_dx: Some(l_dx),
            open: None,
            smiling: false,
        }
    }

    pub fn upper(&self, open: f32) -> Vec<f32> {
        if open > 1.0 {
            return self.expanded(open).upper;
        }
        if open == 1.0 {
            return self.fit.upper.clone();
        }
        if open <= 0.0 {
            if let Some(ref c) = self.fit.closed {
                return c.clone();
            }
        }
        if let Some(ref band) = self.upper_band {
            let o = open.clamp(0.0, 1.0);
            return (0..self.fit.upper.len())
                .map(|k| {
                    let target = self
                        .fit
                        .closed
                        .as_ref()
                        .map(|c| c[k])
                        .unwrap_or_else(|| band.closed(EyeFit::u(k), false) + band.half_width);
                    target + (self.fit.upper[k] - target) * o
                })
                .collect();
        }
        let height = if open >= self.crease {
            self.open_rise * (open - self.crease) / (1.0 - self.crease)
        } else {
            self.closed_rise * (1.0 - open / self.crease)
        };
        let angle = self.model.angle_for(height);
        let keep = (height / self.open_rise).clamp(0.0, 1.0);
        let to_closed = if open >= self.crease {
            0.0
        } else {
            1.0 - open / self.crease
        };
        let closed_angle = self.model.angle_for(self.closed_rise);
        (0..EyeFit::SAMPLES)
            .map(|k| {
                let u = EyeFit::u(k);
                let rise_k = self.fit.upper[k] - self.fit.baseline(u);
                let lid = self.fit.baseline(u)
                    + self.model.edge(u, angle)
                    + (rise_k - self.model.edge(u, self.open_angle)) * keep;
                lid + (self.closed_target[k]
                    - (self.fit.baseline(u) + self.model.edge(u, closed_angle)))
                    * to_closed
            })
            .collect()
    }

    pub fn lower(&self, open: f32) -> Vec<f32> {
        if open > 1.0 {
            return self.expanded(open).lower;
        }
        let closed = self.upper(0.0);
        (0..EyeFit::SAMPLES)
            .map(|k| {
                self.fit.lower[k]
                    - self.share * (1.0 - open) * (self.fit.lower[k] - closed[k]).max(0.0)
            })
            .collect()
    }

    pub fn pose(&self, open: f32) -> EyePose {
        if open > 1.0 {
            self.expanded(open)
        } else {
            EyePose {
                upper: self.upper(open),
                lower: self.lower(open),
                fold: ((self.crease - open) / self.crease).clamp(0.0, 1.0).sqrt(),
                lashes: self.squash + (1.0 - self.squash) * open.min(1.0),
                upper_dx: None,
                lower_dx: None,
                open: Some(open),
                smiling: false,
            }
        }
    }

    pub fn smile_pose(&self, open: f32) -> EyePose {
        let o = open.clamp(0.0, 1.0);
        let up = (0..EyeFit::SAMPLES)
            .map(|k| self.smile_closed[k] + (self.fit.upper[k] - self.smile_closed[k]) * o)
            .collect();
        let push = self.smile_push * (1.0 - o) + (1.0 - self.smile_push) * (1.0 - o) * (1.0 - o);
        let low = (0..EyeFit::SAMPLES)
            .map(|k| self.fit.lower[k] - push * (self.fit.lower[k] - self.smile_closed[k]))
            .collect();
        EyePose {
            upper: up,
            lower: low,
            fold: ((0.3 - o) / 0.3).clamp(0.0, 1.0).sqrt(),
            lashes: self.squash + (1.0 - self.squash) * o,
            upper_dx: None,
            lower_dx: None,
            open: Some(open),
            smiling: true,
        }
    }

    pub fn shape(&self, d_upper: impl Fn(f32) -> f32, d_lower: impl Fn(f32) -> f32) -> EyePose {
        EyePose {
            upper: (0..EyeFit::SAMPLES)
                .map(|k| self.fit.upper[k] + d_upper(EyeFit::u(k)))
                .collect(),
            lower: (0..EyeFit::SAMPLES)
                .map(|k| self.fit.lower[k] + d_lower(EyeFit::u(k)))
                .collect(),
            fold: 0.0,
            lashes: 1.0,
            upper_dx: None,
            lower_dx: None,
            open: None,
            smiling: false,
        }
    }

    fn field_at(&self, pose: &EyePose, u: f32, v: f32) -> (f32, f32) {
        let mut key = Vec::with_capacity(EyeFit::SAMPLES * 4);
        for &x in &pose.upper {
            key.push(x.to_bits());
        }
        for &x in &pose.lower {
            key.push(x.to_bits());
        }
        if let Some(ref d) = pose.upper_dx {
            for &x in d {
                key.push(x.to_bits());
            }
        }
        if let Some(ref d) = pose.lower_dx {
            for &x in d {
                key.push(x.to_bits());
            }
        }
        let mut cache = self.fields.borrow_mut();
        let field = cache.entry(key).or_insert_with(|| {
            let mut fixed = HashMap::new();
            for k in 0..EyeFit::SAMPLES {
                let uu = EyeFit::u(k);
                let idx_u = BiharmonicField::nearest(
                    25,
                    33,
                    -0.45,
                    -1.4,
                    1.45,
                    0.9,
                    uu,
                    self.fit.upper[k],
                );
                fixed.insert(
                    idx_u,
                    (
                        pose.upper_dx.as_ref().map(|d| d[k]).unwrap_or(0.0),
                        pose.upper[k] - self.fit.upper[k],
                    ),
                );
                let idx_l = BiharmonicField::nearest(
                    25,
                    33,
                    -0.45,
                    -1.4,
                    1.45,
                    0.9,
                    uu,
                    self.fit.lower[k],
                );
                fixed.entry(idx_l).or_insert((
                    pose.lower_dx.as_ref().map(|d| d[k]).unwrap_or(0.0),
                    pose.lower[k] - self.fit.lower[k],
                ));
            }
            BiharmonicField::new(25, 33, -0.45, -1.4, 1.45, 0.9, &fixed)
        });
        field.at(u, v)
    }

    fn nearest_rim_u(rim: &[f32], u: f32, v: f32) -> f32 {
        let mut best = f32::INFINITY;
        let mut at = u.clamp(0.0, 1.0);
        for k in 0..EyeFit::SAMPLES - 1 {
            let x = EyeFit::u(k);
            let dx = EyeFit::u(k + 1) - x;
            let dy = rim[k + 1] - rim[k];
            let t = (((u - x) * dx + (v - rim[k]) * dy) / (dx * dx + dy * dy)).clamp(0.0, 1.0);
            let px = x + t * dx;
            let py = rim[k] + t * dy;
            let dist = (u - px) * (u - px) + (v - py) * (v - py);
            if dist < best {
                best = dist;
                at = px;
            }
        }
        at
    }

    fn widened_move(&self, mesh: EyeMesh, u: f32, v: f32, pose: &EyePose) -> (f32, f32) {
        let top = EyeFit::sample(&self.fit.upper, u);
        let bottom = EyeFit::sample(&self.fit.lower, u);
        let span = (bottom - top).max(1e-3);
        let t = ((v - top) / span).clamp(0.0, 1.0);
        let u_dx = pose.upper_dx.as_ref().unwrap();
        let l_dx = pose.lower_dx.as_ref().unwrap();
        let dx_upper = EyeFit::sample(u_dx, u);
        let dy_upper = EyeFit::sample(&pose.upper, u) - top;
        if mesh == EyeMesh::SKIN {
            let moved = self.field_at(pose, u, v);
            let dy = if v < top {
                moved.1.min(EyeFit::sample(&pose.upper, u) - v)
            } else {
                moved.1
            };
            return self.fit.canvas_delta(moved.0, dy);
        }
        let lower_weight = match mesh {
            EyeMesh::WHITE => t,
            EyeMesh::LOWER_LASH => 1.0,
            EyeMesh::UPPER_LASH => {
                let s = ((t - 0.35) / 0.3).clamp(0.0, 1.0);
                s * s * (3.0 - 2.0 * s)
            }
            EyeMesh::SKIN => unreachable!(),
        };
        let lower_u = if mesh != EyeMesh::WHITE && lower_weight > 0.0 {
            Self::nearest_rim_u(&self.fit.lower, u, v)
        } else {
            u
        };
        let dx_lower = EyeFit::sample(l_dx, lower_u);
        let dy_lower =
            EyeFit::sample(&pose.lower, lower_u) - EyeFit::sample(&self.fit.lower, lower_u);
        self.fit.canvas_delta(
            dx_upper + (dx_lower - dx_upper) * lower_weight,
            dy_upper + (dy_lower - dy_upper) * lower_weight,
        )
    }

    pub fn move_vertex(
        &self,
        mesh: EyeMesh,
        x: f32,
        y: f32,
        pose: &EyePose,
        layer_id: Option<&str>,
    ) -> (f32, f32) {
        let (u, v) = self.fit.to_eye(x, y);
        if let (Some(lid), true, true) = (
            layer_id,
            matches!(mesh, EyeMesh::UPPER_LASH | EyeMesh::LOWER_LASH),
            pose.open.map(|o| o <= 1.0).unwrap_or(true),
        ) {
            if let Some(ref art) = self.fit.artwork {
                let comps = art.components_for_layer(lid);
                let pt = EyePoint { x: u, y: v };
                let component = comps
                    .into_iter()
                    .min_by(|a, b| {
                        let da = sample_min_dist(&a.samples, pt);
                        let db = sample_min_dist(&b.samples, pt);
                        da.total_cmp(&db)
                    });
                if let Some(comp) = component {
                    if comp.primitive == EyePrimitive::SKIN
                        || (comp.primitive == EyePrimitive::AUTO && comp.contacts.is_empty())
                    {
                        return self.move_vertex(EyeMesh::SKIN, x, y, pose, None);
                    }
                    let band = if comp.region == EyeRegion::LOWER {
                        self.lower_band.as_ref()
                    } else {
                        self.upper_band.as_ref()
                    };
                    if let Some(b) = band {
                        if pose.open.is_none() {
                            let is_lower = comp.region == EyeRegion::LOWER;
                            let rest = if is_lower {
                                &self.fit.lower
                            } else {
                                &self.fit.upper
                            };
                            let target = if is_lower { &pose.lower } else { &pose.upper };
                            let dx = if is_lower {
                                pose.lower_dx.as_ref()
                            } else {
                                pose.upper_dx.as_ref()
                            }
                            .map(|c| EyeBand::sample_hermite(c, u))
                            .unwrap_or(0.0);
                            let diff: Vec<f32> =
                                (0..target.len()).map(|k| target[k] - rest[k]).collect();
                            return self
                                .fit
                                .canvas_delta(dx, EyeBand::sample_hermite(&diff, u));
                        }
                        let open_val = pose.open.unwrap();
                        let weight = if comp.primitive == EyePrimitive::TUFT {
                            1.0
                        } else {
                            comp.branches
                                .iter()
                                .filter(|br| {
                                    br.tip.y < br.root.y - b.half_width
                                        && (br.root.y - b.centre(br.root.x)).abs()
                                            <= b.half_width * 2.0
                                })
                                .map(|br| {
                                    let mut min_d = f32::INFINITY;
                                    for w in br.points.windows(2) {
                                        let a = w[0];
                                        let bb = w[1];
                                        let dx = bb.x - a.x;
                                        let dy = bb.y - a.y;
                                        let t = (((u - a.x) * dx + (v - a.y) * dy)
                                            / (dx * dx + dy * dy).max(1e-8))
                                            .clamp(0.0, 1.0);
                                        let proj = EyePoint {
                                            x: a.x + dx * t,
                                            y: a.y + dy * t,
                                        };
                                        min_d = min_d.min(pt.distance(proj));
                                    }
                                    (-min_d * min_d / (b.half_width * b.half_width * 4.0)).exp()
                                })
                                .fold(0.0f32, f32::max)
                        };
                        let mut p = b.move_pt(
                            u,
                            v,
                            open_val,
                            pose.smiling,
                            comp.region == EyeRegion::UPPER,
                            weight,
                        );
                        let distinct_regions: HashSet<EyeRegion> =
                            comp.parts.iter().map(|part| part.region).collect();
                        if distinct_regions.len() > 1 {
                            if let (Some(top), Some(low)) =
                                (self.upper_band.as_ref(), self.lower_band.as_ref())
                            {
                                let w = ((v - top.centre(u))
                                    / (low.centre(u) - top.centre(u)).max(1e-5))
                                .clamp(0.0, 1.0);
                                let smooth = w * w * (3.0 - 2.0 * w);
                                let a = top.move_pt(u, v, open_val, pose.smiling, true, weight);
                                let bb = low.move_pt(u, v, open_val, pose.smiling, false, 1.0);
                                p = EyePoint {
                                    x: a.x + (bb.x - a.x) * smooth,
                                    y: a.y + (bb.y - a.y) * smooth,
                                };
                            }
                        }
                        return self.fit.canvas_delta(p.x - u, p.y - v);
                    }
                }
            }
        }

        if pose.upper_dx.is_some() {
            return self.widened_move(mesh, u, v, pose);
        }
        let rest_upper = EyeFit::sample(&self.fit.upper, u);
        let rest_lower = EyeFit::sample(&self.fit.lower, u);
        let d_upper = EyeFit::sample(&pose.upper, u) - rest_upper;
        let d_lower = EyeFit::sample(&pose.lower, u) - rest_lower;
        let d_lower_closing =
            d_lower + (EyeFit::sample(&pose.upper, u) - (rest_lower + d_lower)) * pose.fold;
        let dv = match mesh {
            EyeMesh::WHITE => {
                let w = u.clamp(Self::TIP, 1.0 - Self::TIP);
                let top = EyeFit::sample(&self.fit.upper, w);
                let base = EyeFit::sample(&self.fit.lower, w);
                let span = (base - top).max(1e-3);
                let t = ((v - top) / span).clamp(-0.5, 1.5);
                let move_top = EyeFit::sample(&pose.upper, w) - top - Self::TUCK * pose.fold;
                let move_base = EyeFit::sample(&pose.lower, w) - base;
                let bottom =
                    move_base + (top + move_top - (base + move_base)) * pose.fold;
                move_top + t * (bottom - move_top)
            }
            EyeMesh::UPPER_LASH => {
                let reach = u.clamp(Self::TAIL, 1.0 - Self::TAIL);
                let upper_move = if reach == u {
                    d_upper + (v - rest_upper) * (pose.lashes - 1.0)
                } else {
                    let closing = (1.0 - pose.lashes) / (1.0 - self.squash).max(1e-3);
                    let turn =
                        Self::WING_DROOP * closing.clamp(0.0, 1.0) * if u > reach { 1.0 } else { -1.0 };
                    let du0 = u - reach;
                    let dv0 = (v - EyeFit::sample(&self.fit.upper, reach)) * pose.lashes;
                    let du1 = du0 * turn.cos() - dv0 * turn.sin();
                    let dv1 = du0 * turn.sin() + dv0 * turn.cos();
                    let anchor = EyeFit::sample(&self.fit.upper, reach);
                    return self.fit.canvas_delta(reach + du1 - u, anchor + dv1 - v);
                };
                let t = ((v - rest_upper) / (rest_lower - rest_upper).max(1e-3)).clamp(0.0, 1.0);
                let s = ((t - 0.35) / 0.3).clamp(0.0, 1.0);
                let toward_lower = s * s * (3.0 - 2.0 * s);
                upper_move + (d_lower_closing - upper_move) * toward_lower
            }
            EyeMesh::LOWER_LASH => d_lower_closing,
            EyeMesh::SKIN => {
                let moved = self.field_at(pose, u, v).1;
                let edge = EyeFit::sample(&pose.upper, u);
                if v < rest_upper && v + moved > edge {
                    edge - v
                } else {
                    moved
                }
            }
        };
        self.fit.canvas_delta(0.0, dv)
    }
}

pub fn sample_min_dist(samples: &[EyePoint], pt: EyePoint) -> f32 {
    let step = (samples.len() / 256).max(1);
    samples
        .iter()
        .step_by(step)
        .map(|s| s.distance(pt))
        .fold(f32::INFINITY, f32::min)
}

