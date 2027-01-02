//! `eye-gaze-lid` modifier handler coupling eyeball gaze motion to eyelid deformation.

use super::context::{
    append_folder_tree, apply_preceding_eye_options, build_rigs, check_target_inputs,
    collect_added_parameters, compute_lid_shapes, decode_mesh, defaults_map, deformer_id,
    fitted_eye_knobs, fits_and_artwork, has_preceding_cap, knob, obj_get, ok_objects,
    parse_eye_targets_and_config, remap_added_carriers, rest_channels, shapes_match,
    validate_captured_lid_mesh, validate_scaffold_and_fitted,
};
use crate::eye_rig::{decode_eye_inputs_from, mesh_of, EyeOptions, FittedEyeMotion, Side};
use crate::lowering;
use crate::rig_ir::{
    decode_object_deformer, decode_object_frame, encode_object_deformer, encode_object_frame,
    encode_object_mesh, BlendBinding, Deformer, LatticeShape, Mesh, ObjectCache, Parameter,
    ParameterLink, Rgb, RigIR,
};
use crate::space::collect_deformer_branch;
use crate::standard_folder_id;
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_eye_gaze_lid(req: &Request, cache: &ObjectCache) -> Response {
    match eye_gaze_lid_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn eye_gaze_lid_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    let (targets, config, scaffold, scaffold_id, base_id) =
        parse_eye_targets_and_config(req, "eye.gaze-lid", "Missing base")?;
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
    let target_set: HashSet<&str> = targets.iter().map(String::as_str).collect();
    check_target_inputs(&inputs, &target_set, "Target mismatch in eye.gaze-lid inputs")?;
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
    if has_preceding_cap(
        &preceding,
        &[("eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid"))],
    ) {
        return Err("Lid gaze v2 cannot replace an earlier gaze binding on the same mesh".into());
    }
    let coupled = [
        ("eye.aftershock", Some("psd2live.native.core/eye-aftershock")),
        ("brow.lid-coupling", Some("psd2live.native.core/brow-lid-coupling")),
        ("mouth.cheek-lid", None),
    ];
    if has_preceding_cap(&preceding, &coupled) {
        return Err("Lid gaze v2 cannot compose with preceding coupled lid bindings".into());
    }

    let (fits, artwork) = fits_and_artwork(&inputs);
    if fits.is_empty() || inputs.layers.iter().all(|l| l.tag != "EYELASH") {
        return Ok(ok_objects(Vec::new()));
    }
    let fitted_cfg = fitted.get("config").unwrap_or(&Json::Null);
    let (lower, roundness, squash) = fitted_eye_knobs(fitted)?;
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
    let live_defaults = defaults_map(&live_params);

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
        let mut lid_opts = EyeOptions::defaults();
        lid_opts.gaze = true;
        lid_opts.gaze_follow = follow;
        apply_preceding_eye_options(&mut lid_opts, &preceding, tid, true, false)?;

        let motion = FittedEyeMotion {
            rigs: build_rigs(&fits, &artwork, lower, roundness, squash, &lid_opts),
            options: lid_opts,
        };
        let mesh = decode_mesh(cache, tid)?;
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
            "Lid gaze v2",
            false,
        )?;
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
        let m = decode_mesh(cache, tid)?;
        let branch = collect_deformer_branch(m.parent.as_deref(), cache)?;
        for carrier in branch {
            let cid = deformer_id(&carrier).to_string();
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
    let (remap, remapped_carriers) =
        remap_added_carriers(req, &lowered.deformers[context_deformer_ids.len()..]);

    let mut out_objects: Vec<(String, Vec<u8>)> = Vec::new();
    for (cid, updated_carrier) in carrier_updates {
        out_objects.push((format!("deformer:{cid}"), encode_object_deformer(&updated_carrier)));
    }
    for remapped in remapped_carriers {
        out_objects.push((
            format!("deformer:{}", deformer_id(&remapped)),
            encode_object_deformer(&remapped),
        ));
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

    let (added_params, added_ids) = collect_added_parameters(
        &frame,
        lowered
            .parameters
            .into_iter()
            .filter(|p| declared_ids.contains(&p.id)),
        "lid gaze",
    )?;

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

