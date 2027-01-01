//! Eye contour fitting, artwork stroke/branch decomposition, and eyelid/iris rigging.
//! Decodes eye measurement inputs and generates keyframe grids and blend shapes.

#![allow(dead_code, non_camel_case_types)]

mod geometry;
mod mesh_shapes;
mod strokes;

pub use geometry::{
    hump, mesh_of, sample_min_dist, EyeMesh, EyeOptions, EyePose, EyeRig,
};
pub use mesh_shapes::{
    closed_line_grid, drawing_opacity, form_param, iris_grid, lid_grid, lid_shapes, opacity_grid,
    open_param, paired_lid_grid, pupil_shapes, smile_param, squint_param, FittedEyeMotion,
};
pub use strokes::{
    decode_eye_inputs, decode_eye_inputs_from, eye_artwork_fitting_fit, eye_fitting_fit,
};

use crate::rig_ir::MeshGeometry;
use std::collections::{HashMap, HashSet};

#[derive(Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Debug)]
pub enum Side {
    LEFT,
    RIGHT,
    NONE,
}

impl Side {
    pub fn from_str(s: &str) -> Result<Self, String> {
        match s {
            "LEFT" => Ok(Side::LEFT),
            "RIGHT" => Ok(Side::RIGHT),
            "NONE" => Ok(Side::NONE),
            _ => Err(format!("Unknown side: {s}")),
        }
    }

    pub fn name(&self) -> &'static str {
        match self {
            Side::LEFT => "LEFT",
            Side::RIGHT => "RIGHT",
            Side::NONE => "NONE",
        }
    }

    pub fn suffix(&self) -> &'static str {
        match self {
            Side::LEFT => "L",
            Side::RIGHT => "R",
            Side::NONE => "",
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub enum EyeRegion {
    UPPER,
    LOWER,
}

impl EyeRegion {
    pub fn from_str(s: &str) -> Result<Self, String> {
        match s {
            "UPPER" => Ok(EyeRegion::UPPER),
            "LOWER" => Ok(EyeRegion::LOWER),
            _ => Err(format!("Unknown eye region: {s}")),
        }
    }

    pub fn lower_name(&self) -> &'static str {
        match self {
            EyeRegion::UPPER => "upper",
            EyeRegion::LOWER => "lower",
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub enum EyePrimitive {
    LINE,
    TUFT,
    SIDE,
    SKIN,
    AUTO,
}

impl EyePrimitive {
    pub fn from_str(s: &str) -> Result<Self, String> {
        match s {
            "LINE" => Ok(EyePrimitive::LINE),
            "TUFT" => Ok(EyePrimitive::TUFT),
            "SIDE" => Ok(EyePrimitive::SIDE),
            "SKIN" => Ok(EyePrimitive::SKIN),
            "AUTO" => Ok(EyePrimitive::AUTO),
            _ => Err(format!("Unknown eye primitive: {s}")),
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct Bounds {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}

impl Bounds {
    pub fn width(&self) -> f32 {
        self.right - self.left
    }
    pub fn height(&self) -> f32 {
        self.bottom - self.top
    }
    pub fn center_x(&self) -> f32 {
        (self.left + self.right) * 0.5
    }
    pub fn center_y(&self) -> f32 {
        (self.top + self.bottom) * 0.5
    }
}

#[derive(Clone, Copy, Debug)]
pub struct EyePoint {
    pub x: f32,
    pub y: f32,
}

impl EyePoint {
    pub fn distance(self, other: EyePoint) -> f32 {
        (self.x - other.x).hypot(self.y - other.y)
    }
}

#[derive(Clone)]
pub struct EyeStroke {
    pub region: EyeRegion,
    pub points: Vec<EyePoint>,
    pub half_widths: Vec<f32>,
    pub observed: Vec<bool>,
}

impl EyeStroke {
    pub fn at(&self, x: f32) -> EyePoint {
        if let Some(i) = self.points.iter().position(|p| p.x >= x) {
            if i == 0 {
                return self.points[0];
            }
            let a = self.points[i - 1];
            let b = self.points[i];
            let t = (x - a.x) / (b.x - a.x).max(1e-8);
            EyePoint {
                x: a.x + (b.x - a.x) * t,
                y: a.y + (b.y - a.y) * t,
            }
        } else {
            *self.points.last().unwrap()
        }
    }

    pub fn half_width(&self, x: f32) -> f32 {
        if let Some(i) = self.points.iter().position(|p| p.x >= x) {
            if i == 0 {
                return self.half_widths[0];
            }
            let t = ((x - self.points[i - 1].x) / (self.points[i].x - self.points[i - 1].x).max(1e-8))
                .clamp(0.0, 1.0);
            self.half_widths[i - 1] + (self.half_widths[i] - self.half_widths[i - 1]) * t
        } else {
            *self.half_widths.last().unwrap()
        }
    }

    pub fn is_observed(&self, x: f32) -> bool {
        if x < self.points[0].x || x > self.points.last().unwrap().x {
            return false;
        }
        let mut best_i = 0;
        let mut best_d = f32::INFINITY;
        for (i, p) in self.points.iter().enumerate() {
            let d = (p.x - x).abs();
            if d < best_d {
                best_d = d;
                best_i = i;
            }
        }
        self.observed[best_i]
    }
}

#[derive(Clone)]
pub struct EyeContact {
    pub region: EyeRegion,
    pub from: f32,
    pub to: f32,
    pub centre: EyePoint,
}

#[derive(Clone)]
pub struct EyeBranch {
    pub root: EyePoint,
    pub tip: EyePoint,
    pub points: Vec<EyePoint>,
}

#[derive(Clone)]
pub struct EyeMaterialPart {
    pub id: String,
    pub region: EyeRegion,
    pub primitive: EyePrimitive,
    pub samples: Vec<EyePoint>,
    pub centre: EyePoint,
    pub contacts: Vec<EyeContact>,
    pub branches: Vec<EyeBranch>,
}

#[derive(Clone)]
pub struct EyeComponent {
    pub id: String,
    pub layer_id: String,
    pub side: Side,
    pub region: EyeRegion,
    pub primitive: EyePrimitive,
    pub samples: Vec<EyePoint>,
    pub centre: EyePoint,
    pub contact: EyeContact,
    pub branches: Vec<EyeBranch>,
    pub confidence: f32,
    pub source_stamp: String,
    pub contacts: Vec<EyeContact>,
    pub parts: Vec<EyeMaterialPart>,
}

#[derive(Clone)]
pub struct EyeArtwork {
    pub side: Side,
    pub upper: EyeStroke,
    pub lower: EyeStroke,
    pub components: Vec<EyeComponent>,
    pub opening_layers: HashSet<String>,
}

impl EyeArtwork {
    pub fn components_for_layer(&self, layer_id: &str) -> Vec<&EyeComponent> {
        self.components.iter().filter(|c| c.layer_id == layer_id).collect()
    }
}

#[derive(Clone)]
pub struct EyeFit {
    pub side: Side,
    pub origin_x: f32,
    pub origin_y: f32,
    pub axis_x: f32,
    pub axis_y: f32,
    pub width: f32,
    pub upper: Vec<f32>,
    pub lower: Vec<f32>,
    pub closed: Option<Vec<f32>>,
    pub iris: Option<Bounds>,
    pub artwork: Option<EyeArtwork>,
    pub opening_layers: HashSet<String>,
    pub upper_correction: Option<Vec<f32>>,
}

impl EyeFit {
    pub const SAMPLES: usize = 17;

    pub fn u(k: usize) -> f32 {
        k as f32 / (Self::SAMPLES - 1) as f32
    }

    pub fn sample(curve: &[f32], u: f32) -> f32 {
        let f = u.clamp(0.0, 1.0) * (Self::SAMPLES - 1) as f32;
        let i = (f as usize).min(Self::SAMPLES - 2);
        curve[i] + (curve[i + 1] - curve[i]) * (f - i as f32)
    }

    fn down_x(&self) -> f32 {
        if self.axis_x >= 0.0 {
            -self.axis_y
        } else {
            self.axis_y
        }
    }

    fn down_y(&self) -> f32 {
        if self.axis_x >= 0.0 {
            self.axis_x
        } else {
            -self.axis_x
        }
    }

    pub fn corner_v(&self) -> f32 {
        *self.upper.last().unwrap()
    }

    pub fn baseline(&self, u: f32) -> f32 {
        self.corner_v() * u
    }

    pub fn to_canvas(&self, u: f32, v: f32) -> (f32, f32) {
        (
            self.origin_x + (u * self.axis_x + v * self.down_x()) * self.width,
            self.origin_y + (u * self.axis_y + v * self.down_y()) * self.width,
        )
    }

    pub fn to_eye(&self, x: f32, y: f32) -> (f32, f32) {
        let dx = (x - self.origin_x) / self.width;
        let dy = (y - self.origin_y) / self.width;
        (
            dx * self.axis_x + dy * self.axis_y,
            dx * self.down_x() + dy * self.down_y(),
        )
    }

    pub fn canvas_delta(&self, du: f32, dv: f32) -> (f32, f32) {
        (
            (du * self.axis_x + dv * self.down_x()) * self.width,
            (du * self.axis_y + dv * self.down_y()) * self.width,
        )
    }

    pub fn moved(&self, moves: &HashMap<String, (f32, f32)>) -> EyeFit {
        if moves.is_empty() {
            return self.clone();
        }
        let inner = *moves.get("inner").unwrap_or(&(0.0, 0.0));
        let outer = *moves.get("outer").unwrap_or(&(0.0, 0.0));
        let shifted = |curve: &[f32], peak: (f32, f32)| -> Vec<(f32, f32)> {
            (0..curve.len())
                .map(|k| {
                    let u = Self::u(k);
                    let (x, y) = self.to_canvas(u, curve[k]);
                    let m = hump(u).max(0.0);
                    let dx = inner.0 * (1.0 - u) + outer.0 * u + peak.0 * m;
                    let dy = inner.1 * (1.0 - u) + outer.1 * u + peak.1 * m;
                    (x + dx, y + dy)
                })
                .collect()
        };
        let upper_pts = shifted(&self.upper, *moves.get("upper").unwrap_or(&(0.0, 0.0)));
        let lower_pts = shifted(&self.lower, *moves.get("lower").unwrap_or(&(0.0, 0.0)));
        let closed_pts = self.closed.as_ref().map(|c| shifted(c, (0.0, 0.0)));
        let (ox, oy) = upper_pts[0];
        let (ex, ey) = *upper_pts.last().unwrap();
        let width = ((ex - ox) * self.axis_x + (ey - oy) * self.axis_y).max(1.0);
        let mut frame = self.clone();
        frame.origin_x = ox;
        frame.origin_y = oy;
        frame.width = width;
        let resample = |pts: &[(f32, f32)]| -> Vec<f32> {
            let mut framed: Vec<(f32, f32)> = pts.iter().map(|&(x, y)| frame.to_eye(x, y)).collect();
            framed.sort_by(|a, b| a.0.total_cmp(&b.0));
            (0..Self::SAMPLES)
                .map(|k| {
                    let u = k as f32 / (Self::SAMPLES - 1) as f32;
                    match framed.iter().position(|p| p.0 >= u) {
                        None => framed.last().unwrap().1,
                        Some(0) => framed[0].1,
                        Some(i) => {
                            let a = framed[i - 1];
                            let b = framed[i];
                            let t = ((u - a.0) / (b.0 - a.0).max(1e-5)).clamp(0.0, 1.0);
                            a.1 + (b.1 - a.1) * t
                        }
                    }
                })
                .collect()
        };
        let moved_upper = resample(&upper_pts);
        let moved_lower = resample(&lower_pts);
        let moved_closed = closed_pts.as_ref().map(|c| resample(c));
        let orig_upper_pts: Vec<(f32, f32)> = (0..self.upper.len())
            .map(|k| self.to_canvas(Self::u(k), self.upper[k]))
            .collect();
        let source_upper = resample(&orig_upper_pts);
        let upper_correction: Vec<f32> = moved_upper
            .iter()
            .zip(&source_upper)
            .map(|(a, b)| a - b)
            .collect();
        frame.upper = moved_upper;
        frame.lower = moved_lower;
        frame.closed = moved_closed;
        frame.artwork = None;
        frame.upper_correction = Some(upper_correction);
        frame
    }
}


pub struct SourceLayer {
    pub id: String,
    pub tag: String,
    pub side: String,
    pub role: Option<String>,
    pub left: f32,
    pub top: f32,
    pub width: usize,
    pub height: usize,
    pub rgba_key: String,
    pub bounds: Bounds,
    pub centroid_x: f32,
    pub centroid_y: f32,
    pub opaque_pixels: usize,
}

impl SourceLayer {
    pub fn alpha(&self, rgba: &[u8], x: isize, y: isize) -> u8 {
        if x < 0 || y < 0 || x >= self.width as isize || y >= self.height as isize {
            return 0;
        }
        rgba[((y as usize) * self.width + (x as usize)) * 4 + 3]
    }
}

pub struct Alignment {
    pub origin_x: f32,
    pub origin_y: f32,
    pub sin_a: f32,
    pub cos_a: f32,
}

impl Alignment {
    pub fn point(&self, x: f32, y: f32) -> (f32, f32) {
        let dx = x - self.origin_x;
        let dy = y - self.origin_y;
        (
            self.origin_x + dx * self.cos_a + dy * self.sin_a,
            self.origin_y - dx * self.sin_a + dy * self.cos_a,
        )
    }

    pub fn canvas(&self, x: f32, y: f32) -> (f32, f32) {
        let dx = x - self.origin_x;
        let dy = y - self.origin_y;
        (
            self.origin_x + dx * self.cos_a - dy * self.sin_a,
            self.origin_y + dx * self.sin_a + dy * self.cos_a,
        )
    }
}

pub struct EyeTargetMaterial {
    pub layer: String,
    pub parent: Option<String>,
    pub frame: Bounds,
    pub centroid_x: f32,
    pub centroid_y: f32,
    pub preset: bool,
    pub automatic_opacity: bool,
    pub opacity: f32,
}

pub struct PartOverride {
    pub source_stamp: String,
    pub side: Option<Side>,
    pub region: Option<EyeRegion>,
    pub primitive: Option<EyePrimitive>,
    pub path: Option<Vec<EyePoint>>,
    pub contacts: Option<Vec<EyeContact>>,
}

pub struct DecodedEyeInputs {
    pub face_center_x: f32,
    pub alignment: Option<Alignment>,
    pub artwork_stamps: HashMap<String, String>,
    pub moves: HashMap<Side, HashMap<String, (f32, f32)>>,
    pub corrections: HashMap<String, HashMap<String, PartOverride>>,
    pub targets: HashMap<String, EyeTargetMaterial>,
    pub jelly_squash: f32,
    pub jelly_stretch: f32,
    pub layers: Vec<SourceLayer>,
    pub art_targets: HashMap<String, String>,
    pub rasters: HashMap<String, Vec<u8>>,
    pub topology: HashMap<String, MeshGeometry>,
    pub folder_name: Option<String>,
    pub parameter_names: HashMap<String, String>,
}

impl DecodedEyeInputs {
    pub fn layer_for_target(&self, id: &str) -> Result<&SourceLayer, String> {
        let lid = self
            .art_targets
            .get(id)
            .ok_or_else(|| format!("Missing art target {id}"))?;
        self.layers
            .iter()
            .find(|l| l.id == *lid)
            .ok_or_else(|| format!("Missing source layer {lid}"))
    }

    pub fn align(&self, x: f32, y: f32) -> (f32, f32) {
        match &self.alignment {
            Some(a) => a.point(x, y),
            None => (x, y),
        }
    }
}

