//! `eye-emotion` modifier handler layering eye emotion blend shapes and residual geometry.

use super::context::{
    append_folder_tree, apply_preceding_eye_options, build_rigs, check_target_inputs,
    collect_added_parameters, compute_lid_shapes, decode_mesh, defaults_map, fitted_eye_knobs,
    fits_and_artwork, has_preceding_cap, knob, ok_objects, parse_eye_targets_and_config,
    rest_channels, shapes_match, validate_captured_lid_mesh, validate_scaffold_and_fitted,
};
use crate::eye_rig::{
    decode_eye_inputs, form_param, mesh_of, squint_param, EyeOptions, FittedEyeMotion, Side,
};
use crate::rig_ir::{
    decode_object_frame, encode_object_frame, encode_object_mesh, ObjectCache, Parameter,
};
use crate::standard_folder_id;
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::HashSet;

pub fn handle_eye_emotion(req: &Request, cache: &ObjectCache) -> Response {
    match eye_emotion_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn eye_emotion_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    let (targets, config, scaffold, scaffold_id, base_id) =
        parse_eye_targets_and_config(req, "eye.emotion", "Missing base")?;
    let target_set: HashSet<&str> = targets.iter().map(String::as_str).collect();
    let inputs = decode_eye_inputs(req, true)?;
    check_target_inputs(&inputs, &target_set, "Target mismatch in eye.emotion inputs")?;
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
    if has_preceding_cap(
        &preceding,
        &[("eye.emotion", Some("psd2live.native.core/eye-emotion"))],
    ) {
        return Err("Eye emotion v2 cannot replace an earlier emotion on the same mesh".into());
    }
    let coupled = [
        ("eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid")),
        ("brow.lid-coupling", Some("psd2live.native.core/brow-lid-coupling")),
        ("mouth.cheek-lid", None),
    ];
    if has_preceding_cap(&preceding, &coupled) {
        return Err("Eye emotion v2 cannot compose with preceding coupled lid bindings".into());
    }

    let (fits, artwork) = fits_and_artwork(&inputs);
    if fits.is_empty() || inputs.layers.iter().all(|l| l.tag != "EYELASH") {
        return Ok(ok_objects(Vec::new()));
    }
    let (lower, roundness, squash) = fitted_eye_knobs(fitted)?;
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
    let live_defaults = defaults_map(&live_params);
    let (added_params, added_ids) =
        collect_added_parameters(&frame, declared.iter().cloned(), "eye emotion")?;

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
        let mut lid_opts = EyeOptions::defaults();
        lid_opts.emotion = true;
        lid_opts.emotion_strength = strength;
        apply_preceding_eye_options(&mut lid_opts, &preceding, tid, false, true)?;

        let motion = FittedEyeMotion {
            rigs: build_rigs(&fits, &artwork, lower, roundness, squash, &lid_opts),
            options: lid_opts,
        };
        let mut mesh = decode_mesh(cache, tid)?;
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
        validate_captured_lid_mesh(
            &mesh,
            material.parent.as_deref(),
            material.frame,
            raw,
            lid,
            side,
            &layer.id,
            &motion,
            cache,
            &live_defaults,
            &inputs,
            tid,
            "Eye emotion v2",
            false,
        )?;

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

