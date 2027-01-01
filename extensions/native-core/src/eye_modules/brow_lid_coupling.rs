//! `brow-lid-coupling` modifier handler linking brow parameters to eyelid blend shapes.

use super::context::{
    approx_eq_slice, build_rigs, check_neutral_world, compute_lid_shapes, fits_and_artwork, knob,
    neutralized_shapes, obj_get, ok_objects, original_positions, preceding_for,
    provider_has_all_targets, provider_matches_cap, rest_channels,
    scale_shapes_for_lowered_carrier, target_ids,
};
use crate::eye_rig::{decode_eye_inputs, mesh_of, pupil_shapes, EyeOptions, FittedEyeMotion, Side};
use crate::lowering;
use crate::output_id;
use crate::rig_ir::{
    decode_object_frame, decode_object_mesh, encode_object_deformer, encode_object_mesh,
    BlendBinding, Deformer, MeshShape, ObjectCache, RigIR,
};
use crate::space::collect_deformer_branch;
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_brow_lid_coupling(req: &Request, cache: &ObjectCache) -> Response {
    match brow_lid_coupling_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn brow_lid_coupling_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Unsupported brow.lid-coupling version".into());
    }
    let targets = target_ids(req)?;
    let target_set: HashSet<&str> = targets.iter().map(String::as_str).collect();
    let config = req.config();
    let scaffold = config.get("scaffold").ok_or("Missing scaffold")?;
    let scaffold_id = scaffold.as_str().ok_or("Invalid scaffold")?;
    let brow_base = config
        .get("base")
        .and_then(Json::as_str)
        .ok_or("Missing brow base")?;
    let eye_base = config
        .get("dependencies")
        .and_then(|d| d.get("eye/fitted"))
        .and_then(Json::as_str)
        .ok_or("Missing eye/fitted dependency")?;

    let upstream_json = req.context_upstream();
    let upstream = upstream_json
        .as_ref()
        .and_then(Json::as_arr)
        .unwrap_or(&[]);

    let find_prov = |cap: &str, id: &str| -> Result<&Json, String> {
        upstream
            .iter()
            .find(|p| {
                provider_matches_cap(p, cap, None)
                    && p.get("instanceId").and_then(Json::as_str) == Some(id)
                    && provider_has_all_targets(p, &target_set)
                    && (cap == "rig.scaffold"
                        || p.get("config").and_then(|c| c.get("scaffold")) == Some(scaffold))
            })
            .ok_or_else(|| format!("Missing brow and lid provider: {cap}"))
    };
    let scaf_prov = find_prov("rig.scaffold", scaffold_id)?;
    if scaf_prov.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Brow and lid v2 requires v2 scaffold".into());
    }
    let brow_prov = find_prov("brow/fitted", brow_base)?;
    if !matches!(brow_prov.get("version").and_then(Json::as_i64), Some(1 | 2)) {
        return Err("Brow and lid v2 requires fitted brows v1 or v2".into());
    }
    let eye_prov = find_prov("eye/fitted", eye_base)?;
    if !matches!(eye_prov.get("version").and_then(Json::as_i64), Some(1..=4)) {
        return Err("Brow and lid v2 requires fitted eyes v1..v4".into());
    }
    let preceding = preceding_for(upstream, scaffold, &target_set);
    let unsupported = [
        (
            "brow.lid-coupling",
            Some("psd2live.native.core/brow-lid-coupling"),
        ),
        ("face/fitted", None),
        ("face.depth-turn", None),
        ("eye.gaze-lid", Some("psd2live.native.core/eye-gaze-lid")),
        ("mouth.cheek-lid", None),
    ];
    if preceding
        .iter()
        .any(|p| unsupported.iter().any(|(c, a)| provider_matches_cap(p, c, *a)))
    {
        return Err(
            "Brow and lid v2 requires eye meshes without previously lowered lid coupling or depth turn"
                .into(),
        );
    }

    let ctx = req
        .context_values()
        .ok_or("Missing brow.lid-coupling context")?;
    let names = ctx
        .get("carrier_names")
        .and_then(Json::as_obj)
        .ok_or("Missing carrier_names")?;
    let native_ids = ctx
        .get("native_ids")
        .and_then(Json::as_obj)
        .ok_or("Missing native_ids")?;
    let brow_ids: Vec<String> = ctx
        .get("brow_meshes")
        .and_then(Json::as_arr)
        .ok_or("Missing brow_meshes")?
        .iter()
        .filter_map(|v| v.as_str().map(String::from))
        .collect();
    let cover = ctx
        .get("brow_cover")
        .and_then(Json::as_f64)
        .ok_or("Missing brow_cover")? as f32;
    if !(0.0..=1.0).contains(&cover) {
        return Err("Invalid brow_cover".into());
    }
    let inputs = decode_eye_inputs(req, false)?;
    for tid in inputs.targets.keys() {
        if !target_set.contains(tid.as_str()) {
            return Err("Target mismatch in brow.lid-coupling".into());
        }
    }

    let mut brow_meshes = Vec::new();
    for bid in &brow_ids {
        if let Ok(b) = cache.get(&format!("mesh:{bid}")) {
            let mut bm = decode_object_mesh(b).map_err(|e| e.to_string())?;
            bm.shapes.clear();
            brow_meshes.push(bm);
        }
    }

    let frame_bytes = cache.get("frame")?;
    let frame = decode_object_frame(frame_bytes).map_err(|e| e.to_string())?;
    let live_defaults: HashMap<String, f32> = frame
        .parameters
        .iter()
        .map(|p| (p.id.clone(), p.default))
        .collect();

    let (fits, artwork) = fits_and_artwork(&inputs);
    let eye_vals = eye_prov
        .get("config")
        .and_then(|c| c.get("values"))
        .unwrap_or(&Json::Null);
    let lower = knob(eye_vals, "lowerShare", 5.0, 0.0, 50.0)?;
    let roundness = knob(eye_vals, "roundness", 100.0, 40.0, 160.0)?;
    let squash = knob(eye_vals, "lashSquash", 60.0, 20.0, 100.0)?;
    let strength = knob(
        config.get("values").unwrap_or(&Json::Null),
        "strength",
        100.0,
        0.0,
        200.0,
    )? * (1.0 + 0.6 * cover);
    let mut options = EyeOptions::defaults();
    options.brow_coupling = true;
    options.brow_strength = strength;
    let motion = FittedEyeMotion {
        rigs: build_rigs(&fits, &artwork, lower, roundness, squash, &options),
        options,
    };

    let mut carriers: HashMap<String, Deformer> = HashMap::new();
    let mut out_objects: Vec<(String, Vec<u8>)> = Vec::new();

    for tid in &targets {
        let Some(material) = inputs.targets.get(tid) else {
            continue;
        };
        let layer = inputs.layer_for_target(tid)?;
        let side = Side::from_str(&layer.side)?;
        let raw = inputs
            .topology
            .get(&material.layer)
            .ok_or_else(|| format!("Missing topology for {}", material.layer))?;
        let positions = &raw.positions;
        let lid = mesh_of(&layer.tag, layer.role.as_deref());

        let mesh = cache
            .get(&format!("mesh:{tid}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let (r_ord, r_op, r_mul, r_scr) = rest_channels(&mesh, &frame.parameters, false);
        let shapes: Vec<BlendBinding<MeshShape>> = if let Some(lid) = lid {
            compute_lid_shapes(
                lid,
                side,
                &layer.id,
                positions,
                material.frame,
                &motion,
                &options,
                (r_ord, r_op, &r_mul, &r_scr),
            )
        } else if layer.tag == "IRIDES"
            && layer.role.as_deref() != Some("HIGHLIGHT")
            && motion.rigs.contains_key(&side)
        {
            let iris_bounds = motion.rigs[&side].fit.iris.unwrap_or(layer.bounds);
            pupil_shapes(
                side,
                positions,
                material.frame,
                iris_bounds,
                &options,
                r_ord,
                r_op,
                r_mul,
                r_scr,
            )
        } else {
            Vec::new()
        };
        if shapes.is_empty() {
            continue;
        }
        let geom = mesh
            .geometry
            .as_ref()
            .ok_or_else(|| format!("Missing mesh geometry: {tid}"))?;
        let branch = collect_deformer_branch(mesh.parent.as_deref(), cache)?;
        let lowered_carrier = mesh.parent.as_deref() != material.parent.as_deref();
        let parent_ok = !lowered_carrier
            || (mesh.parent.is_some()
                && (material.parent.is_none()
                    || branch.iter().any(|d| match d {
                        Deformer::Warp { id, .. } | Deformer::Rotation { id, .. } => {
                            Some(id.as_str()) == material.parent.as_deref()
                        }
                    })));
        let shape_overlap = mesh
            .shapes
            .iter()
            .any(|b| shapes.iter().any(|s| s.parameter == b.parameter));
        if !parent_ok
            || geom.positions.len() != positions.len()
            || geom.uvs != raw.uvs
            || geom.indices != raw.indices
            || shape_overlap
        {
            return Err(format!(
                "Brow and lid v2 requires the fitted eye source mesh and parent frame: {tid}"
            ));
        }
        if !lowered_carrier {
            let expected_pos =
                original_positions(positions, material.parent.as_deref(), material.frame);
            if !approx_eq_slice(&geom.positions, &expected_pos, 1e-4) {
                return Err(format!(
                    "Brow and lid v2 requires the fitted eye source mesh and parent frame: {tid}"
                ));
            }
        }
        for s in &shapes {
            let param = frame.parameters.iter().find(|p| p.id == s.parameter);
            match param {
                None => {
                    if !s.parameter.ends_with("Angle") {
                        return Err("Brow and lid v2 requires ordinary fitted brow axes".into());
                    }
                }
                Some(p) => {
                    let on_brow = brow_meshes.iter().any(|bm| {
                        bm.offsets
                            .as_ref()
                            .is_some_and(|g| g.axes.iter().any(|a| a.parameter == s.parameter))
                    });
                    if p.blend
                        || p.default != 0.0
                        || p.min != -1.0
                        || p.max != 1.0
                        || (!s.parameter.ends_with("Angle") && !on_brow)
                    {
                        return Err("Brow and lid v2 requires ordinary fitted brow axes".into());
                    }
                }
            }
        }

        let scaled_shapes = if !lowered_carrier {
            shapes
        } else {
            let mapping =
                check_neutral_world(&mesh, &branch, &live_defaults, positions, &inputs, tid)?;
            scale_shapes_for_lowered_carrier(
                shapes,
                &mapping,
                material.parent.as_deref(),
                material.frame,
            )
        };

        let native_id = obj_get(native_ids, tid)
            .and_then(Json::as_str)
            .ok_or_else(|| format!("Missing native_id for {tid}"))?;
        let carrier_label = obj_get(names, tid)
            .and_then(Json::as_str)
            .ok_or_else(|| format!("Missing carrier_name for {tid}"))?;

        let mut model = RigIR::default();
        model.canvas = frame.canvas.clone();
        model.parameters = frame.parameters.clone();
        model.deformers = branch;
        let mut head_mesh = mesh.clone();
        head_mesh.id = native_id.to_string();
        head_mesh
            .shapes
            .extend(neutralized_shapes(scaled_shapes, &mesh, &frame.parameters, false));
        model.meshes.push(head_mesh);
        model.meshes.extend(brow_meshes.clone());

        let lowered = lowering::lawful(&model, |_, _| carrier_label.to_string());
        let added = &lowered.deformers[model.deformers.len()..];
        let mut remap: HashMap<String, String> = HashMap::new();
        for c in added {
            let orig_id = match c {
                Deformer::Warp { id, .. } | Deformer::Rotation { id, .. } => id.as_str(),
            };
            remap.insert(
                orig_id.to_string(),
                output_id(req, &format!("shared/deformer:{orig_id}")),
            );
        }
        for c in added {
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
            if let Some(existing) = carriers.get(&cid) {
                if existing != &remapped {
                    return Err(format!("Incompatible shared eye carrier: {cid}"));
                }
            } else {
                carriers.insert(cid, remapped);
            }
        }

        let mut after = lowered.meshes.into_iter().next().unwrap();
        after.id = mesh.id.clone();
        if let Some(p) = &mut after.parent {
            if let Some(np) = remap.get(p.as_str()) {
                *p = np.clone();
            }
        }
        if after != mesh {
            out_objects.push((format!("mesh:{tid}"), encode_object_mesh(&after)));
        }
    }

    for (cid, carrier) in carriers {
        out_objects.push((format!("deformer:{cid}"), encode_object_deformer(&carrier)));
    }
    Ok(ok_objects(out_objects))
}
