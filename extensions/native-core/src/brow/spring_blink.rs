//! Brow spring physics and blink-coupled deformation handlers (`brow-spring` and `brow-blink`).

use super::resolve::{
    check_height_param, decode_source_meshes, deformer_fingerprint, ensure_parameters,
    find_upstream, knob_fraction, normalize_positions, obj_get, parse_eye, parse_fit, parse_floats,
    parse_frame, resolve_brow_targets, resolve_brow_upstream, target_ids_from_req,
};
use super::shape::{BrowFit, BrowOptions, BrowRig, Side};
use crate::rig_ir::{
    decode_object_deformer, decode_object_frame, decode_object_mesh, encode_object_deformer,
    encode_object_frame, encode_object_mesh, objects_response, BlendBinding, Deformer, Mesh,
    MeshGeometry, MeshShape, ObjectCache, Parameter, PhysicsGroup, PhysicsInput,
    PhysicsNormalization, PhysicsOutput, PhysicsSegment, Rgb, RigIR,
};
use crate::{output_id, standard_folder_id};
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub fn handle_brow_spring(req: &Request, cache: &ObjectCache) -> Response {
    match handle_brow_spring_inner(req, cache) {
        Ok(resp) => resp,
        Err(msg) => Response::Error(msg),
    }
}

fn handle_brow_spring_inner(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    let values = req.context_values().ok_or("Missing brow spring context")?;
    if values.get("schema").and_then(Json::as_str) != Some("brow-spring/1") {
        return Err("Missing brow spring source inputs".into());
    }
    let names_obj = values
        .get("names")
        .and_then(Json::as_obj)
        .ok_or("Missing brow spring names")?;
    let physics_names_obj = values
        .get("physics_names")
        .and_then(Json::as_obj)
        .ok_or("Missing brow spring physics_names")?;
    let group_name = values
        .get("group")
        .and_then(Json::as_str)
        .ok_or("Missing brow spring group")?;
    let eye_provider = values.get("eye").and_then(Json::as_str);
    let shape_provider = values.get("shape").and_then(Json::as_str);
    let targets_obj = values
        .get("targets")
        .and_then(Json::as_obj)
        .ok_or("Missing brow spring targets")?;

    let config = req.config();
    let scaffold_id = config
        .get("scaffold")
        .and_then(Json::as_str)
        .ok_or("Brow spring requires scaffold")?;
    let base_id = config
        .get("base")
        .and_then(Json::as_str)
        .ok_or("Brow spring requires base")?;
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
        "Brow spring requires a shared scaffold",
        "Brow spring requires a compatible fitted brow provider",
    )?;
    let target_refs = &resolved.target_refs;
    let scaffold_json = &resolved.scaffold_json;
    let fitted = resolved.fitted;
    let lift = knob_fraction(
        fitted.get("config").unwrap_or(&Json::Null),
        "lift",
        45.0,
        0.2,
        1.0,
    )?;

    let shape = if let Some(sp) = shape_provider {
        let cap = find_upstream(
            &upstream,
            "brow.shape",
            Some("psd2live.native.core/brow-shape"),
            Some(sp),
            Some(scaffold_json),
            target_refs,
        )
        .ok_or("Brow spring requires its captured brow shape")?;
        Some(cap)
    } else {
        None
    };
    let shape_strength = if let Some(cap) = shape {
        knob_fraction(
            cap.get("config").unwrap_or(&Json::Null),
            "strength",
            100.0,
            0.0,
            2.0,
        )?
    } else {
        1.0
    };

    let raw_meshes = decode_source_meshes(req)?;
    let target_set = target_ids_from_req(req);

    struct SpringTarget {
        id: String,
        fit: BrowFit,
        eye: Option<(f32, f32)>,
        frame: [f32; 4],
        raw: MeshGeometry,
        branch: Vec<String>,
        order: f32,
        opacity: f32,
    }

    let mut parsed_targets = Vec::with_capacity(targets_obj.len());
    let mut sides = HashSet::new();
    for (id, entry) in targets_obj {
        if !target_set.contains(id) {
            return Err(format!("Unexpected brow spring target {id}"));
        }
        let side = Side::from_str(
            entry
                .get("side")
                .and_then(Json::as_str)
                .ok_or("Missing target side")?,
        )?;
        let fit = parse_fit(side, entry.get("fit").ok_or("Missing fit")?)?;
        let eye = parse_eye(entry.get("eye").ok_or("Missing eye")?)?;
        let frame_bounds = parse_frame(entry.get("frame").ok_or("Missing frame")?)?;
        let branch: Vec<String> = entry
            .get("branch")
            .and_then(Json::as_arr)
            .ok_or("Missing branch")?
            .iter()
            .filter_map(|v| v.as_str().map(String::from))
            .collect();
        let drawing = parse_floats(entry.get("drawing").ok_or("Missing drawing")?, 2, "drawing")?;
        let raw = raw_meshes
            .get(id)
            .ok_or_else(|| format!("Missing source mesh {id}"))?
            .clone();
        sides.insert(side);
        parsed_targets.push(SpringTarget {
            id: id.clone(),
            fit,
            eye,
            frame: frame_bounds,
            raw,
            branch,
            order: drawing[0],
            opacity: drawing[1],
        });
    }

    if let Some(ep) = eye_provider {
        let eye_targets: Vec<&str> = parsed_targets
            .iter()
            .filter(|t| t.eye.is_some())
            .map(|t| t.id.as_str())
            .collect();
        if find_upstream(&upstream, "eye/fitted", None, Some(ep), Some(scaffold_json), &eye_targets).is_none() {
            return Err("Brow spring requires its captured fitted eyes".into());
        }
    }

    let mut frame = cache
        .get("frame")
        .and_then(|b| decode_object_frame(b).map_err(|e| e.to_string()))?;
    let frame_before = frame.clone();

    let mut declared = Vec::new();
    for (side, side_key) in [(Side::Left, "LEFT"), (Side::Right, "RIGHT")] {
        if let Some(name) = obj_get(names_obj, side_key).and_then(Json::as_str) {
            let blend = sides.contains(&side);
            declared.push(Parameter {
                id: format!("ParamBrow{}Spring", side.suffix()),
                name: name.to_string(),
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
    }
    ensure_parameters(
        &mut frame,
        declared,
        &standard_folder_id(req, "ParamGroupPhysics"),
        group_name,
    )?;

    let options = BrowOptions {
        shape: shape.is_some(),
        shape_strength,
        spring: true,
        blink: false,
        blink_dip: 1.0,
    };

    let mut changed_blobs = HashMap::new();
    for target in &parsed_targets {
        let mut mesh = cache
            .get(&format!("mesh:{}", target.id))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let side = target.fit.side.suffix();
        let height_id = format!("ParamBrow{side}Y");
        let angle_id = format!("ParamBrow{side}Angle");
        check_height_param(&frame, &height_id)?;
        if options.shape {
            check_height_param(&frame, &angle_id)?;
        }

        let expected_geom = MeshGeometry {
            positions: normalize_positions(&target.raw.positions, target.frame, !target.branch.is_empty()),
            uvs: target.raw.uvs.clone(),
            indices: target.raw.indices.clone(),
        };
        if mesh.geometry.as_ref() != Some(&expected_geom) {
            return Err("Brow spring requires the native fitted brow mesh".into());
        }

        let mut live_branch = Vec::new();
        let mut parent = mesh.parent.clone();
        let mut seen = HashSet::new();
        while let Some(pid) = parent {
            if !seen.insert(pid.clone()) {
                return Err("Cyclic brow parent chain".into());
            }
            let d = cache
                .get(&format!("deformer:{pid}"))
                .and_then(|b| decode_object_deformer(b).map_err(|e| e.to_string()))?;
            parent = match &d {
                Deformer::Warp { parent, .. } | Deformer::Rotation { parent, .. } => parent.clone(),
            };
            live_branch.push(deformer_fingerprint(&d));
        }
        if mesh.parent.is_none() != target.branch.is_empty() {
            return Err("Brow spring requires the native fitted brow mesh and parent branch".into());
        }

        let travel = target
            .eye
            .map(|(opening, width)| opening * width * lift)
            .unwrap_or_else(|| target.fit.length * 0.25 * lift / 0.45);
        let rig = BrowRig::new(&target.fit, travel, options);
        let expected_grid = rig.grid(&target.raw.positions, target.frame, &height_id, &angle_id);
        let shapes = rig.shapes(
            &target.raw.positions,
            target.frame,
            &format!("ParamBrow{side}X"),
            &format!("ParamBrow{side}Form"),
            Some(&format!("ParamBrow{side}Spring")),
            target.order,
            target.opacity,
            Rgb {
                r: 1.0,
                g: 1.0,
                b: 1.0,
            },
            Rgb {
                r: 0.0,
                g: 0.0,
                b: 0.0,
            },
        );
        if mesh.offsets.as_ref() != Some(&expected_grid)
            || mesh.shapes != shapes[1..]
            || !mesh.channels.is_empty()
        {
            return Err("Brow spring requires the native height and brow shape tracks".into());
        }
        mesh.shapes = shapes;
        changed_blobs.insert(format!("mesh:{}", mesh.id), encode_object_mesh(&mesh));
    }

    if config.get("physicsEnabled").and_then(Json::as_bool) != Some(false) {
        let available: HashSet<String> = frame.parameters.iter().map(|p| p.id.clone()).collect();
        let overrides = config.get("physics").and_then(Json::as_obj);
        let mut native_rules = Vec::new();
        for (side_suffix, side_key) in [("L", "LEFT"), ("R", "RIGHT")] {
            let spring_id = format!("ParamBrow{side_suffix}Spring");
            if !available.contains(&spring_id) {
                continue;
            }
            let inputs: Vec<PhysicsInput> = [
                (format!("ParamBrow{side_suffix}Y"), 70.0),
                (format!("ParamBrow{side_suffix}Angle"), 30.0),
            ]
            .into_iter()
            .filter(|(p, _)| available.contains(p))
            .map(|(parameter, weight)| PhysicsInput {
                parameter,
                weight,
                source: 0,
                reflect: false,
            })
            .collect();
            if inputs.is_empty() {
                continue;
            }
            let group_id = format!("PhysicsBrow{side_suffix}Spring");
            let name = obj_get(physics_names_obj, side_key)
                .and_then(Json::as_str)
                .ok_or("Missing brow spring physics name")?
                .to_string();
            native_rules.push((
                group_id.clone(),
                PhysicsGroup {
                    id: output_id(req, &format!("physics:{group_id}")),
                    name,
                    inputs,
                    outputs: vec![PhysicsOutput {
                        parameter: spring_id,
                        vertex: 2,
                        scale: 1.2,
                        weight: 100.0,
                        source: 2,
                        reflect: false,
                    }],
                    segments: vec![
                        PhysicsSegment {
                            length: 1.0,
                            mobility: 0.92,
                            delay: 0.55,
                            acceleration: 1.6,
                        },
                        PhysicsSegment {
                            length: 1.0,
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
                },
            ));
        }

        if let Some(ov) = overrides {
            for (k, _) in ov {
                if !native_rules.iter().any(|(id, _)| id == k) {
                    return Err(format!("Unknown or unavailable brow spring physics group: {k}"));
                }
            }
        }

        for (rule_id, default_group) in native_rules {
            let requested = if let Some(ov_val) = overrides.and_then(|o| obj_get(o, &rule_id)) {
                let mut g = crate::simulation::parse_physics_group(ov_val)
                    .ok_or_else(|| format!("Invalid physics override for {rule_id}"))?;
                g.id = default_group.id.clone();
                g
            } else {
                default_group
            };
            let existing = &frame.physics.groups;
            let compatible = existing.iter().any(|g| {
                let mut cmp = g.clone();
                cmp.id = requested.id.clone();
                cmp.name = requested.name.clone();
                cmp == requested
            });
            if !compatible {
                if existing.iter().any(|g| g.id == requested.id) {
                    return Err(format!("Duplicate physics group {}", requested.id));
                }
                let claimed: HashSet<&str> = existing
                    .iter()
                    .flat_map(|g| g.outputs.iter().map(|o| o.parameter.as_str()))
                    .collect();
                if requested
                    .outputs
                    .iter()
                    .any(|o| claimed.contains(o.parameter.as_str()))
                {
                    return Err("Physics output parameter already claimed".into());
                }
                frame.physics.groups.push(requested);
            }
        }
    }

    if frame != frame_before {
        changed_blobs.insert("frame".to_string(), encode_object_frame(&frame));
    }
    Ok(objects_response(changed_blobs, Vec::new(), Vec::new()))
}

pub fn handle_brow_blink(req: &Request, cache: &ObjectCache) -> Response {
    match brow_blink_impl(req, cache) {
        Ok(r) => r,
        Err(e) => Response::Error(e),
    }
}

fn brow_blink_impl(req: &Request, cache: &ObjectCache) -> Result<Response, String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err("Unsupported brow.blink version".into());
    }
    let ctx = req.context_values().ok_or("Missing brow.blink context")?;
    let names = ctx
        .get("carrier_names")
        .and_then(Json::as_obj)
        .ok_or("Missing carrier_names")?;
    let targets_obj = ctx
        .get("targets")
        .and_then(Json::as_obj)
        .ok_or("Missing brow blink targets")?;

    let config = req.config();
    let scaffold_id = config
        .get("scaffold")
        .and_then(Json::as_str)
        .ok_or("Brow blink requires scaffold")?;
    let base_id = config
        .get("base")
        .and_then(Json::as_str)
        .ok_or("Brow blink requires base")?;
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
        true,
        "Brow blink v2 requires a shared v2 scaffold",
        "Brow blink v2 requires a compatible fitted brow provider",
    )?;
    let target_refs = &resolved.target_refs;
    let scaffold_json = &resolved.scaffold_json;
    let fitted = resolved.fitted;
    let fv = fitted.get("version").and_then(Json::as_i64).unwrap_or(0);
    if !(1..=2).contains(&fv) {
        return Err("Brow blink v2 requires fitted brows v1..v2".into());
    }
    if targets_obj.len() != names.len()
        || !targets_obj.iter().all(|(k, _)| {
            names.iter().any(|(nk, _)| nk == k) && target_refs.contains(&k.as_str())
        })
    {
        return Err("Target mismatch in brow.blink".into());
    }
    let lift = knob_fraction(
        fitted.get("config").unwrap_or(&Json::Null),
        "lift",
        45.0,
        0.2,
        1.0,
    )?;
    let dip = knob_fraction(config, "dip", 100.0, 0.0, 2.0)?;
    let eye_provider = ctx.get("eyeProvider").and_then(Json::as_str);
    let raw_meshes = decode_source_meshes(req)?;
    let frame_bytes = cache.get("frame")?;
    let frame = decode_object_frame(frame_bytes).map_err(|e| e.to_string())?;

    let mut changed_blobs: HashMap<String, Vec<u8>> = HashMap::new();
    for (id, tv) in targets_obj {
        if tv.as_obj().is_none() {
            return Err("Invalid brow blink target".into());
        }
        let side = Side::from_str(
            tv.get("side")
                .and_then(Json::as_str)
                .ok_or("Missing side")?,
        )?;
        let fit = parse_fit(side, tv.get("fit").ok_or("Missing fit")?)?;
        let eye_dims = match tv.get("eye") {
            Some(Json::Null) | None => None,
            Some(ev) => {
                if ev.as_obj().is_none() {
                    return Err("Invalid eye".into());
                }
                let w = ev.get("width").and_then(Json::as_f64).ok_or("eye.width")? as f32;
                let o = ev
                    .get("opening")
                    .and_then(Json::as_f64)
                    .ok_or("eye.opening")? as f32;
                Some((w, o))
            }
        };
        let fb = parse_floats(
            tv.get("frame").ok_or("Missing frame")?,
            4,
            "brow blink frame",
        )?;
        let target_frame = [fb[0], fb[1], fb[2], fb[3]];
        let target_parent = tv
            .get("parent")
            .and_then(Json::as_str)
            .map(String::from);
        let raw_layer = tv
            .get("raw")
            .and_then(Json::as_str)
            .ok_or("Missing raw layer")?;
        let raw = raw_meshes
            .get(raw_layer)
            .ok_or_else(|| format!("Missing raw mesh {raw_layer}"))?;

        let providers: Vec<&Json> = upstream
            .iter()
            .filter(|p| {
                p.get("config").and_then(|c| c.get("scaffold")) == Some(scaffold_json)
                    && p.get("targets").and_then(Json::as_arr).is_some_and(|arr| {
                        arr.iter()
                            .any(|t| t.get("id").and_then(Json::as_str) == Some(id.as_str()))
                    })
            })
            .collect();
        if providers.iter().any(|p| {
            p.get("capability").and_then(Json::as_str) == Some("brow.blink")
                || p.get("type").and_then(Json::as_str) == Some("psd2live.native.core/brow-blink")
        }) {
            return Err("Brow blink v2 requires a brow without preceding blink".into());
        }
        let eye_prov = providers
            .iter()
            .copied()
            .rfind(|p| p.get("capability").and_then(Json::as_str) == Some("eye/fitted"));
        if let (Some(ep), Some(_)) = (eye_provider, eye_dims) {
            let ok = eye_prov.is_some_and(|p| {
                p.get("instanceId").and_then(Json::as_str) == Some(ep)
                    && matches!(p.get("version").and_then(Json::as_i64), Some(1..=4))
            });
            if !ok {
                return Err("Missing captured fitted eyes".into());
            }
        }
        let has_legacy_eye = providers
            .iter()
            .any(|p| p.get("capability").and_then(Json::as_str) == Some("eye/legacy"));
        if eye_prov.is_none() && !has_legacy_eye {
            continue;
        }

        let suffix = side.suffix();
        let open_id = format!("ParamEye{suffix}Open");
        let smile_prov = providers.iter().copied().rfind(|p| {
            p.get("capability").and_then(Json::as_str) == Some("eye.smile")
                || p.get("type").and_then(Json::as_str) == Some("psd2live.native.core/eye-smile")
        });
        let smile_id = if eye_dims.is_some() && smile_prov.is_some() {
            Some(format!("ParamEye{suffix}Smile"))
        } else {
            None
        };
        let wide = eye_prov.is_some()
            && providers.iter().any(|p| {
                p.get("capability").and_then(Json::as_str) == Some("eye.wide")
                    || p.get("type").and_then(Json::as_str) == Some("psd2live.native.core/eye-wide")
            });

        let open_param = frame
            .parameters
            .iter()
            .find(|p| p.id == open_id)
            .ok_or_else(|| format!("Missing open parameter: {open_id}"))?;
        let exp_max = if wide { 2.0 } else { 1.0 };
        if open_param.blend
            || open_param.min != 0.0
            || open_param.default != 1.0
            || open_param.max != exp_max
        {
            return Err(format!("Incompatible open parameter: {open_id}"));
        }
        if let Some(sid) = &smile_id {
            let sp = frame
                .parameters
                .iter()
                .find(|p| &p.id == sid)
                .ok_or_else(|| format!("Missing smile parameter: {sid}"))?;
            if sp.blend || sp.min != 0.0 || sp.max != 1.0 || sp.default != 0.0 {
                return Err(format!("Incompatible smile parameter: {sid}"));
            }
        }

        let mesh = cache
            .get(&format!("mesh:{id}"))
            .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))?;
        let geom = mesh
            .geometry
            .as_ref()
            .ok_or_else(|| format!("Missing geometry: {id}"))?;
        let fw = (target_frame[2] - target_frame[0]).max(1e-4);
        let fh = (target_frame[3] - target_frame[1]).max(1e-4);
        let expected_pos: Vec<f32> = raw
            .positions
            .iter()
            .enumerate()
            .map(|(i, &v)| {
                if target_parent.is_none() {
                    v
                } else if i % 2 == 0 {
                    (v - target_frame[0]) / fw
                } else {
                    (v - target_frame[1]) / fh
                }
            })
            .collect();
        if mesh.parent != target_parent
            || geom.positions != expected_pos
            || geom.uvs != raw.uvs
            || geom.indices != raw.indices
        {
            return Err(format!(
                "Brow blink v2 requires the fitted source mesh and parent frame: {id}"
            ));
        }

        let shape_prov = providers.iter().copied().rfind(|p| {
            p.get("capability").and_then(Json::as_str) == Some("brow.shape")
                || p.get("type").and_then(Json::as_str) == Some("psd2live.native.core/brow-shape")
        });
        let shape_strength = if let Some(sp) = shape_prov {
            knob_fraction(
                sp.get("config").unwrap_or(&Json::Null),
                "strength",
                100.0,
                0.0,
                2.0,
            )?
        } else {
            1.0
        };
        let travel = match eye_dims {
            Some((ew, eo)) => eo * ew * lift,
            None => fit.length * 0.25 * lift / 0.45,
        };
        let rig = BrowRig::new(
            &fit,
            travel,
            BrowOptions {
                shape: shape_prov.is_some(),
                shape_strength,
                spring: false,
                blink: true,
                blink_dip: dip,
            },
        );
        let height_id = format!("ParamBrow{suffix}Y");
        let angle_id = format!("ParamBrow{suffix}Angle");
        let expected_grid = rig.grid(&raw.positions, target_frame, &height_id, &angle_id);
        let allowed_shapes: HashSet<String> = [
            format!("ParamBrow{suffix}X"),
            format!("ParamBrow{suffix}Form"),
            format!("ParamBrow{suffix}Spring"),
        ]
        .into_iter()
        .collect();
        if mesh.offsets.as_ref() != Some(&expected_grid)
            || !mesh.channels.is_empty()
            || mesh
                .shapes
                .iter()
                .any(|s| !allowed_shapes.contains(&s.parameter))
        {
            return Err(format!(
                "Brow blink v2 requires the fitted height and angle grid without other local motion or drawing tracks: {id}"
            ));
        }

        let mut lid_mesh: Option<Mesh> = None;
        if let Some(sid) = &smile_id {
            let sp = smile_prov.unwrap();
            let smile_targets = sp
                .get("targets")
                .and_then(Json::as_arr)
                .unwrap_or(&[]);
            for st in smile_targets {
                if let Some(stid) = st.get("id").and_then(Json::as_str) {
                    if let Ok(b) = cache.get(&format!("mesh:{stid}")) {
                        if let Ok(mut lm) = decode_object_mesh(b) {
                            if lm
                                .offsets
                                .as_ref()
                                .is_some_and(|g| g.axes.iter().any(|a| &a.parameter == sid))
                            {
                                lm.shapes.clear();
                                lid_mesh = Some(lm);
                                break;
                            }
                        }
                    }
                }
            }
            if lid_mesh.is_none() {
                return Err(format!(
                    "Brow blink v2 requires an upstream lid grid keyed by {sid}"
                ));
            }
        }

        let parent_deformer = match &mesh.parent {
            Some(pid) => Some(
                cache
                    .get(&format!("deformer:{pid}"))
                    .and_then(|b| decode_object_deformer(b).map_err(|e| e.to_string()))?,
            ),
            None => None,
        };

        let make_form = |deltas: Vec<f32>| MeshShape {
            deltas,
            draw_order: mesh.draw_order,
            opacity: mesh.opacity,
            multiply: mesh.multiply.clone(),
            screen: mesh.screen.clone(),
        };
        let mut blink_bindings = Vec::new();
        let keys = if wide {
            vec![0.0, 1.0, 2.0]
        } else {
            vec![0.0, 1.0]
        };
        let mut forms = vec![
            Some(make_form(rig.form(&raw.positions, target_frame, |px, py| {
                rig.delta_with_dip(px, py, 0.0, 0.0, 0.0, 0.0, 0.25 * dip)
            }))),
            None,
        ];
        if wide {
            forms.push(Some(make_form(rig.form(
                &raw.positions,
                target_frame,
                |px, py| rig.delta_with_dip(px, py, 0.6, 0.0, 0.0, 0.0, 0.0),
            ))));
        }
        blink_bindings.push(BlendBinding {
            parameter: open_id,
            keys,
            neutral_index: 1,
            shapes: forms,
            limits: Vec::new(),
        });
        if let Some(sid) = smile_id {
            blink_bindings.push(BlendBinding {
                parameter: sid,
                keys: vec![0.0, 1.0],
                neutral_index: 0,
                shapes: vec![
                    None,
                    Some(make_form(rig.form(&raw.positions, target_frame, |px, py| {
                        rig.delta_with_dip(px, py, 0.35, 0.0, 0.0, 0.0, 0.0)
                    }))),
                ],
                limits: Vec::new(),
            });
        }

        let mut candidate = RigIR::default();
        candidate.canvas = frame.canvas.clone();
        candidate.parameters = frame.parameters.clone();
        let mut head_mesh = mesh.clone();
        head_mesh.shapes.extend(blink_bindings);
        candidate.meshes.push(head_mesh);
        if let Some(lm) = lid_mesh {
            candidate.meshes.push(lm);
        }
        if let Some(mut pd) = parent_deformer {
            match &mut pd {
                Deformer::Warp { shapes, .. } => shapes.clear(),
                Deformer::Rotation { shapes, .. } => shapes.clear(),
            }
            candidate.deformers.push(pd);
        }

        let carrier_label = names
            .iter()
            .find(|(k, _)| k == id)
            .and_then(|(_, v)| v.as_str())
            .ok_or_else(|| format!("Missing carrier_name for {id}"))?;
        let lowered = crate::lowering::lawful(&candidate, |_, _| carrier_label.to_string());
        let added = &lowered.deformers[candidate.deformers.len()..];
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
            changed_blobs.insert(format!("deformer:{cid}"), encode_object_deformer(&remapped));
        }

        let mut next = lowered.meshes.into_iter().next().unwrap();
        if let Some(p) = &mut next.parent {
            if let Some(np) = remap.get(p.as_str()) {
                *p = np.clone();
            }
        }
        if next != mesh {
            changed_blobs.insert(format!("mesh:{id}"), encode_object_mesh(&next));
        }
    }

    Ok(objects_response(changed_blobs, Vec::new(), Vec::new()))
}
