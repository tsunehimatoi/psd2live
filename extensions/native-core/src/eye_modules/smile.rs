//! `eye-smile` modifier handler applying smiling eyelid blend shapes and opacity channels.

use super::context::{
    append_folder_tree, build_rigs, compute_lid_or_paired_grid, fits_and_artwork, is_zero_offsets,
    knob, last_preceding, ok_objects, original_positions, provider_matches_cap,
    run_geometry_residual, target_ids, validate_scaffold_and_fitted,
};
use crate::eye_rig::{
    closed_line_grid, decode_eye_inputs, mesh_of, smile_param, EyeOptions, FittedEyeMotion, Side,
};
use crate::rig_ir::{
    decode_object_frame, decode_object_mesh, encode_object_frame, encode_object_mesh, KeyGrid,
    ObjectCache, Parameter,
};
use crate::standard_folder_id;
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_eye_smile(req: &Request, cache: &ObjectCache) -> Response {
    match eye_smile_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn eye_smile_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Unsupported eye.smile version".into());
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
            return Err("Target mismatch in eye.smile inputs".into());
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
        "Eye smile v2 requires a version 2 source scaffold",
        base_id,
        "Missing fitted eye provider",
        Some("Eye smile v2 requires fitted eyes v1..v4"),
    )?;
    if preceding
        .iter()
        .any(|p| provider_matches_cap(p, "eye.smile", Some("psd2live.native.core/eye-smile")))
    {
        return Err("Eye smile v2 cannot replace an earlier smile on the same mesh".into());
    }
    let coupled = [
        ("eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid")),
        ("eye.emotion", Some("psd2live.native.core/eye-emotion")),
        ("eye.aftershock", Some("psd2live.native.core/eye-aftershock")),
        ("brow.blink", Some("psd2live.native.core/brow-blink")),
        ("brow.lid-coupling", Some("psd2live.native.core/brow-lid-coupling")),
        ("mouth.cheek-lid", None),
    ];
    if preceding
        .iter()
        .any(|p| coupled.iter().any(|(c, a)| provider_matches_cap(p, c, *a)))
    {
        return Err("Eye smile v2 cannot lower preceding coupled lid or brow bindings".into());
    }

    let fitted_values = fitted
        .get("config")
        .and_then(|c| c.get("values"))
        .unwrap_or(&Json::Null);
    let lower = knob(fitted_values, "lowerShare", 5.0, 0.0, 50.0)?;
    let roundness = knob(fitted_values, "roundness", 100.0, 40.0, 160.0)?;
    let lash_squash = knob(fitted_values, "lashSquash", 60.0, 20.0, 100.0)?;
    let smile_values = config.get("values").unwrap_or(&Json::Null);
    let arch = 0.12 * knob(smile_values, "arch", 100.0, 0.0, 200.0)?;
    let push = knob(smile_values, "push", 50.0, 0.0, 100.0)?;

    let (fits, artwork) = fits_and_artwork(&inputs);
    if fits.is_empty() || inputs.layers.iter().all(|l| l.tag != "EYELASH") {
        return Ok(ok_objects(Vec::new()));
    }

    let declared: Vec<Parameter> = [Side::LEFT, Side::RIGHT]
        .into_iter()
        .map(|s| {
            let id = smile_param(s).to_string();
            let name = inputs
                .parameter_names
                .get(&id)
                .cloned()
                .ok_or_else(|| format!("Missing parameter name for {id}"))?;
            Ok(Parameter {
                id,
                name,
                min: 0.0,
                max: 1.0,
                default: 0.0,
                blend: false,
                repeat: false,
                keys: None,
            })
        })
        .collect::<Result<Vec<_>, String>>()?;

    let frame_bytes = cache.get("frame")?;
    let mut frame = decode_object_frame(frame_bytes).map_err(|e| e.to_string())?;
    let mut added_params = Vec::new();
    let mut added_ids = HashSet::new();
    for p in &declared {
        if let Some(existing) = frame.parameters.iter().find(|e| e.id == p.id) {
            let mut cmp = existing.clone();
            cmp.name = p.name.clone();
            if &cmp != p {
                return Err(format!("Incompatible eye smile parameter: {}", p.id));
            }
        } else {
            added_params.push(p.clone());
            added_ids.insert(p.id.clone());
        }
    }
    frame.parameters.extend(added_params.iter().cloned());
    let live_defaults: HashMap<String, f32> = frame
        .parameters
        .iter()
        .map(|p| (p.id.clone(), p.default))
        .collect();

    let mut out_objects: Vec<(String, Vec<u8>)> = Vec::new();
    let mut motions: HashMap<(bool, u32, bool, u32, u32), FittedEyeMotion> = HashMap::new();

    for tid in &targets {
        let Some(material) = inputs.targets.get(tid) else {
            continue;
        };
        let layer = inputs.layer_for_target(tid)?;
        let side = Side::from_str(&layer.side)?;
        let wide_prov = last_preceding(
            &preceding,
            "eye.wide",
            Some("psd2live.native.core/eye-wide"),
            tid,
        );
        let wide_vals = wide_prov
            .and_then(|p| p.get("config"))
            .and_then(|c| c.get("values"))
            .unwrap_or(&Json::Null);
        let mut opts = EyeOptions::defaults();
        opts.wide = wide_prov.is_some();
        opts.wide_lift = knob(wide_vals, "lift", 10.0, 0.0, 80.0)?;
        let mut smile_opts = opts;
        smile_opts.smile = true;
        smile_opts.smile_arc = arch;
        smile_opts.smile_push = push;

        let raw = inputs
            .topology
            .get(&material.layer)
            .ok_or_else(|| format!("Missing topology for {}", material.layer))?;
        let lid = mesh_of(&layer.tag, layer.role.as_deref());

        let mut compute_grid = |o: EyeOptions| -> Option<KeyGrid<Vec<f32>>> {
            let key = (
                o.wide,
                o.wide_lift.to_bits(),
                o.smile,
                o.smile_arc.to_bits(),
                o.smile_push.to_bits(),
            );
            let m = motions.entry(key).or_insert_with(|| FittedEyeMotion {
                rigs: build_rigs(&fits, &artwork, lower, roundness, lash_squash, &o),
                options: o,
            });
            if let Some(lid) = lid {
                compute_lid_or_paired_grid(lid, side, &layer.id, &raw.positions, material.frame, m)
            } else if layer.tag == "EYE_CLOSE" {
                m.rigs
                    .get(&side)
                    .and_then(|eye| closed_line_grid(side, &raw.positions, material.frame, eye, &m.options))
            } else {
                None
            }
        };

        let after_opt = compute_grid(smile_opts);
        let Some(after_grid) = after_opt else {
            continue;
        };
        let before_grid = compute_grid(opts);

        let mut mesh = cache
            .get(&format!("mesh:{tid}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        if mesh.parent.as_deref() != material.parent.as_deref() {
            return Err(format!("Eye smile v2 cannot migrate a fitted lid carrier: {tid}"));
        }
        let geom = mesh
            .geometry
            .as_ref()
            .ok_or_else(|| format!("Missing mesh geometry: {tid}"))?;
        if geom.uvs != raw.uvs || geom.indices != raw.indices {
            return Err(format!("Eye smile v2 requires the captured lid topology: {tid}"));
        }
        let original = original_positions(&raw.positions, material.parent.as_deref(), material.frame);
        let unchanged = if let Some(b) = &before_grid {
            mesh.offsets.as_ref() == Some(b)
        } else {
            is_zero_offsets(&mesh.offsets)
        };
        let next_offsets = if geom.positions == original && unchanged && mesh.shapes.is_empty() {
            Some(after_grid)
        } else {
            run_geometry_residual(
                &mesh,
                material.parent.as_deref(),
                material.frame,
                raw,
                &before_grid,
                &after_grid,
                cache,
                &live_defaults,
            )?
        };
        if next_offsets != mesh.offsets {
            mesh.offsets = next_offsets;
            out_objects.push((format!("mesh:{tid}"), encode_object_mesh(&mesh)));
        }
    }

    if !added_ids.is_empty() {
        let folder_name = inputs
            .folder_name
            .clone()
            .ok_or("Missing folderName in eye smile inputs")?;
        let desired_order: Vec<String> = [
            "ParamEyeLOpen",
            "ParamEyeROpen",
            "ParamEyeBallX",
            "ParamEyeBallY",
            "ParamEyeBallForm",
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

