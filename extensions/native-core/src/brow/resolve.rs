//! Shared brow request parsing, upstream provider resolution, parameter registration, and hashing.

use super::shape::{BrowFit, Side, BROW_SAMPLES};
use crate::rig_ir::{
    decode_rig_binary, encode_rig_binary, Canvas, Deformer, GroupLabel, MeshGeometry, Parameter,
    ParameterNode, RigIR,
};
use psd2live_plugin_sdk::{Json, Request};
use std::collections::{HashMap, HashSet};

pub(super) struct BrowUpstream<'a> {
    pub(super) target_refs: Vec<&'a str>,
    pub(super) scaffold_json: Json,
    pub(super) fitted: &'a Json,
}

pub(super) fn resolve_brow_targets(req: &Request) -> Vec<String> {
    req.targets()
        .iter()
        .filter_map(|t| t.get("id").and_then(Json::as_str).map(String::from))
        .collect()
}

pub(super) fn resolve_brow_upstream<'a>(
    upstream: &'a [Json],
    target_ids: &'a [String],
    scaffold_id: &str,
    base_id: &str,
    require_v2_scaffold: bool,
    scaffold_err: &str,
    fitted_err: &str,
) -> Result<BrowUpstream<'a>, String> {
    let target_refs: Vec<&'a str> = target_ids.iter().map(String::as_str).collect();
    let scaffold_json = Json::Str(scaffold_id.to_string());
    let scaffold = find_upstream(
        upstream,
        "rig.scaffold",
        None,
        Some(scaffold_id),
        None,
        &target_refs,
    );
    let scaffold_ok = if require_v2_scaffold {
        scaffold.is_some_and(|p| p.get("version").and_then(Json::as_i64) == Some(2))
    } else {
        scaffold.is_some()
    };
    if !scaffold_ok {
        return Err(scaffold_err.into());
    }
    let fitted = find_upstream(
        upstream,
        "brow/fitted",
        None,
        Some(base_id),
        Some(&scaffold_json),
        &target_refs,
    )
    .ok_or_else(|| fitted_err.to_string())?;
    Ok(BrowUpstream {
        target_refs,
        scaffold_json,
        fitted,
    })
}

pub(super) fn parse_floats(v: &Json, expected: usize, label: &str) -> Result<Vec<f32>, String> {
    let arr = v
        .as_arr()
        .ok_or_else(|| format!("Invalid {label}: expected array"))?;
    if arr.len() != expected {
        return Err(format!("Invalid {label}: expected {expected} numbers"));
    }
    let mut out = Vec::with_capacity(expected);
    for item in arr {
        let f = item
            .as_f64()
            .ok_or_else(|| format!("Invalid {label}: non-number"))? as f32;
        if !f.is_finite() {
            return Err(format!("Invalid {label}: non-finite number"));
        }
        out.push(f);
    }
    Ok(out)
}

pub(super) fn parse_fit(side: Side, v: &Json) -> Result<BrowFit, String> {
    let nums = parse_floats(v, 5 + BROW_SAMPLES, "brow fit")?;
    if nums[4] <= 0.0 {
        return Err("Invalid brow fit length".into());
    }
    Ok(BrowFit {
        side,
        origin_x: nums[0],
        origin_y: nums[1],
        axis_x: nums[2],
        axis_y: nums[3],
        length: nums[4],
        centre: nums[5..].to_vec(),
    })
}

pub(super) fn parse_eye(v: &Json) -> Result<Option<(f32, f32)>, String> {
    if matches!(v, Json::Null) {
        return Ok(None);
    }
    let nums = parse_floats(v, 2, "eye")?;
    if nums[0] < 0.0 || nums[1] <= 0.0 {
        return Err("Invalid brow eye measurement".into());
    }
    Ok(Some((nums[0], nums[1])))
}

pub(super) fn parse_frame(v: &Json) -> Result<[f32; 4], String> {
    let nums = parse_floats(v, 4, "frame")?;
    if nums[2] <= nums[0] || nums[3] <= nums[1] {
        return Err("Invalid brow frame".into());
    }
    Ok([nums[0], nums[1], nums[2], nums[3]])
}

pub(super) fn knob_fraction(config: &Json, key: &str, default: f32, min: f32, max: f32) -> Result<f32, String> {
    let raw = config
        .get("values")
        .and_then(|v| v.get(key))
        .and_then(Json::as_f64)
        .map(|v| v as f32)
        .unwrap_or(default);
    let frac = raw / 100.0;
    if !(min..=max).contains(&frac) {
        return Err(format!("Invalid brow value {key}: {raw}"));
    }
    Ok(frac)
}

pub(super) fn normalize_positions(rig_positions: &[f32], frame: [f32; 4], normalize: bool) -> Vec<f32> {
    if !normalize {
        return rig_positions.to_vec();
    }
    let width = (frame[2] - frame[0]).max(1e-4);
    let height = (frame[3] - frame[1]).max(1e-4);
    let mut out = Vec::with_capacity(rig_positions.len());
    for (i, &val) in rig_positions.iter().enumerate() {
        if i % 2 == 0 {
            out.push((val - frame[0]) / width);
        } else {
            out.push((val - frame[1]) / height);
        }
    }
    out
}

pub(super) fn target_ids_from_req(req: &Request) -> HashSet<String> {
    req.targets()
        .iter()
        .filter_map(|t| t.get("id").and_then(Json::as_str).map(String::from))
        .collect()
}

pub(super) fn find_upstream<'a>(
    upstream: &'a [Json],
    capability: &str,
    alt_type: Option<&str>,
    instance_id: Option<&str>,
    scaffold: Option<&Json>,
    required_targets: &[&str],
) -> Option<&'a Json> {
    upstream.iter().rfind(|cap| {
        let cap_name = cap.get("capability").and_then(Json::as_str);
        let type_name = cap.get("type").and_then(Json::as_str);
        let matches_cap = cap_name == Some(capability)
            || alt_type.is_some_and(|alt| type_name == Some(alt) || cap_name == Some(alt));
        if !matches_cap {
            return false;
        }
        if let Some(id) = instance_id {
            if cap.get("instanceId").and_then(Json::as_str) != Some(id) {
                return false;
            }
        }
        if let Some(sc) = scaffold {
            if cap.get("config").and_then(|c| c.get("scaffold")) != Some(sc) {
                return false;
            }
        }
        if !required_targets.is_empty() {
            let cap_targets: HashSet<&str> = cap
                .get("targets")
                .and_then(Json::as_arr)
                .map(|arr| {
                    arr.iter()
                        .filter_map(|t| t.get("id").and_then(Json::as_str))
                        .collect()
                })
                .unwrap_or_default();
            if !required_targets.iter().all(|t| cap_targets.contains(t)) {
                return false;
            }
        }
        true
    })
}

pub(super) fn append_to_parameter_group(
    nodes: &[ParameterNode],
    group_id: &str,
    children: &[ParameterNode],
) -> (Vec<ParameterNode>, bool) {
    let mut found = false;
    let out = nodes
        .iter()
        .map(|node| match node {
            ParameterNode::Param { .. } => node.clone(),
            ParameterNode::Group {
                id,
                name,
                open,
                children: existing,
                label,
            } => {
                if id == group_id {
                    found = true;
                    let mut next = existing.clone();
                    next.extend(children.iter().cloned());
                    ParameterNode::Group {
                        id: id.clone(),
                        name: name.clone(),
                        open: *open,
                        children: next,
                        label: label.clone(),
                    }
                } else {
                    let (nested, matched) = append_to_parameter_group(existing, group_id, children);
                    found = found || matched;
                    if matched {
                        ParameterNode::Group {
                            id: id.clone(),
                            name: name.clone(),
                            open: *open,
                            children: nested,
                            label: label.clone(),
                        }
                    } else {
                        node.clone()
                    }
                }
            }
        })
        .collect();
    (out, found)
}

pub(super) fn ensure_parameters(
    frame: &mut RigIR,
    declared: Vec<Parameter>,
    group_id: &str,
    group_name: &str,
) -> Result<(), String> {
    let mut added = Vec::new();
    for param in declared {
        if let Some(existing) = frame.parameters.iter().find(|p| p.id == param.id) {
            let mut cmp = existing.clone();
            cmp.name = param.name.clone();
            if cmp != param {
                return Err(format!("Incompatible brow parameter {}", param.id));
            }
        } else {
            added.push(param);
        }
    }
    if added.is_empty() {
        return Ok(());
    }
    frame.parameters.extend(added.iter().cloned());
    let children: Vec<ParameterNode> = added
        .iter()
        .map(|p| ParameterNode::Param(p.id.clone()))
        .collect();
    let root: Vec<ParameterNode> = if frame.parameter_tree.is_empty() {
        frame
            .parameters
            .iter()
            .filter(|p| !added.iter().any(|a| a.id == p.id))
            .map(|p| ParameterNode::Param(p.id.clone()))
            .collect()
    } else {
        frame.parameter_tree.clone()
    };
    let (mut next, found) = append_to_parameter_group(&root, group_id, &children);
    if !found {
        crate::rig_ir::insert_parameter_group(
            &mut next,
            ParameterNode::Group {
                id: group_id.to_string(),
                name: group_name.to_string(),
                open: true,
                children,
                label: GroupLabel::None,
            },
        );
    }
    frame.parameter_tree = next;
    Ok(())
}

pub(super) fn decode_source_meshes(req: &Request) -> Result<HashMap<String, MeshGeometry>, String> {
    let bytes = req
        .context_resource("source_meshes")
        .ok_or("Missing source_meshes resource")?;
    let rig = decode_rig_binary(&bytes).map_err(|e| format!("Invalid source_meshes: {e}"))?;
    let mut map = HashMap::with_capacity(rig.meshes.len());
    for mesh in rig.meshes {
        if let Some(geom) = mesh.geometry {
            map.insert(mesh.id, geom);
        }
    }
    Ok(map)
}

pub(super) fn sha256_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    let bit_len = (data.len() as u64) * 8;
    let mut padded = data.to_vec();
    padded.push(0x80);
    while (padded.len() % 64) != 56 {
        padded.push(0);
    }
    padded.extend_from_slice(&bit_len.to_be_bytes());
    for chunk in padded.chunks_exact(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                chunk[i * 4],
                chunk[i * 4 + 1],
                chunk[i * 4 + 2],
                chunk[i * 4 + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        let next = [a, b, c, d, e, f, g, hh];
        for i in 0..8 {
            h[i] = h[i].wrapping_add(next[i]);
        }
    }
    let mut hex = String::with_capacity(64);
    for word in h {
        use std::fmt::Write;
        let _ = write!(hex, "{:08x}", word);
    }
    hex
}

pub(super) fn obj_get<'a>(entries: &'a [(String, Json)], key: &str) -> Option<&'a Json> {
    entries.iter().find(|(k, _)| k == key).map(|(_, v)| v)
}

pub(super) fn deformer_fingerprint(d: &Deformer) -> String {
    let mut stripped = d.clone();
    match &mut stripped {
        Deformer::Warp { part, .. } | Deformer::Rotation { part, .. } => *part = None,
    }
    let ir = RigIR {
        canvas: Canvas {
            width: 0.0,
            height: 0.0,
            origin_x: 0.0,
            origin_y: 0.0,
            pixels_per_unit: None,
        },
        deformers: vec![stripped],
        ..RigIR::default()
    };
    sha256_hex(&encode_rig_binary(&ir))
}

pub(super) fn check_height_param(frame: &RigIR, id: &str) -> Result<(), String> {
    let p = frame
        .parameters
        .iter()
        .find(|p| p.id == id)
        .ok_or_else(|| format!("Missing brow parameter {id}"))?;
    if p.min != -1.0 || p.max != 1.0 || p.default != 0.0 || p.blend {
        return Err(format!("Incompatible brow parameter {id}"));
    }
    Ok(())
}

