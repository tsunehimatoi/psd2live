//! Shared validation, RigIR parameter tree, geometry residual, and lowered-carrier helpers for eye modifiers.

use crate::eye_rig::{
    drawing_opacity, eye_artwork_fitting_fit, eye_fitting_fit, iris_grid, lid_grid, lid_shapes,
    mesh_of, opacity_grid, paired_lid_grid, Bounds, DecodedEyeInputs, EyeArtwork, EyeFit,
    EyeOptions, EyeRig, FittedEyeMotion, Side,
};
use crate::rig_ir::{
    decode_object_mesh, objects_response, BlendBinding, ChannelValue, Deformer, GroupLabel,
    KeyCell, KeyGrid, Mesh, MeshShape, ObjectCache, Parameter, ParameterNode, Rgb, RigIR,
    CHANNEL_DRAW_ORDER, CHANNEL_MULTIPLY_COLOR, CHANNEL_OPACITY, CHANNEL_SCREEN_COLOR,
};
use crate::space::{collect_deformer_branch, geometry_residual, DrawableSpaceMapping};
use crate::output_id;
use psd2live_plugin_sdk::{Json, Request, Response};
use std::collections::{HashMap, HashSet};

pub(super) fn ok_objects(items: Vec<(String, Vec<u8>)>) -> Response {
    objects_response(items.into_iter().collect(), Vec::new(), Vec::new())
}

pub(super) fn obj_get<'a>(entries: &'a [(String, Json)], key: &str) -> Option<&'a Json> {
    entries.iter().find(|(k, _)| k == key).map(|(_, v)| v)
}

pub(super) fn defaults_map(parameters: &[Parameter]) -> HashMap<String, f32> {
    parameters
        .iter()
        .map(|p| (p.id.clone(), p.default))
        .collect()
}

pub(super) fn decode_mesh(cache: &ObjectCache, tid: &str) -> Result<Mesh, String> {
    cache
        .get(&format!("mesh:{tid}"))
        .and_then(|b| decode_object_mesh(b).map_err(|e| e.to_string()))
}

pub(super) fn provider_values<'a>(prov: Option<&'a Json>) -> &'a Json {
    prov.and_then(|p| p.get("config"))
        .and_then(|c| c.get("values"))
        .unwrap_or(&Json::Null)
}

pub(super) fn has_preceding_cap(preceding: &[&Json], caps: &[(&str, Option<&str>)]) -> bool {
    preceding
        .iter()
        .any(|p| caps.iter().any(|(c, a)| provider_matches_cap(p, c, *a)))
}

pub(super) fn parse_eye_targets_and_config<'a>(
    req: &'a Request,
    cap: &str,
    base_err: &str,
) -> Result<(Vec<String>, &'a Json, &'a Json, &'a str, &'a str), String> {
    if req.header.get("version").and_then(Json::as_i64) != Some(2) {
        return Err(format!("Unsupported {cap} version"));
    }
    let targets = target_ids(req)?;
    let config = req.config();
    let scaffold = config.get("scaffold").ok_or("Missing scaffold")?;
    let scaffold_id = scaffold.as_str().ok_or("Invalid scaffold")?;
    let base_id = config.get("base").and_then(Json::as_str).ok_or(base_err)?;
    Ok((targets, config, scaffold, scaffold_id, base_id))
}

pub(super) fn check_target_inputs(
    inputs: &DecodedEyeInputs,
    target_set: &HashSet<&str>,
    err: &str,
) -> Result<(), String> {
    if inputs
        .targets
        .keys()
        .any(|tid| !target_set.contains(tid.as_str()))
    {
        return Err(err.into());
    }
    Ok(())
}

pub(super) fn fitted_eye_knobs(fitted: &Json) -> Result<(f32, f32, f32), String> {
    let vals = provider_values(Some(fitted));
    Ok((
        knob(vals, "lowerShare", 5.0, 0.0, 50.0)?,
        knob(vals, "roundness", 100.0, 40.0, 160.0)?,
        knob(vals, "lashSquash", 60.0, 20.0, 100.0)?,
    ))
}

pub(super) fn apply_preceding_eye_options(
    opts: &mut EyeOptions,
    preceding: &[&Json],
    tid: &str,
    include_emotion: bool,
    include_aftershock: bool,
) -> Result<(), String> {
    let wide_prov = last_preceding(
        preceding,
        "eye.wide",
        Some("psd2live.native.core/eye-wide"),
        tid,
    );
    let smile_prov = last_preceding(
        preceding,
        "eye.smile",
        Some("psd2live.native.core/eye-smile"),
        tid,
    );
    opts.wide = wide_prov.is_some();
    opts.wide_lift = knob(provider_values(wide_prov), "lift", 10.0, 0.0, 80.0)?;
    opts.smile = smile_prov.is_some();
    let smile_vals = provider_values(smile_prov);
    opts.smile_arc = 0.12 * knob(smile_vals, "arch", 100.0, 0.0, 200.0)?;
    opts.smile_push = knob(smile_vals, "push", 50.0, 0.0, 100.0)?;
    if include_emotion {
        let emo_prov = last_preceding(
            preceding,
            "eye.emotion",
            Some("psd2live.native.core/eye-emotion"),
            tid,
        );
        opts.emotion = emo_prov.is_some();
        opts.emotion_strength = knob(provider_values(emo_prov), "strength", 100.0, 0.0, 200.0)?;
    }
    if include_aftershock {
        let after_prov = last_preceding(
            preceding,
            "eye.aftershock",
            Some("psd2live.native.core/eye-aftershock"),
            tid,
        );
        opts.aftershock = after_prov.is_some();
        opts.softness = knob(provider_values(after_prov), "softness", 100.0, 0.0, 200.0)?;
    }
    Ok(())
}

pub(super) fn collect_added_parameters(
    frame: &RigIR,
    declared: impl IntoIterator<Item = Parameter>,
    label: &str,
) -> Result<(Vec<Parameter>, HashSet<String>), String> {
    let mut added_params = Vec::new();
    let mut added_ids = HashSet::new();
    for p in declared {
        if let Some(existing) = frame.parameters.iter().find(|e| e.id == p.id) {
            let mut cmp = existing.clone();
            cmp.name = p.name.clone();
            if cmp != p {
                return Err(format!("Incompatible {label} parameter: {}", p.id));
            }
        } else {
            added_ids.insert(p.id.clone());
            added_params.push(p);
        }
    }
    Ok((added_params, added_ids))
}

pub(super) fn deformer_id(d: &Deformer) -> &str {
    match d {
        Deformer::Warp { id, .. } | Deformer::Rotation { id, .. } => id.as_str(),
    }
}

pub(super) fn remap_added_carriers(
    req: &Request,
    added: &[Deformer],
) -> (HashMap<String, String>, Vec<Deformer>) {
    let mut remap: HashMap<String, String> = HashMap::with_capacity(added.len());
    for c in added {
        let orig_id = deformer_id(c);
        remap.insert(
            orig_id.to_string(),
            output_id(req, &format!("shared/deformer:{orig_id}")),
        );
    }
    let remapped = added
        .iter()
        .map(|c| {
            let mut r = c.clone();
            match &mut r {
                Deformer::Warp { id, parent, .. } | Deformer::Rotation { id, parent, .. } => {
                    *id = remap[id.as_str()].clone();
                    if let Some(p) = parent {
                        if let Some(np) = remap.get(p.as_str()) {
                            *p = np.clone();
                        }
                    }
                }
            }
            r
        })
        .collect();
    (remap, remapped)
}

pub(super) fn validate_captured_lid_mesh(
    mesh: &Mesh,
    material_parent: Option<&str>,
    material_frame: Bounds,
    raw: &crate::rig_ir::MeshGeometry,
    lid: crate::eye_rig::EyeMesh,
    side: Side,
    layer_id: &str,
    motion: &FittedEyeMotion,
    cache: &ObjectCache,
    live_defaults: &HashMap<String, f32>,
    inputs: &DecodedEyeInputs,
    tid: &str,
    label: &str,
    allow_lowered_carrier: bool,
) -> Result<(bool, DrawableSpaceMapping), String> {
    let branch = collect_deformer_branch(mesh.parent.as_deref(), cache)?;
    let lowered_carrier = mesh.parent.as_deref() != material_parent;
    if lowered_carrier
        && (!allow_lowered_carrier
            || !branch.first().is_some_and(|d| match d {
                Deformer::Warp { parent, .. } | Deformer::Rotation { parent, .. } => {
                    parent.as_deref() == material_parent
                }
            }))
    {
        return Err(format!("{label} cannot migrate a fitted lid carrier: {tid}"));
    }
    let geom = mesh
        .geometry
        .as_ref()
        .ok_or_else(|| format!("Missing mesh geometry: {tid}"))?;
    if !lowered_carrier {
        let original = original_positions(&raw.positions, material_parent, material_frame);
        if !approx_eq_slice(&geom.positions, &original, 1e-4)
            || geom.uvs != raw.uvs
            || geom.indices != raw.indices
        {
            return Err(format!(
                "{label} requires the captured lid topology and positions: {tid}"
            ));
        }
        let expected = compute_lid_or_paired_grid(
            lid,
            side,
            layer_id,
            &raw.positions,
            material_frame,
            motion,
        );
        if !expected_grid_matches(&mesh.offsets, &expected) {
            return Err(format!(
                "{label} cannot migrate edited or lowered lid geometry: {tid}"
            ));
        }
    } else if geom.positions.len() != raw.positions.len()
        || geom.uvs != raw.uvs
        || geom.indices != raw.indices
    {
        return Err(format!(
            "{label} requires the captured lid topology and positions: {tid}"
        ));
    }
    let mapping = check_neutral_world(mesh, &branch, live_defaults, &raw.positions, inputs, tid)?;
    Ok((lowered_carrier, mapping))
}

pub(super) fn rest_channels(
    mesh: &Mesh,
    parameters: &[Parameter],
    open_rest_is_one: bool,
) -> (f32, f32, Rgb, Rgb) {
    let defaults = defaults_map(parameters);
    let order = crate::rig_ir::eval_scalar_channel(
        &mesh.channels,
        CHANNEL_DRAW_ORDER,
        mesh.draw_order,
        &defaults,
    );
    let rest: HashMap<String, f32> = if open_rest_is_one {
        [
            ("ParamEyeLOpen".to_string(), 1.0),
            ("ParamEyeROpen".to_string(), 1.0),
        ]
        .into_iter()
        .collect()
    } else {
        defaults
    };
    let opacity =
        crate::rig_ir::eval_scalar_channel(&mesh.channels, CHANNEL_OPACITY, mesh.opacity, &rest);
    let multiply = crate::rig_ir::eval_color_channel(
        &mesh.channels,
        CHANNEL_MULTIPLY_COLOR,
        &mesh.multiply,
        &rest,
    );
    let screen = crate::rig_ir::eval_color_channel(
        &mesh.channels,
        CHANNEL_SCREEN_COLOR,
        &mesh.screen,
        &rest,
    );
    (order, opacity, multiply, screen)
}

pub(super) fn knob(values: &Json, id: &str, default: f32, min: f32, max: f32) -> Result<f32, String> {
    let val = values
        .get(id)
        .and_then(Json::as_f64)
        .map(|v| v as f32)
        .unwrap_or(default);
    if !val.is_finite() || val < min || val > max {
        return Err(format!("Invalid eye value: {id}"));
    }
    Ok(val / 100.0)
}

pub(super) fn provider_matches_cap(cap: &Json, name: &str, alt: Option<&str>) -> bool {
    let c = cap.get("capability").and_then(Json::as_str);
    let t = cap.get("type").and_then(Json::as_str);
    c == Some(name) || alt.is_some_and(|a| t == Some(a) || c == Some(a))
}

pub(super) fn provider_has_all_targets(cap: &Json, targets: &HashSet<&str>) -> bool {
    let cap_targets: HashSet<&str> = cap
        .get("targets")
        .and_then(Json::as_arr)
        .map(|arr| {
            arr.iter()
                .filter_map(|t| t.get("id").and_then(Json::as_str))
                .collect()
        })
        .unwrap_or_default();
    targets.iter().all(|t| cap_targets.contains(t))
}

pub(super) fn provider_has_target(cap: &Json, target_id: &str) -> bool {
    cap.get("targets")
        .and_then(Json::as_arr)
        .is_some_and(|arr| {
            arr.iter()
                .any(|t| t.get("id").and_then(Json::as_str) == Some(target_id))
        })
}

pub(super) fn preceding_for<'a>(
    upstream: &'a [Json],
    scaffold: &Json,
    targets: &HashSet<&str>,
) -> Vec<&'a Json> {
    upstream
        .iter()
        .filter(|p| {
            p.get("config").and_then(|c| c.get("scaffold")) == Some(scaffold)
                && p.get("targets")
                    .and_then(Json::as_arr)
                    .is_some_and(|arr| {
                        arr.iter()
                            .filter_map(|t| t.get("id").and_then(Json::as_str))
                            .any(|id| targets.contains(id))
                    })
        })
        .collect()
}

pub(super) fn last_preceding<'a>(
    preceding: &[&'a Json],
    cap: &str,
    alt: Option<&str>,
    target_id: &str,
) -> Option<&'a Json> {
    preceding
        .iter()
        .copied()
        .rfind(|p| provider_matches_cap(p, cap, alt) && provider_has_target(p, target_id))
}

pub(super) fn target_ids(req: &Request) -> Result<Vec<String>, String> {
    let mut out = Vec::new();
    for t in req.targets() {
        if t.get("kind").and_then(Json::as_str) != Some("mesh") {
            return Err("Eye targets must be meshes".into());
        }
        let id = t
            .get("id")
            .and_then(Json::as_str)
            .ok_or("Missing target id")?;
        out.push(id.to_string());
    }
    Ok(out)
}

pub(super) fn original_positions(raw: &[f32], parent: Option<&str>, frame: Bounds) -> Vec<f32> {
    let w = frame.width().max(1e-4);
    let h = frame.height().max(1e-4);
    let mut out = Vec::with_capacity(raw.len());
    for i in 0..raw.len() {
        let v = raw[i];
        if parent.is_none() {
            out.push(v);
        } else if i % 2 == 0 {
            out.push((v - frame.left) / w);
        } else {
            out.push((v - frame.top) / h);
        }
    }
    out
}

pub(super) fn approx_eq_slice(a: &[f32], b: &[f32], eps: f32) -> bool {
    a.len() == b.len() && a.iter().zip(b.iter()).all(|(&x, &y)| (x - y).abs() <= eps)
}

pub(super) fn is_zero_offsets(offsets: &Option<KeyGrid<Vec<f32>>>) -> bool {
    match offsets {
        None => true,
        Some(g) => {
            g.axes.is_empty()
                && g.cells.len() == 1
                && g.cells[0].form.iter().all(|&v| v == 0.0)
        }
    }
}

pub(super) fn fits_and_artwork(
    inputs: &DecodedEyeInputs,
) -> (HashMap<Side, EyeFit>, HashMap<Side, EyeArtwork>) {
    let raw_fits = eye_fitting_fit(inputs);
    let mut fits = HashMap::with_capacity(raw_fits.len());
    for (side, fit) in raw_fits {
        let moved = match inputs.moves.get(&side) {
            Some(m) => fit.moved(m),
            None => fit,
        };
        fits.insert(side, moved);
    }
    let artwork = if fits.is_empty() {
        HashMap::new()
    } else {
        eye_artwork_fitting_fit(inputs, &fits)
    };
    (fits, artwork)
}

pub(super) fn build_rigs(
    fits: &HashMap<Side, EyeFit>,
    artwork: &HashMap<Side, EyeArtwork>,
    lower: f32,
    roundness: f32,
    squash: f32,
    options: &EyeOptions,
) -> HashMap<Side, EyeRig> {
    let mut out = HashMap::with_capacity(fits.len());
    for (&side, fit) in fits {
        let mut f = fit.clone();
        f.artwork = artwork.get(&side).cloned();
        out.insert(
            side,
            EyeRig::new(
                f,
                lower,
                roundness,
                squash,
                options.smile_arc,
                options.smile_push,
                options.wide_lift,
            ),
        );
    }
    out
}

pub(super) fn append_to_parameter_group(
    nodes: &[ParameterNode],
    group_id: &str,
    additions: &[ParameterNode],
) -> (Vec<ParameterNode>, bool) {
    let mut found = false;
    let mut out = Vec::with_capacity(nodes.len());
    for node in nodes {
        match node {
            ParameterNode::Param(id) => out.push(ParameterNode::Param(id.clone())),
            ParameterNode::Group {
                id,
                name,
                open,
                children,
                label,
            } => {
                if id == group_id {
                    found = true;
                    let mut next_children = children.clone();
                    next_children.extend(additions.iter().cloned());
                    out.push(ParameterNode::Group {
                        id: id.clone(),
                        name: name.clone(),
                        open: *open,
                        children: next_children,
                        label: label.clone(),
                    });
                } else {
                    let (next_children, child_found) =
                        append_to_parameter_group(children, group_id, additions);
                    if child_found {
                        found = true;
                    }
                    out.push(ParameterNode::Group {
                        id: id.clone(),
                        name: name.clone(),
                        open: *open,
                        children: next_children,
                        label: label.clone(),
                    });
                }
            }
        }
    }
    (out, found)
}

pub(super) fn append_folder_tree(
    frame: &mut RigIR,
    group_id: &str,
    group_name: &str,
    desired_order: &[String],
    added_ids: &HashSet<String>,
) {
    if added_ids.is_empty() {
        return;
    }
    let root: Vec<ParameterNode> = if frame.parameter_tree.is_empty() {
        frame
            .parameters
            .iter()
            .filter(|p| !added_ids.contains(&p.id))
            .map(|p| ParameterNode::Param(p.id.clone()))
            .collect()
    } else {
        frame.parameter_tree.clone()
    };
    let children_to_append: Vec<ParameterNode> = desired_order
        .iter()
        .filter(|id| added_ids.contains(*id))
        .map(|id| ParameterNode::Param(id.clone()))
        .collect();
    let (mut next, found) = append_to_parameter_group(&root, group_id, &children_to_append);
    if !found {
        crate::rig_ir::insert_parameter_group(
            &mut next,
            ParameterNode::Group {
                id: group_id.to_string(),
                name: group_name.to_string(),
                open: true,
                children: children_to_append,
                label: GroupLabel::None,
            },
        );
    }
    frame.parameter_tree = next;
}

pub(super) fn neutralized_shapes(
    shapes: Vec<BlendBinding<MeshShape>>,
    mesh: &Mesh,
    parameters: &[Parameter],
    open_rest_is_one: bool,
) -> Vec<BlendBinding<MeshShape>> {
    let (order, opacity, multiply, screen) = rest_channels(mesh, parameters, open_rest_is_one);
    shapes
        .into_iter()
        .map(|b| BlendBinding {
            parameter: b.parameter,
            keys: b.keys,
            neutral_index: b.neutral_index,
            limits: b.limits,
            shapes: b
                .shapes
                .into_iter()
                .map(|f| {
                    f.map(|s| MeshShape {
                        deltas: s.deltas,
                        draw_order: order,
                        opacity,
                        multiply: multiply.clone(),
                        screen: screen.clone(),
                    })
                })
                .collect(),
        })
        .collect()
}

pub(super) fn shapes_match(a: &[BlendBinding<MeshShape>], b: &[BlendBinding<MeshShape>]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b.iter()).all(|(ba, bb)| {
        ba.parameter == bb.parameter
            && ba.keys == bb.keys
            && ba.neutral_index == bb.neutral_index
            && ba.limits == bb.limits
            && ba.shapes.len() == bb.shapes.len()
            && ba.shapes.iter().zip(bb.shapes.iter()).all(|(sa, sb)| match (sa, sb) {
                (None, None) => true,
                (Some(sa), Some(sb)) => {
                    approx_eq_slice(&sa.deltas, &sb.deltas, 1e-3)
                        && (sa.draw_order - sb.draw_order).abs() <= 1e-3
                        && (sa.opacity - sb.opacity).abs() <= 1e-3
                        && sa.multiply == sb.multiply
                        && sa.screen == sb.screen
                }
                _ => false,
            })
    })
}

pub(super) fn expected_grid_matches(
    actual: &Option<KeyGrid<Vec<f32>>>,
    expected: &Option<KeyGrid<Vec<f32>>>,
) -> bool {
    if actual == expected {
        return true;
    }
    let Some(exp) = expected else {
        return false;
    };
    let Some(act) = actual else {
        return false;
    };
    exp.axes
        .iter()
        .all(|ea| act.axes.iter().any(|aa| aa.parameter == ea.parameter))
}

pub(super) fn check_neutral_world(
    mesh: &Mesh,
    branch: &[Deformer],
    defaults: &HashMap<String, f32>,
    raw_positions: &[f32],
    inputs: &DecodedEyeInputs,
    target_id: &str,
) -> Result<DrawableSpaceMapping, String> {
    let mapping = DrawableSpaceMapping::for_mesh(mesh, branch, defaults, defaults)
        .ok_or_else(|| format!("Missing drawable space mapping: {target_id}"))?;
    let geom = mesh
        .geometry
        .as_ref()
        .ok_or_else(|| format!("Missing mesh geometry: {target_id}"))?;
    let world = mapping.local_to_world(&geom.positions);
    for i in (0..world.len()).step_by(2) {
        let x = raw_positions[i];
        let y = raw_positions[i + 1];
        let (cx, cy) = match &inputs.alignment {
            Some(a) => a.canvas(x, y),
            None => (x, y),
        };
        if (world[i] - cx).abs() > 0.5 || (-world[i + 1] - cy).abs() > 0.5 {
            return Err(format!("Cannot migrate edited neutral lid frame: {target_id}"));
        }
    }
    Ok(mapping)
}

pub(super) fn compute_lid_shapes(
    lid: crate::eye_rig::EyeMesh,
    side: Side,
    layer_id: &str,
    positions: &[f32],
    frame: Bounds,
    motion: &FittedEyeMotion,
    options: &EyeOptions,
    rest: (f32, f32, &Rgb, &Rgb),
) -> Vec<BlendBinding<MeshShape>> {
    let (rest_order, rest_opacity, rest_mul, rest_scr) = rest;
    if side == Side::NONE {
        let n = positions.len() / 2;
        let owner: Vec<Option<Side>> = (0..n)
            .map(|i| motion.side_at(layer_id, positions[i * 2], positions[i * 2 + 1]))
            .collect();
        let mut sides: Vec<Side> = motion.rigs.keys().copied().collect();
        sides.sort();
        let mut out = Vec::new();
        for eye_side in sides {
            let eye = &motion.rigs[&eye_side];
            for mut shape in lid_shapes(
                lid,
                eye_side,
                positions,
                frame,
                eye,
                options,
                Some(layer_id),
                rest_order,
                rest_opacity,
                rest_mul.clone(),
                rest_scr.clone(),
            ) {
                for f in &mut shape.shapes {
                    if let Some(s) = f {
                        for i in 0..s.deltas.len() {
                            if owner[i / 2] != Some(eye_side) {
                                s.deltas[i] = 0.0;
                            }
                        }
                    }
                }
                out.push(shape);
            }
        }
        out
    } else if let Some(eye) = motion.rigs.get(&side) {
        lid_shapes(
            lid,
            side,
            positions,
            frame,
            eye,
            options,
            Some(layer_id),
            rest_order,
            rest_opacity,
            rest_mul.clone(),
            rest_scr.clone(),
        )
    } else {
        Vec::new()
    }
}

pub(super) fn compute_lid_or_paired_grid(
    lid: crate::eye_rig::EyeMesh,
    side: Side,
    layer_id: &str,
    positions: &[f32],
    frame: Bounds,
    motion: &FittedEyeMotion,
) -> Option<KeyGrid<Vec<f32>>> {
    if side == Side::NONE {
        paired_lid_grid(lid, layer_id, positions, frame, motion)
    } else {
        motion.rigs.get(&side).map(|eye| {
            lid_grid(
                lid,
                side,
                positions,
                frame,
                eye,
                &motion.options,
                Some(layer_id),
            )
        })
    }
}

pub(super) fn eye_wide_geometry(
    layer: &crate::eye_rig::SourceLayer,
    material: &crate::eye_rig::EyeTargetMaterial,
    positions: &[f32],
    motion: &FittedEyeMotion,
    options: &EyeOptions,
    inputs: &DecodedEyeInputs,
) -> Option<KeyGrid<Vec<f32>>> {
    let side = Side::from_str(&layer.side).ok()?;
    let frame = material.frame;
    let eye = motion.rigs.get(&side);
    let lid = mesh_of(&layer.tag, layer.role.as_deref());
    if let Some(lid) = lid {
        if side == Side::NONE {
            return paired_lid_grid(lid, &layer.id, positions, frame, motion);
        } else if let Some(eye) = eye {
            return Some(lid_grid(
                lid,
                side,
                positions,
                frame,
                eye,
                options,
                Some(&layer.id),
            ));
        }
    }
    if layer.tag == "IRIDES" && options.squash {
        if let Some(eye) = eye {
            let mut bottom = f32::NEG_INFINITY;
            for i in (1..positions.len()).step_by(2) {
                if positions[i] > bottom {
                    bottom = positions[i];
                }
            }
            return iris_grid(
                side,
                positions,
                frame,
                bottom,
                eye,
                options,
                material.centroid_x,
                material.centroid_y,
                inputs.jelly_squash,
                inputs.jelly_stretch,
            );
        }
    }
    None
}

pub(super) fn eye_wide_opacity(
    layer: &crate::eye_rig::SourceLayer,
    material: &crate::eye_rig::EyeTargetMaterial,
    rigs: &HashMap<Side, EyeRig>,
    options: &EyeOptions,
) -> Option<KeyGrid<ChannelValue>> {
    if !material.automatic_opacity {
        return None;
    }
    let side = Side::from_str(&layer.side).ok()?;
    let eye = rigs.get(&side);
    let swap = eye.is_some_and(|e| e.fit.closed.is_some());
    let max = if options.wide { 2.0 } else { 1.0 };
    let drawing = if material.preset && layer.tag == "EYE_CLOSE" {
        Some(drawing_opacity(side, true, swap, max))
    } else if material.preset
        && layer.tag == "EYELASH"
        && swap
        && (layer.role.is_none() || layer.role.as_deref() == Some("LOWER"))
    {
        Some(drawing_opacity(side, false, true, max))
    } else {
        None
    };
    drawing.or_else(|| eye.and_then(|e| opacity_grid(&layer.tag, layer.role.as_deref(), side, e, options)))
}

pub(super) fn run_geometry_residual(
    mesh: &Mesh,
    material_parent: Option<&str>,
    material_frame: Bounds,
    raw_geom: &crate::rig_ir::MeshGeometry,
    before: &Option<KeyGrid<Vec<f32>>>,
    after: &KeyGrid<Vec<f32>>,
    cache: &ObjectCache,
    live_defaults: &HashMap<String, f32>,
) -> Result<Option<KeyGrid<Vec<f32>>>, String> {
    let geom = mesh
        .geometry
        .as_ref()
        .ok_or("Missing mesh geometry")?;
    if geom.uvs != raw_geom.uvs || geom.indices != raw_geom.indices {
        return Err("Requires captured eye topology".into());
    }
    if mesh.parent.as_deref() != material_parent {
        return Err("Requires fitted eye's parent frame".into());
    }
    let original = original_positions(&raw_geom.positions, material_parent, material_frame);
    let unchanged = if let Some(b) = before {
        mesh.offsets.as_ref() == Some(b)
    } else {
        is_zero_offsets(&mesh.offsets)
    };
    if geom.positions == original && unchanged {
        return Ok(Some(after.clone()));
    }
    let branch = collect_deformer_branch(mesh.parent.as_deref(), cache)?;
    let mut canonical = mesh.clone();
    canonical.geometry = Some(crate::rig_ir::MeshGeometry {
        positions: original,
        uvs: geom.uvs.clone(),
        indices: geom.indices.clone(),
    });
    canonical.offsets = None;
    canonical.shapes = Vec::new();
    canonical.channels = Vec::new();
    let empty_grid = KeyGrid {
        axes: Vec::new(),
        cells: vec![KeyCell {
            coordinate: Vec::new(),
            form: vec![0.0; raw_geom.positions.len()],
        }],
    };
    let before_grid = before.as_ref().unwrap_or(&empty_grid);
    geometry_residual(
        mesh,
        &branch,
        live_defaults,
        &canonical,
        &branch,
        before_grid,
        after,
    )
}


pub(super) fn validate_scaffold_and_fitted<'a>(
    upstream: &'a [Json],
    scaffold: &Json,
    scaffold_id: &str,
    target_set: &HashSet<&str>,
    require_v2_scaffold: bool,
    scaffold_err: &str,
    fitted_id: &str,
    fitted_err: &str,
    fitted_version_err: Option<&str>,
) -> Result<(&'a Json, Vec<&'a Json>), String> {
    let scaffold_ok = upstream.iter().any(|p| {
        provider_matches_cap(p, "rig.scaffold", None)
            && p.get("instanceId").and_then(Json::as_str) == Some(scaffold_id)
            && (!require_v2_scaffold || p.get("version").and_then(Json::as_i64) == Some(2))
            && provider_has_all_targets(p, target_set)
    });
    if !scaffold_ok {
        return Err(scaffold_err.into());
    }
    let fitted = upstream
        .iter()
        .find(|p| {
            provider_matches_cap(p, "eye/fitted", None)
                && p.get("instanceId").and_then(Json::as_str) == Some(fitted_id)
                && provider_has_all_targets(p, target_set)
        })
        .ok_or_else(|| fitted_err.to_string())?;
    if let Some(ver_err) = fitted_version_err {
        let fv = fitted.get("version").and_then(Json::as_i64).unwrap_or(0);
        if !(1..=4).contains(&fv) {
            return Err(ver_err.into());
        }
    }
    let preceding = preceding_for(upstream, scaffold, target_set);
    Ok((fitted, preceding))
}

pub(super) fn scale_shapes_for_lowered_carrier(
    shapes: Vec<BlendBinding<MeshShape>>,
    mapping: &DrawableSpaceMapping,
    material_parent: Option<&str>,
    material_frame: Bounds,
) -> Vec<BlendBinding<MeshShape>> {
    let corners = mapping.local_to_world(&[0.0, 0.0, 1.0, 1.0]);
    let cw = (corners[2] - corners[0]).abs().max(1e-4);
    let ch = (corners[3] - corners[1]).abs().max(1e-4);
    let rw = if material_parent.is_none() {
        1.0
    } else {
        material_frame.width()
    };
    let rh = if material_parent.is_none() {
        1.0
    } else {
        material_frame.height()
    };
    let sx = rw / cw;
    let sy = rh / ch;
    shapes
        .into_iter()
        .map(|b| BlendBinding {
            parameter: b.parameter,
            keys: b.keys,
            neutral_index: b.neutral_index,
            limits: b.limits,
            shapes: b
                .shapes
                .into_iter()
                .map(|f| {
                    f.map(|s| MeshShape {
                        deltas: s
                            .deltas
                            .iter()
                            .enumerate()
                            .map(|(k, &v)| v * if k % 2 == 0 { sx } else { sy })
                            .collect(),
                        draw_order: s.draw_order,
                        opacity: s.opacity,
                        multiply: s.multiply,
                        screen: s.screen,
                    })
                })
                .collect(),
        })
        .collect()
}
