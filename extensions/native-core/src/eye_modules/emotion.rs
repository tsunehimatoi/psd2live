//! `eye-emotion` modifier handler layering eye emotion blend shapes and residual geometry.

use super::context::{
    append_folder_tree, approx_eq_slice, build_rigs, check_neutral_world,
    compute_lid_or_paired_grid, compute_lid_shapes, expected_grid_matches, fits_and_artwork, knob,
    last_preceding, ok_objects, original_positions, provider_matches_cap, rest_channels,
    shapes_match, target_ids, validate_scaffold_and_fitted,
};
use crate::eye_rig::{
    decode_eye_inputs, form_param, mesh_of, squint_param, EyeOptions, FittedEyeMotion, Side,
};
use crate::rig_ir::{
    decode_object_frame, decode_object_mesh, encode_object_frame, encode_object_mesh, ObjectCache,
    Parameter,
};
use crate::space::collect_deformer_branch;
use crate::standard_folder_id;
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_eye_emotion(req: &Request, cache: &ObjectCache) -> Response {
    match eye_emotion_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn eye_emotion_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Unsupported eye.emotion version".into());
    }
    let targets = target_ids(req)?;
    let target_set: HashSet<&str> = targets.iter().map(String::as_str).collect();
    let config = req.config();
    let scaffold = config.get("scaffold").ok_or("Missing scaffold")?;
    let scaffold_id = scaffold.as_str().ok_or("Invalid scaffold")?;
    let base_id = config
        .get("base")
        .and_then(Json::as_str)
        .ok_or("Missing base")?;
    let inputs = decode_eye_inputs(req, true)?;
    for tid in inputs.targets.keys() {
        if !target_set.contains(tid.as_str()) {
            return Err("Target mismatch in eye.emotion inputs".into());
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
        "Eye emotion v2 requires a version 2 source scaffold",
        base_id,
        "Missing fitted eye provider",
        Some("Eye emotion v2 requires fitted eyes v1..v4"),
    )?;
    if preceding
        .iter()
        .any(|p| provider_matches_cap(p, "eye.emotion", Some("psd2live.native.core/eye-emotion")))
    {
        return Err("Eye emotion v2 cannot replace an earlier emotion on the same mesh".into());
    }
    let coupled = [
        ("eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid")),
        ("brow.lid-coupling", Some("psd2live.native.core/brow-lid-coupling")),
        ("mouth.cheek-lid", None),
    ];
    if preceding
        .iter()
        .any(|p| coupled.iter().any(|(c, a)| provider_matches_cap(p, c, *a)))
    {
        return Err("Eye emotion v2 cannot compose with preceding coupled lid bindings".into());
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
    let strength = knob(config.get("values").unwrap_or(&Json::Null), "strength", 100.0, 0.0, 200.0)?;

    let mut declared = Vec::with_capacity(4);
    for (kind, min) in [("Form", -1.0f32), ("Squint", 0.0f32)] {
        for side in [Side::LEFT, Side::RIGHT] {
            let id = if kind == "Form" {
                form_param(side).to_string()
            } else {
                squint_param(side).to_string()
            };
            let name = inputs
                .parameter_names
                .get(&id)
                .cloned()
                .ok_or_else(|| format!("Missing parameter name for {id}"))?;
            let blend = fits.contains_key(&side);
            let keys = if !blend {
                None
            } else if min < 0.0 {
                Some(vec![min, 0.0, 1.0])
            } else {
                Some(vec![0.0, 1.0])
            };
            declared.push(Parameter {
                id,
                name,
                min,
                max: 1.0,
                default: 0.0,
                blend,
                repeat: false,
                keys,
            });
        }
    }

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
                return Err(format!("Incompatible eye emotion parameter: {}", p.id));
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
        let aftershock_prov = last_preceding(
            &preceding,
            "eye.aftershock",
            Some("psd2live.native.core/eye-aftershock"),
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
        let aftershock_vals = aftershock_prov
            .and_then(|p| p.get("config"))
            .and_then(|c| c.get("values"))
            .unwrap_or(&Json::Null);

        let mut lid_opts = EyeOptions::defaults();
        lid_opts.emotion = true;
        lid_opts.emotion_strength = strength;
        lid_opts.aftershock = aftershock_prov.is_some();
        lid_opts.softness = knob(aftershock_vals, "softness", 100.0, 0.0, 200.0)?;
        lid_opts.wide = wide_prov.is_some();
        lid_opts.wide_lift = knob(wide_vals, "lift", 10.0, 0.0, 80.0)?;
        lid_opts.smile = smile_prov.is_some();
        lid_opts.smile_arc = 0.12 * knob(smile_vals, "arch", 100.0, 0.0, 200.0)?;
        lid_opts.smile_push = knob(smile_vals, "push", 50.0, 0.0, 100.0)?;

        let motion = FittedEyeMotion {
            rigs: build_rigs(&fits, &artwork, lower, roundness, squash, &lid_opts),
            options: lid_opts,
        };
        let mut mesh = cache
            .get(&format!("mesh:{tid}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let (r_ord, r_op, r_mul, r_scr) = rest_channels(&mesh, &live_params, true);
        let bindings = compute_lid_shapes(
            lid,
            side,
            &layer.id,
            &raw.positions,
            material.frame,
            &motion,
            &lid_opts,
            (r_ord, r_op, &r_mul, &r_scr),
        );
        if bindings.is_empty() {
            continue;
        }
        if mesh.parent.as_deref() != material.parent.as_deref() {
            return Err(format!("Eye emotion v2 cannot migrate a fitted lid carrier: {tid}"));
        }
        let geom = mesh
            .geometry
            .as_ref()
            .ok_or_else(|| format!("Missing mesh geometry: {tid}"))?;
        let original = original_positions(&raw.positions, material.parent.as_deref(), material.frame);
        if !approx_eq_slice(&geom.positions, &original, 1e-4)
            || geom.uvs != raw.uvs
            || geom.indices != raw.indices
        {
            return Err(format!(
                "Eye emotion v2 requires the captured lid topology and positions: {tid}"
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
                "Eye emotion v2 cannot migrate edited or lowered lid geometry: {tid}"
            ));
        }

        let branch = collect_deformer_branch(mesh.parent.as_deref(), cache)?;
        check_neutral_world(&mesh, &branch, &live_defaults, &raw.positions, &inputs, tid)?;

        let mut no_emo_opts = lid_opts;
        no_emo_opts.emotion = false;
        let prev_shapes = compute_lid_shapes(
            lid,
            side,
            &layer.id,
            &raw.positions,
            material.frame,
            &motion,
            &no_emo_opts,
            (r_ord, r_op, &r_mul, &r_scr),
        );
        if !shapes_match(&prev_shapes, &mesh.shapes) {
            return Err(format!(
                "Eye emotion v2 cannot migrate edited or lowered lid shapes: {tid}"
            ));
        }

        mesh.shapes = bindings;
        out_objects.push((format!("mesh:{tid}"), encode_object_mesh(&mesh)));
    }

    if !added_ids.is_empty() {
        frame.parameters.extend(added_params);
        let folder_name = inputs
            .folder_name
            .clone()
            .ok_or("Missing folderName in eye emotion inputs")?;
        let desired_order: Vec<String> = [
            "ParamEyeLOpen",
            "ParamEyeROpen",
            "ParamEyeBallX",
            "ParamEyeBallY",
            "ParamEyeBallForm",
            "ParamEyeLSmile",
            "ParamEyeRSmile",
        ]
        .into_iter()
        .map(String::from)
        .chain(declared.iter().map(|p| p.id.clone()))
        .collect();
        let group_id = standard_folder_id(req, "ParamGroupEyes");
        append_folder_tree(&mut frame, &group_id, &folder_name, &desired_order, &added_ids);
        out_objects.push(("frame".into(), encode_object_frame(&frame)));
    }

    Ok(ok_objects(out_objects))
}

