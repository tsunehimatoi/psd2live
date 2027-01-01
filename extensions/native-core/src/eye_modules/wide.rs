//! `eye-wide` modifier handler computing residual widening geometry and opacity channels.

use super::context::{
    build_rigs, eye_wide_geometry, eye_wide_opacity, fits_and_artwork, knob, last_preceding,
    ok_objects, provider_matches_cap, run_geometry_residual, target_ids,
    validate_scaffold_and_fitted,
};
use crate::eye_rig::{decode_eye_inputs, open_param, EyeOptions, FittedEyeMotion, Side};
use crate::rig_ir::{
    decode_object_frame, decode_object_mesh, encode_object_frame, encode_object_mesh, grid_ref,
    residual_channel_grid, set_channel, ChannelValue, ObjectCache, CHANNEL_OPACITY,
};
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_eye_wide(req: &Request, cache: &ObjectCache) -> Response {
    match eye_wide_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn eye_wide_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Unsupported eye.wide version".into());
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
    let inputs = decode_eye_inputs(req, false)?;
    for tid in inputs.targets.keys() {
        if !target_set.contains(tid.as_str()) {
            return Err("Target mismatch in eye.wide inputs".into());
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
        false,
        "Missing eye widening scaffold provider",
        base_id,
        "Missing fitted eye provider",
        None,
    )?;
    if preceding
        .iter()
        .any(|p| provider_matches_cap(p, "eye.wide", Some("psd2live.native.core/eye-wide")))
    {
        return Err("Eye widening v2 cannot replace an earlier widening on the same mesh".into());
    }
    let coupled = [
        ("eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid")),
        ("eye.highlight", None),
        ("brow.blink", Some("psd2live.native.core/brow-blink")),
        ("brow.lid-coupling", Some("psd2live.native.core/brow-lid-coupling")),
        ("mouth.cheek-lid", None),
    ];
    if preceding
        .iter()
        .any(|p| coupled.iter().any(|(c, a)| provider_matches_cap(p, c, *a)))
    {
        return Err("Eye widening v2 cannot lower coupled lid, highlight or brow bindings".into());
    }
    let fitted_values = fitted
        .get("config")
        .and_then(|c| c.get("values"))
        .unwrap_or(&Json::Null);
    let wide_values = config.get("values").unwrap_or(&Json::Null);
    let lift = knob(wide_values, "lift", 10.0, 0.0, 80.0)?;
    let lower = knob(fitted_values, "lowerShare", 5.0, 0.0, 50.0)?;
    let roundness = knob(fitted_values, "roundness", 100.0, 40.0, 160.0)?;
    let squash = knob(fitted_values, "lashSquash", 60.0, 20.0, 100.0)?;

    let (fits, artwork) = fits_and_artwork(&inputs);
    if fits.is_empty()
        || inputs
            .layers
            .iter()
            .all(|l| l.tag != "EYELASH" || l.opaque_pixels <= 0)
    {
        return Ok(ok_objects(Vec::new()));
    }

    let frame_bytes = cache.get("frame")?;
    let mut frame = decode_object_frame(frame_bytes).map_err(|e| e.to_string())?;
    let openings = [open_param(Side::LEFT), open_param(Side::RIGHT)];
    let mut frame_changed = false;
    for pid in openings {
        let p = frame
            .parameters
            .iter_mut()
            .find(|p| p.id == pid)
            .ok_or_else(|| format!("Missing fitted eye opening parameter: {pid}"))?;
        if p.min != 0.0 || p.default != 1.0 || p.max < 1.0 || p.blend || p.repeat || p.keys.is_some()
        {
            return Err(format!("Incompatible eye opening parameter: {pid}"));
        }
        if p.max < 2.0 {
            p.max = 2.0;
            frame_changed = true;
        }
    }
    let live_defaults: HashMap<String, f32> = frame
        .parameters
        .iter()
        .map(|p| (p.id.clone(), p.default))
        .collect();

    let mut out_objects: Vec<(String, Vec<u8>)> = Vec::new();
    if frame_changed {
        out_objects.push(("frame".into(), encode_object_frame(&frame)));
    }

    let mut rigs_cache: HashMap<(u32, u32), FittedEyeMotion> = HashMap::new();
    for tid in &targets {
        let Some(material) = inputs.targets.get(tid) else {
            continue;
        };
        let smile_prov = last_preceding(
            &preceding,
            "eye.smile",
            Some("psd2live.native.core/eye-smile"),
            tid,
        );
        let smile_vals = smile_prov
            .and_then(|p| p.get("config"))
            .and_then(|c| c.get("values"))
            .unwrap_or(&Json::Null);
        let has_lid_fade = last_preceding(
            &preceding,
            "eye.lid-fade",
            Some("psd2live.native.core/eye-lid-fade"),
            tid,
        )
        .is_some();
        let has_squash = last_preceding(
            &preceding,
            "eye.squash",
            Some("psd2live.native.core/eye-squash"),
            tid,
        )
        .is_some();
        let smile_arc = 0.12 * knob(smile_vals, "arch", 100.0, 0.0, 200.0)?;
        let smile_push = knob(smile_vals, "push", 50.0, 0.0, 100.0)?;
        let mut prior = EyeOptions::defaults();
        prior.smile = smile_prov.is_some();
        prior.smile_arc = smile_arc;
        prior.smile_push = smile_push;
        prior.lid_fade = has_lid_fade;
        prior.squash = has_squash;
        let mut widened = prior;
        widened.wide = true;
        widened.wide_lift = lift;

        let motion = rigs_cache
            .entry((smile_arc.to_bits(), smile_push.to_bits()))
            .or_insert_with(|| FittedEyeMotion {
                rigs: build_rigs(&fits, &artwork, lower, roundness, squash, &prior),
                options: prior,
            });

        let layer = inputs.layer_for_target(tid)?;
        let raw = inputs
            .topology
            .get(&material.layer)
            .ok_or_else(|| format!("Missing topology for {}", material.layer))?;
        let mut mesh = cache
            .get(&format!("mesh:{tid}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;

        let before = eye_wide_geometry(layer, material, &raw.positions, motion, &prior, &inputs);
        let after = eye_wide_geometry(layer, material, &raw.positions, motion, &widened, &inputs);
        let opacity_before = eye_wide_opacity(layer, material, &motion.rigs, &prior);
        let opacity_after = eye_wide_opacity(layer, material, &motion.rigs, &widened);
        if before == after && opacity_before == opacity_after {
            continue;
        }

        let has_head_turn = last_preceding(&preceding, "face/fitted", None, tid).is_some()
            || last_preceding(&preceding, "face.depth-turn", None, tid).is_some();
        if has_head_turn {
            let has_head_axis = mesh
                .offsets
                .as_ref()
                .is_some_and(|g| {
                    g.axes
                        .iter()
                        .any(|a| matches!(a.parameter.as_str(), "ParamAngleX" | "ParamAngleY" | "ParamAngleZ"))
                })
                || mesh
                    .shapes
                    .iter()
                    .any(|b| matches!(b.parameter.as_str(), "ParamAngleX" | "ParamAngleY" | "ParamAngleZ"));
            if mesh.parent.as_deref() != material.parent.as_deref() || has_head_axis {
                return Err("Eye widening v2 cannot lower fitted head-turn carriers".into());
            }
        }

        let next_offsets = if before == after {
            mesh.offsets.clone()
        } else {
            let after_grid = after.as_ref().ok_or("Missing widened geometry")?;
            run_geometry_residual(
                &mesh,
                material.parent.as_deref(),
                material.frame,
                raw,
                &before,
                after_grid,
                cache,
                &live_defaults,
            )?
        };

        let mut next_channels = mesh.channels.clone();
        if opacity_before != opacity_after {
            let after_op = opacity_after.as_ref().ok_or("Missing widened opacity")?;
            let actual = grid_ref(&mesh.channels, CHANNEL_OPACITY).cloned();
            let merged_op = if actual == opacity_before && (mesh.opacity - material.opacity).abs() <= 1e-6 {
                after_op.clone()
            } else {
                residual_channel_grid(
                    &live_defaults,
                    actual.as_ref(),
                    &ChannelValue::Scalar(mesh.opacity),
                    opacity_before.as_ref(),
                    &ChannelValue::Scalar(material.opacity),
                    Some(after_op),
                    &ChannelValue::Scalar(material.opacity),
                )
            };
            set_channel(&mut next_channels, CHANNEL_OPACITY, Some(merged_op));
        }

        if next_offsets != mesh.offsets || next_channels != mesh.channels {
            mesh.offsets = next_offsets;
            mesh.channels = next_channels;
            out_objects.push((format!("mesh:{tid}"), encode_object_mesh(&mesh)));
        }
    }

    Ok(ok_objects(out_objects))
}

