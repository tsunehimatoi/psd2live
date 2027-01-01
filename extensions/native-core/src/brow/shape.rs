//! Brow shape model and `brow-shape` handler producing brow expression deformers and grids.

use super::resolve::{
    check_height_param, decode_source_meshes, ensure_parameters, find_upstream, knob_fraction,
    normalize_positions, parse_eye, parse_fit, parse_frame, resolve_brow_targets,
    resolve_brow_upstream, target_ids_from_req,
};
use crate::rig_ir::{
    decode_object_frame, decode_object_mesh, encode_object_frame, encode_object_mesh,
    objects_response, BlendBinding, KeyAxis, KeyCell, KeyGrid, MeshGeometry, MeshShape,
    ObjectCache, Parameter, Rgb,
};
use crate::standard_folder_id;
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub(super) const BROW_SAMPLES: usize = 17;

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(super) enum Side {
    Left,
    Right,
}

impl Side {
    pub(super) fn from_str(s: &str) -> Result<Self, String> {
        match s {
            "LEFT" => Ok(Side::Left),
            "RIGHT" => Ok(Side::Right),
            _ => Err(format!("Invalid brow side: {s}")),
        }
    }

    pub(super) fn suffix(self) -> &'static str {
        match self {
            Side::Left => "L",
            Side::Right => "R",
        }
    }
}

#[derive(Clone)]
pub(super) struct BrowFit {
    pub(super) side: Side,
    pub(super) origin_x: f32,
    pub(super) origin_y: f32,
    pub(super) axis_x: f32,
    pub(super) axis_y: f32,
    pub(super) length: f32,
    pub(super) centre: Vec<f32>,
}

impl BrowFit {
    pub(super) fn down_x(&self) -> f32 {
        if self.axis_x >= 0.0 {
            -self.axis_y
        } else {
            self.axis_y
        }
    }

    pub(super) fn down_y(&self) -> f32 {
        if self.axis_x >= 0.0 {
            self.axis_x
        } else {
            -self.axis_x
        }
    }

    pub(super) fn to_brow(&self, x: f32, y: f32) -> (f32, f32) {
        let dx = (x - self.origin_x) / self.length;
        let dy = (y - self.origin_y) / self.length;
        (
            dx * self.axis_x + dy * self.axis_y,
            dx * self.down_x() + dy * self.down_y(),
        )
    }

    pub(super) fn canvas_delta(&self, du: f32, dv: f32) -> (f32, f32) {
        (
            (du * self.axis_x + dv * self.down_x()) * self.length,
            (du * self.axis_y + dv * self.down_y()) * self.length,
        )
    }

    pub(super) fn sample(curve: &[f32], u: f32) -> f32 {
        let f = u.clamp(0.0, 1.0) * (BROW_SAMPLES - 1) as f32;
        let i = (f as usize).min(BROW_SAMPLES - 2);
        curve[i] + (curve[i + 1] - curve[i]) * (f - i as f32)
    }
}

#[allow(dead_code)]
#[derive(Clone, Copy)]
pub(super) struct BrowOptions {
    pub(super) shape: bool,
    pub(super) shape_strength: f32,
    pub(super) spring: bool,
    pub(super) blink: bool,
    pub(super) blink_dip: f32,
}

impl Default for BrowOptions {
    fn default() -> Self {
        Self {
            shape: false,
            shape_strength: 1.0,
            spring: false,
            blink: false,
            blink_dip: 1.0,
        }
    }
}

pub(super) struct BrowRig<'a> {
    fit: &'a BrowFit,
    unit: f32,
    options: BrowOptions,
}

impl<'a> BrowRig<'a> {
    pub(super) fn new(fit: &'a BrowFit, lift: f32, options: BrowOptions) -> Self {
        Self {
            fit,
            unit: lift / fit.length,
            options,
        }
    }

    pub(super) fn delta(&self, px: f32, py: f32, y: f32, angle: f32, x: f32, form: f32) -> (f32, f32) {
        self.delta_with_dip(px, py, y, angle, x, form, 0.0)
    }

    pub(super) fn delta_with_dip(
        &self,
        px: f32,
        py: f32,
        y: f32,
        angle: f32,
        x: f32,
        form: f32,
        dip: f32,
    ) -> (f32, f32) {
        let (u, v) = self.fit.to_brow(px, py);
        let k = self.options.shape_strength;
        let theta = 0.28 * k * angle;
        let cu = 0.5;
        let cv = BrowFit::sample(&self.fit.centre, 0.5);
        let cos_t = theta.cos();
        let sin_t = theta.sin();
        let ru = cu + (u - cu) * cos_t - (v - cv) * sin_t;
        let rv = cv + (u - cu) * sin_t + (v - cv) * cos_t;
        let uc = u.clamp(0.0, 1.0);
        let arch = -0.1 * k * form * 4.0 * uc * (1.0 - uc);
        let dip_shape = dip * self.unit * (0.35 + 0.15 * (1.0 - uc));
        let du = (ru - u) + 0.08 * k * x;
        let dv = (rv - v) - y * self.unit + arch + dip_shape;
        self.fit.canvas_delta(du, dv)
    }

    pub(super) fn form<F>(&self, positions: &[f32], frame: [f32; 4], f: F) -> Vec<f32>
    where
        F: Fn(f32, f32) -> (f32, f32),
    {
        let width = (frame[2] - frame[0]).max(1e-4);
        let height = (frame[3] - frame[1]).max(1e-4);
        let mut out = vec![0.0; positions.len()];
        for i in (0..positions.len()).step_by(2) {
            let (dx, dy) = f(positions[i], positions[i + 1]);
            out[i] = dx / width;
            out[i + 1] = dy / height;
        }
        out
    }

    pub(super) fn grid(
        &self,
        positions: &[f32],
        frame: [f32; 4],
        brow_y: &str,
        brow_angle: &str,
    ) -> KeyGrid<Vec<f32>> {
        let ys = [-1.0f32, 0.0, 1.0];
        let angles: &[f32] = if self.options.shape {
            &[-1.0, -0.5, 0.0, 0.5, 1.0]
        } else {
            &[0.0]
        };
        let mut cells = Vec::with_capacity(angles.len() * ys.len());
        for (a, &angle) in angles.iter().enumerate() {
            for (i, &y) in ys.iter().enumerate() {
                let coord = if self.options.shape {
                    vec![i as i32, a as i32]
                } else {
                    vec![i as i32]
                };
                let deltas = self.form(positions, frame, |px, py| {
                    self.delta(px, py, y, angle, 0.0, 0.0)
                });
                cells.push(KeyCell {
                    coordinate: coord,
                    form: deltas,
                });
            }
        }
        let mut axes = vec![KeyAxis {
            parameter: brow_y.to_string(),
            keys: ys.to_vec(),
        }];
        if self.options.shape {
            axes.push(KeyAxis {
                parameter: brow_angle.to_string(),
                keys: angles.to_vec(),
            });
        }
        KeyGrid { axes, cells }
    }

    pub(super) fn shapes(
        &self,
        positions: &[f32],
        frame: [f32; 4],
        brow_x: &str,
        brow_form: &str,
        spring: Option<&str>,
        draw_order: f32,
        opacity: f32,
        multiply: Rgb,
        screen: Rgb,
    ) -> Vec<BlendBinding<MeshShape>> {
        let make_shape = |deltas: Vec<f32>| MeshShape {
            deltas,
            draw_order,
            opacity,
            multiply: multiply.clone(),
            screen: screen.clone(),
        };
        let mut out = Vec::new();
        if self.options.spring {
            if let Some(spring_id) = spring {
                let neg = make_shape(self.form(positions, frame, |px, py| {
                    self.delta(px, py, -0.18, 0.0, 0.0, 0.0)
                }));
                let pos = make_shape(self.form(positions, frame, |px, py| {
                    self.delta(px, py, 0.18, 0.0, 0.0, 0.0)
                }));
                out.push(BlendBinding {
                    parameter: spring_id.to_string(),
                    keys: vec![-1.0, 0.0, 1.0],
                    neutral_index: 1,
                    shapes: vec![Some(neg), None, Some(pos)],
                    limits: Vec::new(),
                });
            }
        }
        if self.options.shape {
            let x_neg = make_shape(self.form(positions, frame, |px, py| {
                self.delta(px, py, 0.0, 0.0, -1.0, 0.0)
            }));
            let x_pos = make_shape(self.form(positions, frame, |px, py| {
                self.delta(px, py, 0.0, 0.0, 1.0, 0.0)
            }));
            out.push(BlendBinding {
                parameter: brow_x.to_string(),
                keys: vec![-1.0, 0.0, 1.0],
                neutral_index: 1,
                shapes: vec![Some(x_neg), None, Some(x_pos)],
                limits: Vec::new(),
            });
            let f_neg = make_shape(self.form(positions, frame, |px, py| {
                self.delta(px, py, 0.0, 0.0, 0.0, -1.0)
            }));
            let f_pos = make_shape(self.form(positions, frame, |px, py| {
                self.delta(px, py, 0.0, 0.0, 0.0, 1.0)
            }));
            out.push(BlendBinding {
                parameter: brow_form.to_string(),
                keys: vec![-1.0, 0.0, 1.0],
                neutral_index: 1,
                shapes: vec![Some(f_neg), None, Some(f_pos)],
                limits: Vec::new(),
            });
        }
        out
    }
}


pub fn handle_brow_shape(req: &Request, cache: &ObjectCache) -> Response {
    match handle_brow_shape_inner(req, cache) {
        Ok(resp) => resp,
        Err(msg) => Response::Error(msg),
    }
}

fn handle_brow_shape_inner(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    let values = req.context_values().ok_or("Missing brow shape context")?;
    if values.get("schema").and_then(Json::as_str) != Some("brow-shape/1") {
        return Err("Missing brow shape source inputs".into());
    }
    let names: Vec<String> = values
        .get("names")
        .and_then(Json::as_arr)
        .ok_or("Missing brow shape names")?
        .iter()
        .filter_map(|v| v.as_str().map(String::from))
        .collect();
    let group_name = values
        .get("group")
        .and_then(Json::as_str)
        .ok_or("Missing brow shape group")?;
    let eye_provider = values.get("eye_provider").and_then(Json::as_str);
    let targets_obj = values
        .get("targets")
        .and_then(Json::as_obj)
        .ok_or("Missing brow shape targets")?;

    let config = req.config();
    let scaffold_id = config
        .get("scaffold")
        .and_then(Json::as_str)
        .ok_or("Brow shape requires scaffold")?;
    let base_id = config
        .get("base")
        .and_then(Json::as_str)
        .ok_or("Brow shape requires base")?;
    let upstream_json = req.context_upstream();
    let upstream = upstream_json
        .as_ref()
        .and_then(Json::as_arr)
        .unwrap_or(&[]);
    let target_ids_vec = resolve_brow_targets(req);
    let resolved = resolve_brow_upstream(
        upstream,
        &target_ids_vec,
        scaffold_id,
        base_id,
        false,
        "Brow shape requires a shared scaffold",
        "Brow shape requires a compatible fitted brow provider",
    )?;
    let scaffold_json = &resolved.scaffold_json;
    let fitted = resolved.fitted;
    let lift = knob_fraction(
        fitted.get("config").unwrap_or(&Json::Null),
        "lift",
        45.0,
        0.2,
        1.0,
    )?;
    let strength = knob_fraction(config, "strength", 100.0, 0.0, 2.0)?;

    if names.is_empty() {
        return Ok(objects_response(HashMap::new(), Vec::new(), Vec::new()));
    }
    let raw_meshes = decode_source_meshes(req)?;
    let target_set = target_ids_from_req(req);

    struct ShapeTarget {
        id: String,
        fit: BrowFit,
        eye: Option<(f32, f32)>,
        parent: Option<String>,
        frame: [f32; 4],
        raw: MeshGeometry,
    }

    let mut parsed_targets = Vec::with_capacity(targets_obj.len());
    let mut sides = HashSet::new();
    for (id, entry) in targets_obj {
        if !target_set.contains(id) {
            return Err(format!("Unexpected brow shape target {id}"));
        }
        let side = Side::from_str(
            entry
                .get("side")
                .and_then(Json::as_str)
                .ok_or("Missing target side")?,
        )?;
        let fit = parse_fit(side, entry.get("fit").ok_or("Missing fit")?)?;
        let eye = parse_eye(entry.get("eye").ok_or("Missing eye")?)?;
        let parent = entry
            .get("parent")
            .and_then(Json::as_str)
            .map(String::from);
        let frame_bounds = parse_frame(entry.get("frame").ok_or("Missing frame")?)?;
        let raw = raw_meshes
            .get(id)
            .ok_or_else(|| format!("Missing source mesh {id}"))?
            .clone();
        sides.insert(side);
        parsed_targets.push(ShapeTarget {
            id: id.clone(),
            fit,
            eye,
            parent,
            frame: frame_bounds,
            raw,
        });
    }

    if let Some(ep) = eye_provider {
        let eye_targets: Vec<&str> = parsed_targets
            .iter()
            .filter(|t| t.eye.is_some())
            .map(|t| t.id.as_str())
            .collect();
        if find_upstream(&upstream, "eye/fitted", None, Some(ep), Some(scaffold_json), &eye_targets).is_none() {
            return Err("Brow shape requires its captured fitted eyes".into());
        }
    }

    let mut frame = cache
        .get("frame")
        .and_then(|b| decode_object_frame(b).map_err(|e| e.to_string()))?;
    let frame_before = frame.clone();
    let suffixes = ["X", "Angle", "Form"];
    let mut declared = Vec::with_capacity(names.len());
    for (index, name) in names.iter().enumerate() {
        let left = index % 2 == 0;
        let side = if left { Side::Left } else { Side::Right };
        let suffix = suffixes[index / 2];
        let blend = suffix != "Angle" && sides.contains(&side);
        declared.push(Parameter {
            id: format!("ParamBrow{}{suffix}", side.suffix()),
            name: name.clone(),
            min: -1.0,
            max: 1.0,
            default: 0.0,
            repeat: false,
            blend,
            keys: if blend {
                Some(vec![-1.0, 0.0, 1.0])
            } else {
                None
            },
        });
    }
    ensure_parameters(
        &mut frame,
        declared,
        &standard_folder_id(req, "ParamGroupBrows"),
        group_name,
    )?;

    let mut changed_blobs = HashMap::new();
    if frame != frame_before {
        changed_blobs.insert("frame".to_string(), encode_object_frame(&frame));
    }

    for target in &parsed_targets {
        let mut mesh = cache
            .get(&format!("mesh:{}", target.id))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let side = target.fit.side.suffix();
        let height_id = format!("ParamBrow{side}Y");
        let angle_id = format!("ParamBrow{side}Angle");
        check_height_param(&frame, &height_id)?;

        let expected_geom = MeshGeometry {
            positions: normalize_positions(&target.raw.positions, target.frame, target.parent.is_some()),
            uvs: target.raw.uvs.clone(),
            indices: target.raw.indices.clone(),
        };
        if mesh.parent != target.parent || mesh.geometry.as_ref() != Some(&expected_geom) {
            return Err("Brow shape requires the fitted source mesh and parent frame".into());
        }

        let travel = target
            .eye
            .map(|(opening, width)| opening * width * lift)
            .unwrap_or_else(|| target.fit.length * 0.25 * lift / 0.45);
        let prior_rig = BrowRig::new(&target.fit, travel, BrowOptions::default());
        let prior_grid = prior_rig.grid(&target.raw.positions, target.frame, &height_id, &angle_id);
        if mesh.offsets.as_ref() != Some(&prior_grid)
            || !mesh.shapes.is_empty()
            || !mesh.channels.is_empty()
        {
            return Err("Brow shape requires the unedited fitted height grid, without earlier mesh motion or drawing tracks".into());
        }

        let rig = BrowRig::new(
            &target.fit,
            travel,
            BrowOptions {
                shape: true,
                shape_strength: strength,
                spring: false,
                blink: false,
                blink_dip: 1.0,
            },
        );
        let next_grid = rig.grid(&target.raw.positions, target.frame, &height_id, &angle_id);
        let next_shapes = rig.shapes(
            &target.raw.positions,
            target.frame,
            &format!("ParamBrow{side}X"),
            &format!("ParamBrow{side}Form"),
            None,
            mesh.draw_order,
            mesh.opacity,
            mesh.multiply.clone(),
            mesh.screen.clone(),
        );
        let before_mesh = mesh.clone();
        mesh.offsets = Some(next_grid);
        mesh.shapes = next_shapes;
        if mesh != before_mesh {
            changed_blobs.insert(format!("mesh:{}", mesh.id), encode_object_mesh(&mesh));
        }
    }

    Ok(objects_response(changed_blobs, Vec::new(), Vec::new()))
}

