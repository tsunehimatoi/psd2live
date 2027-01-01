//! Shared Cubism JSON sidecar parsers, companion discovery, and role/hit-area helpers.
//!
//! Deduplicates `.cdi3.json`, `.physics3.json`, `.pose3.json`, `.userdata3.json`, `.exp3.json`,
//! and `.motion3.json` loading across `.model3.json` manifest and bare `.moc3` discovery paths.

use crate::cubism::archive::{parent_rel, Bundle};
use crate::cubism::json::JsonValue;
use crate::expression::{Blend as ExprBlend, Expression};
use crate::pose::PoseGroup;
use crate::rig::*;
use std::cmp::Reverse;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::ffi::CString;

/// Companion assets gathered from either a `.model3.json` manifest or bare `.moc3` discovery.
pub(super) struct CompanionAssets {
    pub textures: Vec<Texture>,
    pub physics_fps: f32,
    pub physics: Vec<PhysicsGroup>,
    pub initial_gravity: (f32, f32),
    pub initial_wind: (f32, f32),
    pub clips: Vec<Clip>,
    pub clip_sounds: Vec<CString>,
    pub roles: Vec<Role>,
    pub gui: Option<Gui>,
    pub expressions: Vec<Expression>,
    pub hit_areas: Vec<(String, String, Vec<usize>)>,
    pub user_data: Vec<(usize, String)>,
    pub poses: Vec<PoseGroup>,
    pub pose_fade_in: f32,
    pub layout: Vec<(CString, f32)>,
    pub layout_meta: Vec<(String, String)>,
}

impl CompanionAssets {
    pub fn new(snaps: Vec<(usize, Vec<f32>)>) -> Self {
        Self {
            textures: Vec::new(),
            physics_fps: 0.0,
            physics: Vec::new(),
            initial_gravity: (0.0, -1.0),
            initial_wind: (0.0, 0.0),
            clips: Vec::new(),
            clip_sounds: Vec::new(),
            roles: Vec::new(),
            gui: (!snaps.is_empty()).then(|| Gui {
                snaps,
                joysticks: Vec::new(),
                nodes: Vec::new(),
            }),
            expressions: Vec::new(),
            hit_areas: Vec::new(),
            user_data: Vec::new(),
            poses: Vec::new(),
            pose_fade_in: 0.5,
            layout: Vec::new(),
            layout_meta: Vec::new(),
        }
    }
}

pub(super) fn c_string_clean(text: &str) -> CString {
    CString::new(text.replace('\0', "")).unwrap()
}

pub(super) fn png_dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    if bytes.len() < 24 || &bytes[..8] != b"\x89PNG\r\n\x1a\n" || &bytes[12..16] != b"IHDR" {
        return None;
    }
    let w = u32::from_be_bytes([bytes[16], bytes[17], bytes[18], bytes[19]]);
    let h = u32::from_be_bytes([bytes[20], bytes[21], bytes[22], bytes[23]]);
    (w > 0 && h > 0).then_some((w, h))
}

pub(super) fn strip_case_insensitive_suffix<'a>(s: &'a str, suffix: &str) -> Option<&'a str> {
    let split = s.len().checked_sub(suffix.len())?;
    if s.as_bytes()[split..].eq_ignore_ascii_case(suffix.as_bytes()) {
        s.get(..split)
    } else {
        None
    }
}

pub(crate) fn clean_expression_id(raw_name: &str, file_rel: &str, moc_stem: &str, idx: usize) -> String {
    if !raw_name.is_empty()
        && !raw_name.contains('/')
        && !raw_name.contains('\\')
        && strip_case_insensitive_suffix(raw_name, ".json").is_none()
    {
        return raw_name.to_string();
    }
    let source = if !raw_name.is_empty() { raw_name } else { file_rel };
    let base = source.rsplit(['/', '\\']).next().unwrap_or(source);
    let mut stem = strip_case_insensitive_suffix(base, ".exp3.json")
        .or_else(|| strip_case_insensitive_suffix(base, ".json"))
        .unwrap_or(base);
    if !moc_stem.is_empty()
        && stem.len() > moc_stem.len() + 1
        && stem.as_bytes()[..moc_stem.len()].eq_ignore_ascii_case(moc_stem.as_bytes())
        && stem.as_bytes()[moc_stem.len()] == b'.'
    {
        if let Some(rest) = stem.get(moc_stem.len() + 1..) {
            stem = rest;
        }
    }
    if stem.is_empty() {
        format!("exp_{idx}")
    } else {
        stem.to_string()
    }
}

pub(super) fn deduplicate_id(candidate: String, idx: usize, used: &mut HashSet<String>) -> String {
    if used.insert(candidate.clone()) {
        return candidate;
    }
    let mut n = idx;
    loop {
        let alt = format!("{candidate}_{n}");
        if used.insert(alt.clone()) {
            return alt;
        }
        n += 1;
    }
}

fn read_json(bundle: &Bundle, path: &str) -> Option<JsonValue> {
    let bytes = bundle.read(path)?;
    JsonValue::parse(&bytes).ok()
}

pub(super) fn load_display_info(
    bundle: &Bundle,
    path: &str,
    parameters: &mut [Parameter],
    parts: &mut [Part],
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
    snaps: Vec<(usize, Vec<f32>)>,
) -> Option<Gui> {
    let cdi = read_json(bundle, path)?;
    Some(parse_cdi3(&cdi, parameters, parts, param_by_id, part_by_id, snaps))
}

pub(super) fn load_physics(
    bundle: &Bundle,
    path: &str,
    param_by_id: &HashMap<String, usize>,
    assets: &mut CompanionAssets,
) {
    let Some(phys_json) = read_json(bundle, path) else { return };
    let (fps, gravity, wind, groups) = parse_physics3(&phys_json, param_by_id);
    assets.physics_fps = fps;
    assets.initial_gravity = gravity;
    assets.initial_wind = wind;
    assets.physics = groups;
}

pub(super) fn load_pose(
    bundle: &Bundle,
    path: &str,
    part_by_id: &HashMap<String, usize>,
    assets: &mut CompanionAssets,
) {
    let Some(pose_json) = read_json(bundle, path) else { return };
    let (fade, parsed_poses) = parse_pose3(&pose_json, part_by_id);
    assets.pose_fade_in = fade;
    assets.poses = parsed_poses;
}

pub(super) fn load_userdata(
    bundle: &Bundle,
    path: &str,
    mesh_by_id: &HashMap<String, usize>,
    assets: &mut CompanionAssets,
) {
    let Some(ud_json) = read_json(bundle, path) else { return };
    assets.user_data = parse_userdata3(&ud_json, mesh_by_id);
}

#[allow(clippy::too_many_arguments)]
pub(super) fn load_expression_entry(
    bundle: &Bundle,
    path: &str,
    raw_name: &str,
    file_rel: &str,
    moc_stem: &str,
    idx: usize,
    param_by_id: &HashMap<String, usize>,
    used_exp_ids: &mut HashSet<String>,
    assets: &mut CompanionAssets,
) {
    let Some(exp_json) = read_json(bundle, path) else { return };
    let base_id = clean_expression_id(raw_name, file_rel, moc_stem, idx);
    let id = deduplicate_id(base_id, idx, used_exp_ids);
    let display_name = if !raw_name.is_empty() { raw_name } else { &id };
    assets.expressions.push(parse_exp3(&exp_json, &id, display_name, param_by_id));
}

#[allow(clippy::too_many_arguments)]
pub(super) fn load_motion_entry(
    bundle: &Bundle,
    path: &str,
    base_id: String,
    display_name: String,
    group_name: String,
    entry_idx: usize,
    fade_in_override: Option<f32>,
    fade_out_override: Option<f32>,
    sound: &str,
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
    used_clip_ids: &mut HashSet<String>,
    assets: &mut CompanionAssets,
) {
    let Some(motion_json) = read_json(bundle, path) else { return };
    let id = deduplicate_id(base_id, entry_idx, used_clip_ids);
    let clip = parse_motion3(
        &motion_json,
        id,
        display_name,
        group_name,
        fade_in_override,
        fade_out_override,
        param_by_id,
        part_by_id,
    );
    assets.clips.push(clip);
    assets.clip_sounds.push(c_string_clean(sound));
}

pub(super) fn add_or_merge_role(roles: &mut Vec<Role>, name: &str, indices: Vec<usize>) {
    if let Some(existing) = roles.iter_mut().find(|r| r.role == name) {
        for idx in indices {
            if !existing.parameters.contains(&idx) {
                existing.parameters.push(idx);
            }
        }
    } else {
        roles.push(Role { role: name.to_string(), parameters: indices });
    }
}

pub(super) fn populate_standard_cubism_roles(roles: &mut Vec<Role>, param_by_id: &HashMap<String, usize>) {
    const DEFAULTS: &[(&str, &[&str])] = &[
        ("EyeBlink", &["ParamEyeLOpen", "ParamEyeROpen", "PARAM_EYE_L_OPEN", "PARAM_EYE_R_OPEN"]),
        ("LipSync", &["ParamMouthOpenY", "PARAM_MOUTH_OPEN_Y"]),
        ("Breath", &["ParamBreath", "PARAM_BREATH"]),
        ("AngleX", &["ParamAngleX", "PARAM_ANGLE_X"]),
        ("AngleY", &["ParamAngleY", "PARAM_ANGLE_Y"]),
        ("AngleZ", &["ParamAngleZ", "PARAM_ANGLE_Z"]),
        ("BodyAngleX", &["ParamBodyAngleX", "PARAM_BODY_ANGLE_X"]),
        ("EyeBallX", &["ParamEyeBallX", "PARAM_EYE_BALL_X"]),
        ("EyeBallY", &["ParamEyeBallY", "PARAM_EYE_BALL_Y"]),
    ];
    for &(role_name, candidates) in DEFAULTS {
        if roles.iter().any(|r| r.role == role_name) {
            continue;
        }
        let found: Vec<usize> = candidates
            .iter()
            .filter_map(|id| param_by_id.get(*id).copied())
            .collect();
        if !found.is_empty() {
            roles.push(Role { role: role_name.to_string(), parameters: found });
        }
    }
}

/// Clusters visible meshes into basic Head / Body / Hand hit areas when a legacy Cubism model defines none.
pub(super) fn populate_fallback_hit_areas(
    hit_areas: &mut Vec<(String, String, Vec<usize>)>,
    meshes: &[Mesh],
    parts: &[Part],
) {
    let mut part_for_mesh: Vec<Option<&str>> = vec![None; meshes.len()];
    for part in parts {
        let label = if !part.name.is_empty() { part.name.as_str() } else { part.id.as_str() };
        for child in &part.children {
            if let Child::Mesh(m) = *child {
                if m < part_for_mesh.len() {
                    part_for_mesh[m] = Some(label);
                }
            }
        }
    }
    let mut head = Vec::new();
    let mut body = Vec::new();
    let mut hand = Vec::new();
    for (m, mesh) in meshes.iter().enumerate() {
        if !mesh.visible {
            continue;
        }
        let hay = format!(
            "{} {} {}",
            mesh.id.to_ascii_lowercase(),
            mesh.name.to_ascii_lowercase(),
            part_for_mesh[m].unwrap_or("").to_ascii_lowercase()
        );
        if hay.contains("hand") || hay.contains("arm") || hay.contains("finger") || hay.contains("手") || hay.contains("腕") {
            hand.push(m);
        } else if hay.contains("head") || hay.contains("face") || hay.contains("hair") || hay.contains("eye")
            || hay.contains("cheek") || hay.contains("ear") || hay.contains("顔") || hay.contains("頭") || hay.contains("髪")
        {
            head.push(m);
        } else if hay.contains("body") || hay.contains("chest") || hay.contains("bust") || hay.contains("cloth")
            || hay.contains("shirt") || hay.contains("skirt") || hay.contains("neck") || hay.contains("torso")
            || hay.contains("体") || hay.contains("服") || hay.contains("胸")
        {
            body.push(m);
        }
    }
    if !head.is_empty() {
        hit_areas.push(("HitAreaHead".to_string(), "Head".to_string(), head));
    }
    if !body.is_empty() {
        hit_areas.push(("HitAreaBody".to_string(), "Body".to_string(), body));
    }
    if !hand.is_empty() {
        hit_areas.push(("HitAreaHand".to_string(), "Hand".to_string(), hand));
    }
}

fn parse_cdi3(
    cdi: &JsonValue,
    parameters: &mut [Parameter],
    parts: &mut [Part],
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
    snaps: Vec<(usize, Vec<f32>)>,
) -> Gui {
    let mut group_order: Vec<(String, String)> = Vec::new();
    let mut group_members: HashMap<String, Vec<usize>> = HashMap::new();
    let mut ungrouped: Vec<usize> = Vec::new();

    if let Some(groups) = cdi.get("ParameterGroups").and_then(JsonValue::as_array) {
        for g in groups {
            if let Some(id) = g.str_field("Id") {
                let name = g.str_field("Name").filter(|s| !s.is_empty()).unwrap_or(id);
                group_order.push((id.to_string(), name.to_string()));
            }
        }
    }

    let mut seen_param = vec![false; parameters.len()];
    if let Some(params) = cdi.get("Parameters").and_then(JsonValue::as_array) {
        for entry in params {
            let Some(id) = entry.str_field("Id") else { continue };
            let Some(&p_idx) = param_by_id.get(id) else { continue };
            if let Some(name) = entry.str_field("Name").filter(|s| !s.is_empty()) {
                parameters[p_idx].name = name.to_string();
            }
            seen_param[p_idx] = true;
            let gid = entry.str_field("GroupId").unwrap_or("");
            if !gid.is_empty() && group_order.iter().any(|(g, _)| g == gid) {
                group_members.entry(gid.to_string()).or_default().push(p_idx);
            } else {
                ungrouped.push(p_idx);
            }
        }
    }
    for (p_idx, &seen) in seen_param.iter().enumerate() {
        if !seen {
            ungrouped.push(p_idx);
        }
    }

    if let Some(part_arr) = cdi.get("Parts").and_then(JsonValue::as_array) {
        for entry in part_arr {
            let Some(id) = entry.str_field("Id") else { continue };
            let Some(&part_idx) = part_by_id.get(id) else { continue };
            if let Some(name) = entry.str_field("Name").filter(|s| !s.is_empty()) {
                parts[part_idx].name = name.to_string();
            }
        }
    }

    let mut joysticks: Vec<(usize, usize)> = Vec::new();
    if let Some(comb) = cdi.get("CombinedParameters").and_then(JsonValue::as_array) {
        for pair in comb {
            if let Some(arr) = pair.as_array() {
                if arr.len() >= 2 {
                    if let (Some(a), Some(b)) = (
                        arr[0].as_str().and_then(|id| param_by_id.get(id).copied()),
                        arr[1].as_str().and_then(|id| param_by_id.get(id).copied()),
                    ) {
                        joysticks.push((a, b));
                    }
                }
            }
        }
    }

    let mut nodes: Vec<GuiNode> = Vec::new();
    for (gid, gname) in &group_order {
        let members = group_members.get(gid).map_or(&[][..], |v| &v[..]);
        nodes.push(GuiNode {
            parameter: None,
            id: gid.clone(),
            name: gname.clone(),
            open: true,
            label: GuiLabel::None,
            children: members.len(),
        });
        for &p_idx in members {
            nodes.push(GuiNode {
                parameter: Some(p_idx),
                id: parameters[p_idx].id.clone(),
                name: parameters[p_idx].name.clone(),
                open: true,
                label: GuiLabel::None,
                children: 0,
            });
        }
    }
    for p_idx in ungrouped {
        nodes.push(GuiNode {
            parameter: Some(p_idx),
            id: parameters[p_idx].id.clone(),
            name: parameters[p_idx].name.clone(),
            open: true,
            label: GuiLabel::None,
            children: 0,
        });
    }

    Gui { snaps, joysticks, nodes }
}

fn parse_physics3(phys: &JsonValue, param_by_id: &HashMap<String, usize>) -> (f32, (f32, f32), (f32, f32), Vec<PhysicsGroup>) {
    let mut fps = 0.0f32;
    let mut gravity = (0.0f32, -1.0f32);
    let mut wind = (0.0f32, 0.0f32);
    let mut names: HashMap<String, String> = HashMap::new();
    if let Some(meta) = phys.get("Meta") {
        fps = meta.f32_field("Fps").unwrap_or(0.0).max(0.0);
        if let Some(g) = meta.get("EffectiveForces").and_then(|e| e.get("Gravity")) {
            gravity = (g.f32_field("X").unwrap_or(0.0), g.f32_field("Y").unwrap_or(-1.0));
        }
        if let Some(w) = meta.get("EffectiveForces").and_then(|e| e.get("Wind")) {
            wind = (w.f32_field("X").unwrap_or(0.0), w.f32_field("Y").unwrap_or(0.0));
        }
        if let Some(dict) = meta.get("PhysicsDictionary").and_then(JsonValue::as_array) {
            for d in dict {
                if let (Some(id), Some(name)) = (d.str_field("Id"), d.str_field("Name")) {
                    names.insert(id.to_string(), name.to_string());
                }
            }
        }
    }

    let parse_input_source = |s: Option<&str>| -> PhysicsSource {
        match s {
            Some("Y") => PhysicsSource::Y,
            Some("Angle") => PhysicsSource::Angle,
            _ => PhysicsSource::X,
        }
    };
    let parse_output_source = |s: Option<&str>| -> PhysicsSource {
        match s {
            Some("X") => PhysicsSource::X,
            Some("Y") => PhysicsSource::Y,
            _ => PhysicsSource::Angle,
        }
    };

    let mut groups = Vec::new();
    if let Some(settings) = phys.get("PhysicsSettings").and_then(JsonValue::as_array) {
        for (idx, g) in settings.iter().enumerate() {
            let id = g.str_field("Id").map_or_else(|| format!("PhysicsSetting{}", idx + 1), str::to_string);
            let name = names.get(&id).cloned().unwrap_or_else(|| id.clone());

            let mut inputs = Vec::new();
            if let Some(in_arr) = g.get("Input").and_then(JsonValue::as_array) {
                for inp in in_arr {
                    let pid = inp.get("Source").and_then(|s| s.str_field("Id")).or_else(|| inp.str_field("Id"));
                    let Some(pid) = pid else { continue };
                    let Some(&parameter) = param_by_id.get(pid) else { continue };
                    inputs.push(PhysicsInput {
                        parameter,
                        weight: inp.f32_field("Weight").unwrap_or(0.0),
                        source: parse_input_source(inp.str_field("Type")),
                        reflect: inp.bool_field("Reflect").unwrap_or(false),
                    });
                }
            }

            let mut outputs = Vec::new();
            if let Some(out_arr) = g.get("Output").and_then(JsonValue::as_array) {
                for out in out_arr {
                    let pid = out.get("Destination").and_then(|d| d.str_field("Id")).or_else(|| out.str_field("Id"));
                    let Some(pid) = pid else { continue };
                    let Some(&parameter) = param_by_id.get(pid) else { continue };
                    outputs.push(PhysicsOutput {
                        parameter,
                        vertex: out.get("VertexIndex").and_then(JsonValue::as_usize).unwrap_or(1),
                        scale: out.f32_field("Scale").unwrap_or(1.0),
                        weight: out.f32_field("Weight").unwrap_or(0.0),
                        source: parse_output_source(out.str_field("Type")),
                        reflect: out.bool_field("Reflect").unwrap_or(false),
                    });
                }
            }

            let mut segments = Vec::new();
            if let Some(verts) = g.get("Vertices").and_then(JsonValue::as_array) {
                for v in verts.iter().skip(1) {
                    segments.push(PhysicsSegment {
                        length: v.f32_field("Radius").unwrap_or(0.0),
                        mobility: v.f32_field("Mobility").unwrap_or(1.0),
                        delay: v.f32_field("Delay").unwrap_or(1.0),
                        acceleration: v.f32_field("Acceleration").unwrap_or(1.0),
                    });
                }
            }

            let norm = g.get("Normalization");
            let pos = norm.and_then(|n| n.get("Position"));
            let ang = norm.and_then(|n| n.get("Angle"));
            let normalization = Normalization {
                position_min: pos.and_then(|p| p.f32_field("Minimum")).unwrap_or(0.0),
                position_default: pos.and_then(|p| p.f32_field("Default")).unwrap_or(0.0),
                position_max: pos.and_then(|p| p.f32_field("Maximum")).unwrap_or(0.0),
                angle_min: ang.and_then(|a| a.f32_field("Minimum")).unwrap_or(0.0),
                angle_default: ang.and_then(|a| a.f32_field("Default")).unwrap_or(0.0),
                angle_max: ang.and_then(|a| a.f32_field("Maximum")).unwrap_or(0.0),
            };

            groups.push(PhysicsGroup { id, name, inputs, outputs, segments, normalization });
        }
    }
    (fps, gravity, wind, groups)
}

fn parse_pose3(pose_json: &JsonValue, part_by_id: &HashMap<String, usize>) -> (f32, Vec<PoseGroup>) {
    let fade = pose_json.f32_field("FadeInTime").filter(|&f| f >= 0.0).unwrap_or(0.5);
    let mut groups = Vec::new();
    if let Some(arr) = pose_json.get("Groups").and_then(JsonValue::as_array) {
        for group_val in arr {
            let Some(entries_arr) = group_val.as_array() else { continue };
            let mut entries = Vec::new();
            for item in entries_arr {
                let Some(id) = item.str_field("Id") else { continue };
                let Some(&part_idx) = part_by_id.get(id) else { continue };
                let links = item
                    .get("Link")
                    .and_then(JsonValue::as_array)
                    .map(|larr| {
                        larr.iter()
                            .filter_map(|l| l.as_str().and_then(|lid| part_by_id.get(lid).copied()))
                            .collect()
                    })
                    .unwrap_or_default();
                entries.push((part_idx, links));
            }
            if !entries.is_empty() {
                groups.push(PoseGroup { entries });
            }
        }
    }
    (fade, groups)
}

fn parse_userdata3(ud_json: &JsonValue, mesh_by_id: &HashMap<String, usize>) -> Vec<(usize, String)> {
    let mut out = Vec::new();
    if let Some(arr) = ud_json.get("UserData").and_then(JsonValue::as_array) {
        for entry in arr {
            let target = entry.str_field("Target").unwrap_or("ArtMesh");
            if target != "ArtMesh" {
                continue;
            }
            let (Some(id), Some(val)) = (entry.str_field("Id"), entry.str_field("Value")) else { continue };
            if let Some(&mesh_idx) = mesh_by_id.get(id) {
                out.push((mesh_idx, val.to_string()));
            }
        }
    }
    out
}

fn parse_exp3(exp_json: &JsonValue, id: &str, name: &str, param_by_id: &HashMap<String, usize>) -> Expression {
    let fade_in = exp_json.f32_field("FadeInTime").filter(|&v| v >= 0.0).unwrap_or(1.0);
    let fade_out = exp_json.f32_field("FadeOutTime").filter(|&v| v >= 0.0).unwrap_or(1.0);
    let mut parameters = Vec::new();
    if let Some(arr) = exp_json.get("Parameters").and_then(JsonValue::as_array) {
        for item in arr {
            let Some(pid) = item.str_field("Id") else { continue };
            let Some(&p_idx) = param_by_id.get(pid) else { continue };
            let val = item.f32_field("Value").unwrap_or(0.0);
            let blend = match item.str_field("Blend").unwrap_or("Add") {
                "Multiply" => ExprBlend::Multiply,
                "Overwrite" => ExprBlend::Overwrite,
                _ => ExprBlend::Add,
            };
            parameters.push((p_idx, blend, val));
        }
    }
    Expression { id: id.to_string(), name: name.to_string(), fade_in, fade_out, parameters }
}

#[allow(clippy::too_many_arguments)]
fn parse_motion3(
    motion_json: &JsonValue,
    id: String,
    name: String,
    group: String,
    fade_in_override: Option<f32>,
    fade_out_override: Option<f32>,
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
) -> Clip {
    let meta = motion_json.get("Meta");
    let duration = meta.and_then(|m| m.f32_field("Duration")).unwrap_or(0.0).max(0.0);
    let fps = meta.and_then(|m| m.f32_field("Fps")).unwrap_or(30.0).max(1.0);
    let looping = meta.and_then(|m| m.bool_field("Loop")).unwrap_or(false);
    let fade_in = fade_in_override.or_else(|| meta.and_then(|m| m.f32_field("FadeInTime")).filter(|&v| v >= 0.0));
    let fade_out = fade_out_override.or_else(|| meta.and_then(|m| m.f32_field("FadeOutTime")).filter(|&v| v >= 0.0));

    let mut curves = Vec::new();
    let mut extras = ClipExtras::default();

    if let Some(curves_arr) = motion_json.get("Curves").and_then(JsonValue::as_array) {
        for c in curves_arr {
            let target = c.str_field("Target").unwrap_or("Parameter");
            let Some(cid) = c.str_field("Id") else { continue };
            let Some(seg_vals) = c.get("Segments").and_then(JsonValue::as_array) else { continue };
            let nums: Vec<f32> = seg_vals.iter().filter_map(JsonValue::as_f32).collect();
            let Some((start_time, start_value, segments)) = parse_motion_segments(&nums) else { continue };
            let c_fade_in = c.f32_field("FadeInTime").filter(|&v| v >= 0.0);
            let c_fade_out = c.f32_field("FadeOutTime").filter(|&v| v >= 0.0);

            match target {
                "Parameter" => {
                    let Some(&p_idx) = param_by_id.get(cid) else { continue };
                    let curve_index = curves.len();
                    curves.push(Curve { parameter: p_idx, start_time, start_value, segments });
                    if c_fade_in.is_some() || c_fade_out.is_some() {
                        extras.fades.push((curve_index, c_fade_in, c_fade_out));
                    }
                }
                "PartOpacity" => {
                    let Some(&part_idx) = part_by_id.get(cid) else { continue };
                    extras.curves.push(TargetCurve {
                        target: CurveTarget::PartOpacity(part_idx),
                        fade_in: c_fade_in,
                        fade_out: c_fade_out,
                        curve: Curve { parameter: 0, start_time, start_value, segments },
                    });
                }
                "Model" => {
                    let target_kind = match cid {
                        "Opacity" => Some(CurveTarget::ModelOpacity),
                        "EyeBlink" => Some(CurveTarget::EyeBlink),
                        "LipSync" => Some(CurveTarget::LipSync),
                        _ => None,
                    };
                    if let Some(tk) = target_kind {
                        extras.curves.push(TargetCurve {
                            target: tk,
                            fade_in: c_fade_in,
                            fade_out: c_fade_out,
                            curve: Curve { parameter: 0, start_time, start_value, segments },
                        });
                    }
                }
                _ => {}
            }
        }
    }

    if let Some(ud_arr) = motion_json.get("UserData").and_then(JsonValue::as_array) {
        for u in ud_arr {
            let time = u.f32_field("Time").unwrap_or(0.0);
            if let Some(val) = u.str_field("Value") {
                extras.events.push((time, val.to_string()));
            }
        }
        extras.events.sort_by(|a, b| a.0.total_cmp(&b.0));
    }

    Clip { id, name, group, duration, fps, looping, fade_in, fade_out, curves, extras }
}

fn parse_motion_segments(nums: &[f32]) -> Option<(f32, f32, Vec<Segment>)> {
    if nums.len() < 2 {
        return None;
    }
    let start_time = nums[0];
    let start_value = nums[1];
    let mut segments = Vec::new();
    let mut i = 2usize;
    while i < nums.len() {
        let kind = nums[i] as i32;
        match kind {
            0 if i + 2 < nums.len() => {
                segments.push(Segment::Linear { time: nums[i + 1], value: nums[i + 2] });
                i += 3;
            }
            1 if i + 6 < nums.len() => {
                segments.push(Segment::Bezier {
                    c1: (nums[i + 1], nums[i + 2]),
                    c2: (nums[i + 3], nums[i + 4]),
                    time: nums[i + 5],
                    value: nums[i + 6],
                });
                i += 7;
            }
            2 if i + 2 < nums.len() => {
                segments.push(Segment::Stepped { time: nums[i + 1], value: nums[i + 2] });
                i += 3;
            }
            3 if i + 2 < nums.len() => {
                segments.push(Segment::InverseStepped { time: nums[i + 1], value: nums[i + 2] });
                i += 3;
            }
            _ => break,
        }
    }
    Some((start_time, start_value, segments))
}

fn rel_from_base<'a>(path: &'a str, base_dir: &str) -> &'a str {
    if base_dir.is_empty() {
        path
    } else {
        path.strip_prefix(base_dir)
            .and_then(|s| s.strip_prefix('/'))
            .unwrap_or(path)
    }
}

pub(super) fn stem_matches_moc(stem: &str, moc_stem: &str) -> bool {
    if moc_stem.is_empty() {
        return false;
    }
    let stem_lower = stem.to_ascii_lowercase();
    let moc_lower = moc_stem.to_ascii_lowercase();
    if stem_lower == moc_lower {
        return true;
    }
    stem_lower
        .strip_prefix(&moc_lower)
        .and_then(|rest| rest.chars().next())
        .is_some_and(|c| matches!(c, '.' | '_' | '-' | ' '))
}

pub(super) fn pick_companion_json(
    scoped: &[String],
    base_dir: &str,
    moc_stem: &str,
    suffix: &str,
    restrict_to_stem: bool,
) -> Option<String> {
    let exact_name = format!("{moc_stem}{suffix}").to_ascii_lowercase();
    let mut best: Option<(u8, usize, String)> = None;
    for path in scoped {
        let lower = path.to_ascii_lowercase();
        if !lower.ends_with(suffix) {
            continue;
        }
        let rel = rel_from_base(path, base_dir);
        let depth = rel.matches('/').count();
        let fname = rel.rsplit('/').next().unwrap_or(rel).to_ascii_lowercase();
        if restrict_to_stem && (moc_stem.is_empty() || depth != 0 || fname != exact_name) {
            continue;
        }
        let rank = if depth == 0 && fname == exact_name {
            0
        } else if depth == 0 {
            1
        } else if fname == exact_name {
            2
        } else {
            3
        };
        let replace = match &best {
            None => true,
            Some((br, bd, bp)) => (rank, depth, path.as_str()) < (*br, *bd, bp.as_str()),
        };
        if replace {
            best = Some((rank, depth, path.clone()));
        }
    }
    best.map(|(_, _, p)| p)
}

pub(crate) fn texture_sort_key(rel_path: &str) -> (u32, String) {
    let fname = rel_path.rsplit('/').next().unwrap_or(rel_path);
    let stem = strip_case_insensitive_suffix(fname, ".png").unwrap_or(fname);
    // Extract trailing digits (e.g. `texture_00` -> 0, `texture_01` -> 1) so pages align with drawable texture indices.
    let digit_start = stem.trim_end_matches(|c: char| c.is_ascii_digit()).len();
    let num = stem
        .get(digit_start..)
        .filter(|s| !s.is_empty())
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(u32::MAX);
    (num, rel_path.to_ascii_lowercase())
}

pub(crate) fn discover_moc_textures(
    scoped: &[String],
    base_dir: &str,
    moc_stem: &str,
    restrict_to_stem: bool,
) -> Vec<String> {
    let stem_prefix = format!("{}.", moc_stem.to_ascii_lowercase());
    let mut tier0: BTreeMap<String, (u64, Vec<String>)> = BTreeMap::new(); // `<stem>.<digits>/*.png` grouped by dir
    let mut tier1: BTreeMap<String, Vec<String>> = BTreeMap::new(); // `textures/*.png`, `texture/*.png`, or `<any>/texture_*.png` grouped by dir
    let mut tier2: Vec<String> = Vec::new(); // direct sibling `*.png`

    for path in scoped {
        let lower = path.to_ascii_lowercase();
        if !lower.ends_with(".png") {
            continue;
        }
        let rel = rel_from_base(path, base_dir);
        let rel_lower = rel.to_ascii_lowercase();
        if let Some((first_dir, rest)) = rel_lower.split_once('/') {
            if !rest.contains('/') {
                if !moc_stem.is_empty() && first_dir.starts_with(&stem_prefix) {
                    let res_str = &first_dir[stem_prefix.len()..];
                    if !res_str.is_empty() && res_str.chars().all(|c| c.is_ascii_digit()) {
                        let res = res_str.parse::<u64>().unwrap_or(0);
                        tier0
                            .entry(first_dir.to_string())
                            .or_insert_with(|| (res, Vec::new()))
                            .1
                            .push(path.clone());
                        continue;
                    }
                }
                if restrict_to_stem {
                    let fname = rel.rsplit('/').next().unwrap_or(rel);
                    let fstem = strip_case_insensitive_suffix(fname, ".png").unwrap_or(fname);
                    if (first_dir == "textures" || first_dir == "texture")
                        && stem_matches_moc(fstem, moc_stem)
                    {
                        tier1
                            .entry(first_dir.to_string())
                            .or_default()
                            .push(path.clone());
                    }
                    continue;
                }
                if first_dir == "textures"
                    || first_dir == "texture"
                    || rest.starts_with("texture")
                {
                    tier1
                        .entry(first_dir.to_string())
                        .or_default()
                        .push(path.clone());
                    continue;
                }
            } else if !restrict_to_stem
                && rest.rsplit('/').next().is_some_and(|f| f.starts_with("texture"))
            {
                let rel_dir = parent_rel(&rel_lower).to_string();
                tier1.entry(rel_dir).or_default().push(path.clone());
                continue;
            }
        } else {
            if restrict_to_stem {
                let fstem = strip_case_insensitive_suffix(rel, ".png").unwrap_or(rel);
                if !stem_matches_moc(fstem, moc_stem) {
                    continue;
                }
            }
            tier2.push(path.clone());
        }
    }

    let mut chosen = if !tier0.is_empty() {
        tier0
            .into_iter()
            .min_by_key(|(dir, (res, _))| (Reverse(*res), dir.clone()))
            .map(|(_, (_, paths))| paths)
            .unwrap_or_default()
    } else if !tier1.is_empty() {
        tier1
            .into_iter()
            .min_by_key(|(dir, _)| {
                let name_rank: u8 = if dir == "textures" {
                    0
                } else if dir == "texture" {
                    1
                } else {
                    2
                };
                let depth = dir.matches('/').count();
                let res = dir
                    .rsplit('.')
                    .next()
                    .filter(|s| !s.is_empty() && s.chars().all(|c| c.is_ascii_digit()))
                    .and_then(|s| s.parse::<u64>().ok())
                    .unwrap_or(0);
                (name_rank, depth, Reverse(res), dir.clone())
            })
            .map(|(_, paths)| paths)
            .unwrap_or_default()
    } else {
        tier2
    };
    chosen.sort_by_key(|p| texture_sort_key(p));
    chosen
}
