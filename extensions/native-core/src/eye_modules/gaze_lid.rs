//! `eye-gaze-lid` modifier handler coupling eyeball gaze motion to eyelid deformation.

use super::context::{
    append_folder_tree, approx_eq_slice, build_rigs, check_neutral_world,
    compute_lid_or_paired_grid, compute_lid_shapes, expected_grid_matches, fits_and_artwork, knob,
    last_preceding, obj_get, ok_objects, original_positions, provider_matches_cap, rest_channels,
    shapes_match, target_ids, validate_scaffold_and_fitted,
};
use crate::eye_rig::{decode_eye_inputs_from, mesh_of, EyeOptions, FittedEyeMotion, Side};
use crate::lowering;
use crate::rig_ir::{
    decode_object_deformer, decode_object_frame, decode_object_mesh, encode_object_deformer,
    encode_object_frame, encode_object_mesh, BlendBinding, Deformer, LatticeShape, Mesh,
    ObjectCache, Parameter, ParameterLink, Rgb, RigIR,
};
use crate::space::collect_deformer_branch;
use crate::{output_id, standard_folder_id};
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_eye_gaze_lid(req: &Request, cache: &ObjectCache) -> Response {
    match eye_gaze_lid_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn eye_gaze_lid_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Unsupported eye.gaze-lid version".into());
    }
    let ctx = req.context_values().ok_or("Missing eye.gaze-lid context")?;
    if ctx.get("schema").and_then(Json::as_str) != Some("eye-gaze-lid/1") {
        return Err("Unsupported lid gaze input schema".into());
    }
    let source_ctx = ctx.get("source").ok_or("Missing source context")?;
    let carriers_obj = ctx
        .get("carriers")
        .and_then(Json::as_obj)
        .ok_or("Missing carriers")?;
    let shape_name = ctx
        .get("shapeName")
        .and_then(Json::as_str)
        .ok_or("Missing shapeName")?;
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
            return Err("Target mismatch in eye.gaze-lid inputs".into());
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
        "Lid gaze v2 requires a version 2 source scaffold",
        base_id,
        "Missing fitted eye provider",
        Some("Lid gaze v2 requires fitted eyes v1..v4"),
    )?;
    if preceding
        .iter()
        .any(|p| provider_matches_cap(p, "eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid")))
    {
        return Err("Lid gaze v2 cannot replace an earlier gaze binding on the same mesh".into());
    }
    let coupled = [
        ("eye.aftershock", Some("psd2live.native.core/eye-aftershock")),
        ("brow.lid-coupling", Some("psd2live.native.core/brow-lid-coupling")),
        ("mouth.cheek-lid", None),
    ];
    if preceding
        .iter()
        .any(|p| coupled.iter().any(|(c, a)| provider_matches_cap(p, c, *a)))
    {
        return Err("Lid gaze v2 cannot compose with preceding coupled lid bindings".into());
    }

    let (fits, artwork) = fits_and_artwork(&inputs);
    if fits.is_empty() || inputs.layers.iter().all(|l| l.tag != "EYELASH") {
        return Ok(ok_objects(Vec::new()));
    }
    let fitted_cfg = fitted.get("config").unwrap_or(&Json::Null);
    let fitted_values = fitted_cfg.get("values").unwrap_or(&Json::Null);
    let lower = knob(fitted_values, "lowerShare", 5.0, 0.0, 50.0)?;
    let roundness = knob(fitted_values, "roundness", 100.0, 40.0, 160.0)?;
    let squash = knob(fitted_values, "lashSquash", 60.0, 20.0, 100.0)?;
    let follow = knob(
        config.get("values").unwrap_or(&Json::Null),
        "follow",
        100.0,
        0.0,
        200.0,
    )?;

    let declared: Vec<Parameter> = ["LX", "LY", "RX", "RY"]
        .into_iter()
        .map(|s| {
            let id = format!("ParamEyeBall{s}");
            let name = inputs
                .parameter_names
                .get(&id)
                .cloned()
                .ok_or_else(|| format!("Missing parameter name for {id}"))?;
            Ok(Parameter {
                id,
                name,
                min: -1.0,
                max: 1.0,
                default: 0.0,
                blend: false,
                repeat: false,
                keys: None,
            })
        })
        .collect::<Result<Vec<_>, String>>()?;
    let declared_ids: HashSet<String> = declared.iter().map(|p| p.id.clone()).collect();

    let frame_bytes = cache.get("frame")?;
    let mut frame = decode_object_frame(frame_bytes).map_err(|e| e.to_string())?;
    let live_params = frame.parameters.clone();
    let live_defaults: HashMap<String, f32> = live_params
        .iter()
        .map(|p| (p.id.clone(), p.default))
        .collect();

    let mut lids: Vec<(Mesh, Mesh)> = Vec::new();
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
        let wide_prov = last_preceding(&preceding, "eye.wide", Some("psd2live.native.core/eye-wide"), tid);
        let smile_prov = last_preceding(&preceding, "eye.smile", Some("psd2live.native.core/eye-smile"), tid);
        let emo_prov = last_preceding(&preceding, "eye.emotion", Some("psd2live.native.core/eye-emotion"), tid);
        let wide_vals = wide_prov.and_then(|p| p.get("config")).and_then(|c| c.get("values")).unwrap_or(&Json::Null);
        let smile_vals = smile_prov.and_then(|p| p.get("config")).and_then(|c| c.get("values")).unwrap_or(&Json::Null);
        let emo_vals = emo_prov.and_then(|p| p.get("config")).and_then(|c| c.get("values")).unwrap_or(&Json::Null);

        let mut lid_opts = EyeOptions::defaults();
        lid_opts.gaze = true;
        lid_opts.gaze_follow = follow;
        lid_opts.emotion = emo_prov.is_some();
        lid_opts.emotion_strength = knob(emo_vals, "strength", 100.0, 0.0, 200.0)?;
        lid_opts.wide = wide_prov.is_some();
        lid_opts.wide_lift = knob(wide_vals, "lift", 10.0, 0.0, 80.0)?;
        lid_opts.smile = smile_prov.is_some();
        lid_opts.smile_arc = 0.12 * knob(smile_vals, "arch", 100.0, 0.0, 200.0)?;
        lid_opts.smile_push = knob(smile_vals, "push", 50.0, 0.0, 100.0)?;

        let motion = FittedEyeMotion {
            rigs: build_rigs(&fits, &artwork, lower, roundness, squash, &lid_opts),
            options: lid_opts,
        };
        let mesh = cache
            .get(&format!("mesh:{tid}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let (r_ord, r_op, r_mul, r_scr) = rest_channels(&mesh, &live_params, true);
        let gaze = compute_lid_shapes(
            lid,
            side,
            &layer.id,
            &raw.positions,
            material.frame,
            &motion,
            &lid_opts,
            (r_ord, r_op, &r_mul, &r_scr),
        );
        if gaze.is_empty() {
            continue;
        }
        if mesh.parent.as_deref() != material.parent.as_deref() {
            return Err(format!("Lid gaze v2 cannot migrate a fitted lid carrier: {tid}"));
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
                "Lid gaze v2 requires the captured lid topology and positions: {tid}"
            ));
        }
        let expected = compute_lid_or_paired_grid(lid, side, &layer.id, &raw.positions, material.frame, &motion);
        if !expected_grid_matches(&mesh.offsets, &expected) {
            return Err(format!(
                "Lid gaze v2 cannot migrate edited or lowered lid geometry: {tid}"
            ));
        }
        let branch = collect_deformer_branch(mesh.parent.as_deref(), cache)?;
        check_neutral_world(&mesh, &branch, &live_defaults, &raw.positions, &inputs, tid)?;
        let mut no_gaze_opts = lid_opts;
        no_gaze_opts.gaze = false;
        let prev_shapes = compute_lid_shapes(
            lid,
            side,
            &layer.id,
            &raw.positions,
            material.frame,
            &motion,
            &no_gaze_opts,
            (r_ord, r_op, &r_mul, &r_scr),
        );
        if !shapes_match(&prev_shapes, &mesh.shapes) {
            return Err(format!(
                "Lid gaze v2 cannot migrate edited or lowered lid shapes: {tid}"
            ));
        }
        let mut next_mesh = mesh.clone();
        next_mesh.shapes = gaze;
        lids.push((mesh, next_mesh));
    }

    let mut frame_dirty = false;
    for s in ["L", "R"] {
        let link = ParameterLink {
            horizontal: format!("ParamEyeBall{s}X"),
            vertical: format!("ParamEyeBall{s}Y"),
        };
        if frame.parameter_links.iter().any(|l| {
            l != &link
                && (l.horizontal == link.horizontal
                    || l.horizontal == link.vertical
                    || l.vertical == link.horizontal
                    || l.vertical == link.vertical)
        }) {
            return Err(format!(
                "Incompatible gaze parameter link for {} and {}",
                link.horizontal, link.vertical
            ));
        }
        if !frame.parameter_links.contains(&link) {
            frame.parameter_links.push(link);
            frame_dirty = true;
        }
    }

    let tuning = fitted_cfg.get("tuning").unwrap_or(&Json::Null);
    let gaze_x = tuning.get("gazeX").and_then(Json::as_f64).unwrap_or(10.0) as f32;
    let gaze_y = tuning.get("gazeY").and_then(Json::as_f64).unwrap_or(8.5) as f32;
    if !(0.0..=30.0).contains(&gaze_x) || !(0.0..=30.0).contains(&gaze_y) {
        return Err("Invalid iris gaze tuning".into());
    }
    let iris_points = |gx: f32, gy: f32| -> Vec<f32> {
        (0..18)
            .map(|idx| {
                let v = idx / 2;
                if idx % 2 == 0 {
                    (v % 3) as f32 / 2.0 + gx * gaze_x / 100.0
                } else {
                    (v / 3) as f32 / 2.0 - gy * gaze_y / 100.0
                }
            })
            .collect()
    };

    let mut seen_branch_ids = HashSet::new();
    let mut carrier_updates: HashMap<String, Deformer> = HashMap::new();
    for tid in &targets {
        let m = cache
            .get(&format!("mesh:{tid}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let branch = collect_deformer_branch(m.parent.as_deref(), cache)?;
        for carrier in branch {
            let cid = match &carrier {
                Deformer::Warp { id, .. } | Deformer::Rotation { id, .. } => id.clone(),
            };
            if !seen_branch_ids.insert(cid.clone()) {
                continue;
            }
            let Some(side_str) = obj_get(carriers_obj, &cid).and_then(Json::as_str) else {
                continue;
            };
            if side_str == "Both" {
                continue;
            }
            if side_str != "L" && side_str != "R" {
                return Err(format!("Invalid carrier side: {side_str}"));
            }
            let Deformer::Warp {
                id,
                name,
                parent,
                part,
                rows,
                columns,
                bilinear,
                lattice,
                channels,
                opacity,
                multiply,
                screen,
                selectable,
                visible,
                enabled,
                shapes,
            } = carrier
            else {
                return Err("Expected Warp carrier for independent gaze".into());
            };
            let keys = vec![-1.0, 0.0, 1.0];
            let valid_lattice = lattice.as_ref().is_some_and(|l| {
                l.axes.len() == 2
                    && l.axes[0].parameter == "ParamEyeBallX"
                    && l.axes[0].keys == keys
                    && l.axes[1].parameter == "ParamEyeBallY"
                    && l.axes[1].keys == keys
                    && l.cells.len() == 9
                    && l.cells.iter().all(|c| {
                        c.coordinate.len() == 2
                            && c.coordinate.iter().all(|&idx| (0..3).contains(&idx))
                            && c.form
                                == iris_points(
                                    keys[c.coordinate[0] as usize],
                                    keys[c.coordinate[1] as usize],
                                )
                    })
            });
            if rows != 2 || columns != 2 || !bilinear || !shapes.is_empty() || !valid_lattice {
                return Err(format!(
                    "Lid gaze v2 requires the fitted iris gaze lattice: {id}"
                ));
            }
            let new_shapes: Vec<BlendBinding<LatticeShape>> = ["X", "Y"]
                .into_iter()
                .map(|axis| BlendBinding {
                    parameter: format!("ParamEyeBall{side_str}{axis}"),
                    keys: keys.clone(),
                    neutral_index: 1,
                    limits: Vec::new(),
                    shapes: keys
                        .iter()
                        .map(|&v| {
                            if v == 0.0 {
                                None
                            } else {
                                Some(LatticeShape {
                                    points: iris_points(
                                        if axis == "X" { v } else { 0.0 },
                                        if axis == "Y" { v } else { 0.0 },
                                    ),
                                    opacity: 1.0,
                                    multiply: Rgb {
                                        r: 1.0,
                                        g: 1.0,
                                        b: 1.0,
                                    },
                                    screen: Rgb {
                                        r: 1.0,
                                        g: 1.0,
                                        b: 1.0,
                                    },
                                })
                            }
                        })
                        .collect(),
                })
                .collect();
            carrier_updates.insert(
                cid,
                Deformer::Warp {
                    id,
                    name,
                    parent,
                    part,
                    rows,
                    columns,
                    bilinear,
                    lattice,
                    channels,
                    opacity,
                    multiply,
                    screen,
                    selectable,
                    visible,
                    enabled,
                    shapes: new_shapes,
                },
            );
        }
    }

    let mut context_deformer_ids: Vec<String> = Vec::new();
    let mut seen_ctx_def = HashSet::new();
    for (k, _) in carriers_obj {
        if seen_ctx_def.insert(k.clone()) && cache.get(&format!("deformer:{k}")).is_ok() {
            context_deformer_ids.push(k.clone());
        }
    }
    for (m, _) in &lids {
        if let Some(pid) = &m.parent {
            if seen_ctx_def.insert(pid.clone()) && cache.get(&format!("deformer:{pid}")).is_ok() {
                context_deformer_ids.push(pid.clone());
            }
        }
    }
    let mut context_deformers = Vec::with_capacity(context_deformer_ids.len());
    for cid in &context_deformer_ids {
        if let Some(updated) = carrier_updates.get(cid) {
            context_deformers.push(updated.clone());
        } else {
            let d = cache
                .get(&format!("deformer:{cid}"))
                .and_then(|b| decode_object_deformer(b).map_err(|e| e.to_string()))?;
            context_deformers.push(d);
        }
    }

    let mut lowering_params: Vec<Parameter> = live_params
        .iter()
        .filter(|p| !declared_ids.contains(&p.id))
        .cloned()
        .collect();
    lowering_params.extend(declared.iter().cloned());

    let mut model = RigIR::default();
    model.canvas = frame.canvas.clone();
    model.parameters = lowering_params;
    model.deformers = context_deformers;
    model.meshes = lids.iter().map(|(_, next)| next.clone()).collect();

    let lowered = lowering::lawful(&model, |_, name| shape_name.replace("{meshName}", name));
    let new_carriers = &lowered.deformers[context_deformer_ids.len()..];
    let mut remap: HashMap<String, String> = HashMap::new();
    for c in new_carriers {
        let orig_id = match c {
            Deformer::Warp { id, .. } | Deformer::Rotation { id, .. } => id.as_str(),
        };
        remap.insert(
            orig_id.to_string(),
            output_id(req, &format!("shared/deformer:{orig_id}")),
        );
    }

    let mut out_objects: Vec<(String, Vec<u8>)> = Vec::new();
    for (_, updated_carrier) in carrier_updates {
        let cid = match &updated_carrier {
            Deformer::Warp { id, .. } | Deformer::Rotation { id, .. } => id.clone(),
        };
        out_objects.push((format!("deformer:{cid}"), encode_object_deformer(&updated_carrier)));
    }
    for c in new_carriers {
        let mut remapped = c.clone();
        match &mut remapped {
            Deformer::Warp { id, parent, .. } | Deformer::Rotation { id, parent, .. } => {
                *id = remap[id.as_str()].clone();
                if let Some(p) = parent {
                    if let Some(np) = remap.get(p.as_str()) {
                        *p = np.clone();
                    }
                }
            }
        }
        let cid = match &remapped {
            Deformer::Warp { id, .. } | Deformer::Rotation { id, .. } => id.clone(),
        };
        out_objects.push((format!("deformer:{cid}"), encode_object_deformer(&remapped)));
    }

    for ((before, _), mut after) in lids.into_iter().zip(lowered.meshes.into_iter()) {
        if let Some(p) = &mut after.parent {
            if let Some(np) = remap.get(p.as_str()) {
                *p = np.clone();
            }
        }
        if after != before {
            out_objects.push((format!("mesh:{}", before.id), encode_object_mesh(&after)));
        }
    }

    let mut added_params = Vec::new();
    let mut added_ids = HashSet::new();
    for p in lowered.parameters {
        if !declared_ids.contains(&p.id) {
            continue;
        }
        if let Some(existing) = frame.parameters.iter().find(|e| e.id == p.id) {
            let mut cmp = existing.clone();
            cmp.name = p.name.clone();
            if cmp != p {
                return Err(format!("Incompatible lid gaze parameter: {}", p.id));
            }
        } else {
            added_ids.insert(p.id.clone());
            added_params.push(p);
        }
    }

    if !added_ids.is_empty() {
        frame.parameters.extend(added_params);
        let folder_name = inputs
            .folder_name
            .clone()
            .ok_or("Missing folderName in eye gaze inputs")?;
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
        .chain(
            [
                "ParamEyeLForm",
                "ParamEyeRForm",
                "ParamEyeLSquint",
                "ParamEyeRSquint",
            ]
            .into_iter()
            .map(String::from),
        )
        .collect();
        let group_id = standard_folder_id(req, "ParamGroupEyes");
        append_folder_tree(&mut frame, &group_id, &folder_name, &desired_order, &added_ids);
        frame_dirty = true;
    }

    if frame_dirty {
        out_objects.push(("frame".into(), encode_object_frame(&frame)));
    }
    Ok(ok_objects(out_objects))
}

