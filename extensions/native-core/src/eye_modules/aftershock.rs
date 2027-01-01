//! `eye-aftershock` modifier handler adding blink bounce physics and eyelid blend shapes.

use super::context::{
    append_folder_tree, approx_eq_slice, build_rigs, check_neutral_world,
    compute_lid_or_paired_grid, compute_lid_shapes, expected_grid_matches, fits_and_artwork, knob,
    last_preceding, neutralized_shapes, obj_get, ok_objects, original_positions,
    provider_matches_cap, rest_channels, scale_shapes_for_lowered_carrier, target_ids,
    validate_scaffold_and_fitted,
};
use crate::eye_rig::{decode_eye_inputs_from, mesh_of, EyeOptions, FittedEyeMotion, Side};
use crate::rig_ir::{
    decode_object_frame, decode_object_mesh, encode_object_frame, encode_object_mesh, Deformer,
    ObjectCache, Parameter, PhysicsGroup, PhysicsInput, PhysicsNormalization, PhysicsOutput,
    PhysicsSegment,
};
use crate::space::collect_deformer_branch;
use crate::{output_id, standard_folder_id};
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_eye_aftershock(req: &Request, cache: &ObjectCache) -> Response {
    match eye_aftershock_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn eye_aftershock_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Unsupported eye.aftershock version".into());
    }
    let ctx = req.context_values().ok_or("Missing eye.aftershock context")?;
    if ctx.get("schema").and_then(Json::as_str) != Some("eye-aftershock/1") {
        return Err("Unsupported blink aftershock input schema".into());
    }
    let source_ctx = ctx.get("source").ok_or("Missing source context")?;
    let folder_title = ctx
        .get("folder")
        .and_then(Json::as_str)
        .ok_or("Missing folder")?;
    let physics_names: Vec<String> = ctx
        .get("physicsNames")
        .and_then(Json::as_arr)
        .ok_or("Missing physicsNames")?
        .iter()
        .filter_map(|v| v.as_str().map(String::from))
        .collect();
    let inputs = decode_eye_inputs_from(source_ctx, req, true)?;

    let targets = target_ids(req)?;
    let target_set: HashSet<&str> = targets.iter().map(String::as_str).collect();
    let config = req.config();
    let scaffold = config.get("scaffold").ok_or("Missing scaffold")?;
    let scaffold_id = scaffold.as_str().ok_or("Invalid scaffold")?;
    let base_id = config
        .get("base")
        .and_then(Json::as_str)
        .ok_or("Missing base")?;
    for tid in inputs.targets.keys() {
        if !target_set.contains(tid.as_str()) {
            return Err("Target mismatch in eye.aftershock inputs".into());
        }
    }
    let upstream_json = req.context_upstream();
    let upstream = upstream_json
        .as_ref()
        .and_then(Json::as_arr)
        .unwrap_or(&[]);
    let (fitted, preceding) = validate_scaffold_and_fitted(
        upstream,
        scaffold,
        scaffold_id,
        &target_set,
        true,
        "Blink aftershock v2 requires a version 2 source scaffold",
        base_id,
        "Missing fitted eye provider",
        Some("Blink aftershock v2 requires fitted eyes v1..v4"),
    )?;
    if preceding.iter().any(|p| {
        provider_matches_cap(
            p,
            "eye.aftershock",
            Some("psd2live.native.core/eye-aftershock"),
        )
    }) {
        return Err("Blink aftershock v2 cannot replace an earlier aftershock on the same mesh".into());
    }
    let coupled = [
        ("eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid")),
        ("eye.emotion", Some("psd2live.native.core/eye-emotion")),
        ("brow.lid-coupling", Some("psd2live.native.core/brow-lid-coupling")),
        ("mouth.cheek-lid", None),
    ];
    if preceding
        .iter()
        .any(|p| coupled.iter().any(|(c, a)| provider_matches_cap(p, c, *a)))
    {
        return Err("Blink aftershock v2 cannot compose with preceding coupled lid bindings".into());
    }

    let (fits, artwork) = fits_and_artwork(&inputs);
    if fits.is_empty() || inputs.layers.iter().all(|l| l.tag != "EYELASH") {
        return Ok(ok_objects(Vec::new()));
    }
    let fitted_values = fitted
        .get("config")
        .and_then(|c| c.get("values"))
        .unwrap_or(&Json::Null);
    let lower = knob(fitted_values, "lowerShare", 5.0, 0.0, 50.0)?;
    let roundness = knob(fitted_values, "roundness", 100.0, 40.0, 160.0)?;
    let squash = knob(fitted_values, "lashSquash", 60.0, 20.0, 100.0)?;
    let softness = knob(config.get("values").unwrap_or(&Json::Null), "softness", 100.0, 0.0, 200.0)?;

    let declared: Vec<Parameter> = [(Side::LEFT, "L"), (Side::RIGHT, "R")]
        .into_iter()
        .map(|(side, code)| {
            let id = format!("ParamEye{code}Bounce");
            let name = inputs
                .parameter_names
                .get(&id)
                .cloned()
                .ok_or_else(|| format!("Missing parameter name for {id}"))?;
            let blend = fits.contains_key(&side);
            Ok(Parameter {
                id,
                name,
                min: -1.0,
                max: 1.0,
                default: 0.0,
                blend,
                repeat: false,
                keys: if blend { Some(vec![-1.0, 0.0, 1.0]) } else { None },
            })
        })
        .collect::<Result<Vec<_>, String>>()?;

    let frame_bytes = cache.get("frame")?;
    let mut frame = decode_object_frame(frame_bytes).map_err(|e| e.to_string())?;
    let live_params = frame.parameters.clone();
    let live_defaults: HashMap<String, f32> = live_params
        .iter()
        .map(|p| (p.id.clone(), p.default))
        .collect();
    let mut added_params = Vec::new();
    let mut added_ids = HashSet::new();
    for p in &declared {
        if let Some(existing) = frame.parameters.iter().find(|e| e.id == p.id) {
            let mut cmp = existing.clone();
            cmp.name = p.name.clone();
            if &cmp != p {
                return Err(format!("Incompatible blink aftershock parameter: {}", p.id));
            }
        } else {
            added_params.push(p.clone());
            added_ids.insert(p.id.clone());
        }
    }

    let mut out_objects: Vec<(String, Vec<u8>)> = Vec::new();
    for tid in &targets {
        let Some(material) = inputs.targets.get(tid) else {
            continue;
        };
        let layer = inputs.layer_for_target(tid)?;
        let Some(lid) = mesh_of(&layer.tag, layer.role.as_deref()) else {
            continue;
        };
        let raw = inputs
            .topology
            .get(&material.layer)
            .ok_or_else(|| format!("Missing topology for {}", material.layer))?;
        let side = Side::from_str(&layer.side)?;
        let wide_prov = last_preceding(
            &preceding,
            "eye.wide",
            Some("psd2live.native.core/eye-wide"),
            tid,
        );
        let smile_prov = last_preceding(
            &preceding,
            "eye.smile",
            Some("psd2live.native.core/eye-smile"),
            tid,
        );
        let wide_vals = wide_prov
            .and_then(|p| p.get("config"))
            .and_then(|c| c.get("values"))
            .unwrap_or(&Json::Null);
        let smile_vals = smile_prov
            .and_then(|p| p.get("config"))
            .and_then(|c| c.get("values"))
            .unwrap_or(&Json::Null);

        let mut opts = EyeOptions::defaults();
        opts.aftershock = true;
        opts.softness = softness;
        opts.wide = wide_prov.is_some();
        opts.wide_lift = knob(wide_vals, "lift", 10.0, 0.0, 80.0)?;
        opts.smile = smile_prov.is_some();
        opts.smile_arc = 0.12 * knob(smile_vals, "arch", 100.0, 0.0, 200.0)?;
        opts.smile_push = knob(smile_vals, "push", 50.0, 0.0, 100.0)?;

        let motion = FittedEyeMotion {
            rigs: build_rigs(&fits, &artwork, lower, roundness, squash, &opts),
            options: opts,
        };
        let mut mesh = cache
            .get(&format!("mesh:{tid}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let (r_ord, r_op, r_mul, r_scr) = rest_channels(&mesh, &live_params, true);
        let mut base_opts = EyeOptions::defaults();
        base_opts.aftershock = true;
        base_opts.softness = softness;
        let shapes = compute_lid_shapes(
            lid,
            side,
            &layer.id,
            &raw.positions,
            material.frame,
            &motion,
            &base_opts,
            (r_ord, r_op, &r_mul, &r_scr),
        );
        if shapes.is_empty() {
            continue;
        }
        let branch = collect_deformer_branch(mesh.parent.as_deref(), cache)?;
        let lowered_carrier = mesh.parent.as_deref() != material.parent.as_deref();
        if lowered_carrier {
            let parent_ok = branch
                .first()
                .is_some_and(|d| match d {
                    Deformer::Warp { parent, .. } | Deformer::Rotation { parent, .. } => {
                        parent.as_deref() == material.parent.as_deref()
                    }
                });
            if !parent_ok {
                return Err(format!(
                    "Blink aftershock v2 cannot migrate a fitted lid carrier: {tid}"
                ));
            }
        }
        let geom = mesh
            .geometry
            .as_ref()
            .ok_or_else(|| format!("Missing mesh geometry: {tid}"))?;
        if !lowered_carrier {
            let original =
                original_positions(&raw.positions, material.parent.as_deref(), material.frame);
            if !approx_eq_slice(&geom.positions, &original, 1e-4)
                || geom.uvs != raw.uvs
                || geom.indices != raw.indices
            {
                return Err(format!(
                    "Blink aftershock v2 requires the captured lid topology and positions: {tid}"
                ));
            }
            let expected = compute_lid_or_paired_grid(
                lid,
                side,
                &layer.id,
                &raw.positions,
                material.frame,
                &motion,
            );
            if !expected_grid_matches(&mesh.offsets, &expected) {
                return Err(format!(
                    "Blink aftershock v2 cannot migrate edited or lowered lid geometry: {tid}"
                ));
            }
        } else if geom.positions.len() != raw.positions.len()
            || geom.uvs != raw.uvs
            || geom.indices != raw.indices
        {
            return Err(format!(
                "Blink aftershock v2 requires the captured lid topology and positions: {tid}"
            ));
        }

        let mapping =
            check_neutral_world(&mesh, &branch, &live_defaults, &raw.positions, &inputs, tid)?;
        let scaled_shapes = if !lowered_carrier {
            shapes
        } else {
            scale_shapes_for_lowered_carrier(
                shapes,
                &mapping,
                material.parent.as_deref(),
                material.frame,
            )
        };

        let generated = neutralized_shapes(scaled_shapes, &mesh, &live_params, true);
        mesh.shapes.extend(generated);
        out_objects.push((format!("mesh:{tid}"), encode_object_mesh(&mesh)));
    }

    let available: HashSet<String> = live_params
        .iter()
        .chain(added_params.iter())
        .map(|p| p.id.clone())
        .collect();
    let mut frame_dirty = false;
    if !added_ids.is_empty() {
        frame.parameters.extend(added_params);
        let desired: Vec<String> = declared.iter().map(|p| p.id.clone()).collect();
        let group_id = standard_folder_id(req, "ParamGroupPhysics");
        append_folder_tree(&mut frame, &group_id, folder_title, &desired, &added_ids);
        frame_dirty = true;
    }

    if config
        .get("physicsEnabled")
        .and_then(Json::as_bool)
        .unwrap_or(true)
    {
        let overrides = config
            .get("physics")
            .and_then(Json::as_obj)
            .unwrap_or(&[]);
        let sides = ["L", "R"];
        let mut settings: Vec<(String, PhysicsGroup)> = Vec::new();
        for (idx, side_code) in sides.iter().enumerate() {
            let in_param = format!("ParamEye{side_code}Open");
            let out_param = format!("ParamEye{side_code}Bounce");
            if !available.contains(&in_param) || !available.contains(&out_param) {
                continue;
            }
            let rule_id = format!("PhysicsEye{side_code}Bounce");
            let name = physics_names
                .get(idx)
                .cloned()
                .ok_or("Missing physics name")?;
            let group = if let Some(ov) = obj_get(overrides, &rule_id) {
                parse_physics_override(&output_id(req, &format!("physics:{rule_id}")), ov, &available)?
            } else {
                PhysicsGroup {
                    id: output_id(req, &format!("physics:{rule_id}")),
                    name,
                    inputs: vec![PhysicsInput {
                        parameter: in_param,
                        weight: 100.0,
                        source: 0,
                        reflect: false,
                    }],
                    outputs: vec![PhysicsOutput {
                        parameter: out_param,
                        vertex: 2,
                        scale: 1.4,
                        weight: 100.0,
                        source: 0,
                        reflect: false,
                    }],
                    segments: vec![
                        PhysicsSegment {
                            length: 1.0,
                            mobility: 0.9,
                            delay: 0.6,
                            acceleration: 1.6,
                        },
                        PhysicsSegment {
                            length: 1.2,
                            mobility: 0.85,
                            delay: 0.45,
                            acceleration: 1.8,
                        },
                    ],
                    normalization: PhysicsNormalization {
                        position_min: -1.0,
                        position_default: 0.0,
                        position_max: 1.0,
                        angle_min: -10.0,
                        angle_default: 0.0,
                        angle_max: 10.0,
                    },
                }
            };
            settings.push((rule_id, group));
        }
        for (k, _) in overrides {
            if !settings.iter().any(|(id, _)| id == k) {
                return Err("Unavailable blink aftershock physics slot".into());
            }
        }
        for (_, group) in settings {
            let compatible = frame.physics.groups.iter().any(|g| {
                let mut cmp = g.clone();
                cmp.id = group.id.clone();
                cmp.name = group.name.clone();
                cmp == group
            });
            if compatible {
                continue;
            }
            let out_params: HashSet<&str> =
                group.outputs.iter().map(|o| o.parameter.as_str()).collect();
            if frame.physics.groups.iter().any(|g| {
                g.id == group.id
                    || g.outputs
                        .iter()
                        .any(|o| out_params.contains(o.parameter.as_str()))
            }) {
                return Err(format!("Conflicting blink aftershock physics group: {}", group.id));
            }
            frame.physics.groups.push(group);
            frame_dirty = true;
        }
    }

    if frame_dirty {
        out_objects.push(("frame".into(), encode_object_frame(&frame)));
    }
    Ok(ok_objects(out_objects))
}

fn parse_physics_override(
    id: &str,
    v: &Json,
    available: &HashSet<String>,
) -> Result<PhysicsGroup, String> {
    if v.as_obj().is_none() {
        return Err("Invalid physics override".into());
    }
    let name = v
        .get("name")
        .and_then(Json::as_str)
        .ok_or("Missing physics name")?
        .to_string();
    let parse_src = |s: Option<&str>| -> u32 {
        match s {
            Some("Y") => 1,
            Some("ANGLE") => 2,
            _ => 0,
        }
    };
    let mut inputs = Vec::new();
    for iv in v.get("inputs").and_then(Json::as_arr).ok_or("inputs")? {
        if iv.as_obj().is_none() {
            return Err("input".into());
        }
        let param = iv
            .get("parameter")
            .and_then(Json::as_str)
            .ok_or("input.parameter")?
            .to_string();
        if !available.contains(&param) {
            return Err("Invalid blink aftershock physics inputs or outputs".into());
        }
        inputs.push(PhysicsInput {
            parameter: param,
            weight: iv.get("weight").and_then(Json::as_f64).unwrap_or(100.0) as f32,
            source: parse_src(iv.get("source").and_then(Json::as_str)),
            reflect: iv.get("reflect").and_then(Json::as_bool).unwrap_or(false),
        });
    }
    let mut outputs = Vec::new();
    let mut out_set = HashSet::new();
    for ov in v.get("outputs").and_then(Json::as_arr).ok_or("outputs")? {
        if ov.as_obj().is_none() {
            return Err("output".into());
        }
        let param = ov
            .get("parameter")
            .and_then(Json::as_str)
            .ok_or("output.parameter")?
            .to_string();
        if !available.contains(&param) {
            return Err("Invalid blink aftershock physics inputs or outputs".into());
        }
        out_set.insert(param.clone());
        outputs.push(PhysicsOutput {
            parameter: param,
            vertex: ov.get("vertex").and_then(Json::as_i64).unwrap_or(2) as i32,
            scale: ov.get("scale").and_then(Json::as_f64).unwrap_or(1.4) as f32,
            weight: ov.get("weight").and_then(Json::as_f64).unwrap_or(100.0) as f32,
            source: parse_src(ov.get("source").and_then(Json::as_str)),
            reflect: ov.get("reflect").and_then(Json::as_bool).unwrap_or(false),
        });
    }
    if inputs.is_empty()
        || outputs.is_empty()
        || inputs.iter().any(|i| out_set.contains(&i.parameter))
    {
        return Err("Invalid blink aftershock physics inputs or outputs".into());
    }
    let mut segments = Vec::new();
    for sv in v.get("segments").and_then(Json::as_arr).ok_or("segments")? {
        if sv.as_obj().is_none() {
            return Err("segment".into());
        }
        segments.push(PhysicsSegment {
            length: sv.get("length").and_then(Json::as_f64).ok_or("length")? as f32,
            mobility: sv.get("mobility").and_then(Json::as_f64).ok_or("mobility")? as f32,
            delay: sv.get("delay").and_then(Json::as_f64).ok_or("delay")? as f32,
            acceleration: sv
                .get("acceleration")
                .and_then(Json::as_f64)
                .ok_or("acceleration")? as f32,
        });
    }
    let no = v.get("normalization").ok_or("normalization")?;
    if no.as_obj().is_none() {
        return Err("normalization".into());
    }
    let normalization = PhysicsNormalization {
        position_min: no
            .get("positionMin")
            .and_then(Json::as_f64)
            .ok_or("positionMin")? as f32,
        position_default: no
            .get("positionDefault")
            .and_then(Json::as_f64)
            .ok_or("positionDefault")? as f32,
        position_max: no
            .get("positionMax")
            .and_then(Json::as_f64)
            .ok_or("positionMax")? as f32,
        angle_min: no
            .get("angleMin")
            .and_then(Json::as_f64)
            .ok_or("angleMin")? as f32,
        angle_default: no
            .get("angleDefault")
            .and_then(Json::as_f64)
            .ok_or("angleDefault")? as f32,
        angle_max: no
            .get("angleMax")
            .and_then(Json::as_f64)
            .ok_or("angleMax")? as f32,
    };
    Ok(PhysicsGroup {
        id: id.to_string(),
        name,
        inputs,
        outputs,
        segments,
        normalization,
    })
}

