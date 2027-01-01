//! Eye input decoding, contour fitting, and artwork stroke/branch decomposition.

#![allow(dead_code, non_camel_case_types)]

use super::{
    Alignment, Bounds, DecodedEyeInputs, EyeArtwork, EyeBranch, EyeComponent, EyeContact, EyeFit,
    EyeMaterialPart, EyePoint, EyePrimitive, EyeRegion, EyeStroke, EyeTargetMaterial,
    PartOverride, Side, SourceLayer,
};
use crate::rig_ir::decode_rig_binary;
use psd2live_plugin_sdk::{Json, Request};
use std::collections::{HashMap, HashSet};

fn parse_bounds(v: &Json) -> Result<Bounds, String> {
    if v.as_obj().is_none() {
        return Err("Expected bounds object".into());
    }
    Ok(Bounds {
        left: v.get("left").and_then(Json::as_f64).ok_or("left")? as f32,
        top: v.get("top").and_then(Json::as_f64).ok_or("top")? as f32,
        right: v.get("right").and_then(Json::as_f64).ok_or("right")? as f32,
        bottom: v.get("bottom").and_then(Json::as_f64).ok_or("bottom")? as f32,
    })
}

fn parse_point(v: &Json) -> Result<EyePoint, String> {
    if v.as_obj().is_none() {
        return Err("Expected point".into());
    }
    Ok(EyePoint {
        x: v.get("x").and_then(Json::as_f64).ok_or("x")? as f32,
        y: v.get("y").and_then(Json::as_f64).ok_or("y")? as f32,
    })
}

fn parse_contact(v: &Json) -> Result<EyeContact, String> {
    if v.as_obj().is_none() {
        return Err("Expected contact".into());
    }
    Ok(EyeContact {
        region: EyeRegion::from_str(v.get("region").and_then(Json::as_str).ok_or("region")?)?,
        from: v.get("from").and_then(Json::as_f64).ok_or("from")? as f32,
        to: v.get("to").and_then(Json::as_f64).ok_or("to")? as f32,
        centre: parse_point(v.get("centre").ok_or("centre")?)?,
    })
}

pub fn decode_eye_inputs(req: &Request, is_smile_schema: bool) -> Result<DecodedEyeInputs, String> {
    let ctx = req.context_values().ok_or("Missing eye context")?;
    decode_eye_inputs_from(&ctx, req, is_smile_schema)
}

pub fn decode_eye_inputs_from(
    ctx: &Json,
    req: &Request,
    is_smile_schema: bool,
) -> Result<DecodedEyeInputs, String> {
    let topo_key = if is_smile_schema {
        "eye_smile_topology"
    } else {
        "eye_wide_topology"
    };
    let meas_val = ctx.get("measurements").ok_or("Missing measurements")?;
    let art_val = ctx.get("art").ok_or("Missing art")?;

    if meas_val.as_obj().is_none() {
        return Err("Invalid measurements".into());
    }
    let folder_name = meas_val
        .get("folderName")
        .and_then(Json::as_str)
        .map(str::to_string);
    let mut parameter_names = HashMap::new();
    if let Some(pnames) = meas_val.get("parameterNames").and_then(Json::as_obj) {
        for (k, v) in pnames {
            if let Some(s) = v.as_str() {
                parameter_names.insert(k.clone(), s.to_string());
            }
        }
    }
    let face_center_x = meas_val
        .get("faceCenterX")
        .and_then(Json::as_f64)
        .ok_or("faceCenterX")? as f32;
    let alignment = match meas_val.get("alignment") {
        Some(Json::Null) | None => None,
        Some(v) => {
            if v.as_obj().is_none() {
                return Err("Invalid alignment".into());
            }
            let angle = v.get("angle").and_then(Json::as_f64).unwrap_or(0.0) as f32;
            Some(Alignment {
                origin_x: v.get("originX").and_then(Json::as_f64).unwrap_or(0.0) as f32,
                origin_y: v.get("originY").and_then(Json::as_f64).unwrap_or(0.0) as f32,
                sin_a: angle.sin(),
                cos_a: angle.cos(),
            })
        }
    };
    let mut artwork_stamps = HashMap::new();
    if let Some(stamps) = meas_val.get("artworkStamps").and_then(Json::as_obj) {
        for (k, v) in stamps {
            if let Some(s) = v.as_str() {
                artwork_stamps.insert(k.clone(), s.to_string());
            }
        }
    }
    let mut moves = HashMap::new();
    if let Some(mv_obj) = meas_val.get("moves").and_then(Json::as_obj) {
        for (side_k, side_v) in mv_obj {
            let side = Side::from_str(side_k)?;
            let mut inner_map = HashMap::new();
            if let Some(so) = side_v.as_obj() {
                for (handle, pair_v) in so {
                    if pair_v.as_obj().is_some() {
                        let first = pair_v.get("first").and_then(Json::as_f64).unwrap_or(0.0) as f32;
                        let second = pair_v.get("second").and_then(Json::as_f64).unwrap_or(0.0) as f32;
                        inner_map.insert(handle.clone(), (first, second));
                    }
                }
            }
            moves.insert(side, inner_map);
        }
    }
    let mut corrections = HashMap::new();
    if let Some(corr_obj) = meas_val.get("corrections").and_then(Json::as_obj) {
        for (lid, map_v) in corr_obj {
            let mut inner = HashMap::new();
            if let Some(mo) = map_v.as_obj() {
                for (cid, ov) in mo {
                    if ov.as_obj().is_some() {
                        let source_stamp = ov
                            .get("sourceStamp")
                            .and_then(Json::as_str)
                            .unwrap_or("")
                            .to_string();
                        let side = match ov.get("side").and_then(Json::as_str) {
                            Some(s) => Some(Side::from_str(s)?),
                            None => None,
                        };
                        let region = match ov.get("region").and_then(Json::as_str) {
                            Some(s) => Some(EyeRegion::from_str(s)?),
                            None => None,
                        };
                        let primitive = match ov.get("primitive").and_then(Json::as_str) {
                            Some(s) => Some(EyePrimitive::from_str(s)?),
                            None => None,
                        };
                        let path = match ov.get("path").and_then(Json::as_arr) {
                            Some(arr) => Some(
                                arr.iter()
                                    .map(parse_point)
                                    .collect::<Result<Vec<_>, _>>()?,
                            ),
                            None => None,
                        };
                        let contacts = match ov.get("contacts").and_then(Json::as_arr) {
                            Some(arr) => Some(
                                arr.iter()
                                    .map(parse_contact)
                                    .collect::<Result<Vec<_>, _>>()?,
                            ),
                            None => None,
                        };
                        inner.insert(
                            cid.clone(),
                            PartOverride {
                                source_stamp,
                                side,
                                region,
                                primitive,
                                path,
                                contacts,
                            },
                        );
                    }
                }
            }
            corrections.insert(lid.clone(), inner);
        }
    }
    let mut targets = HashMap::new();
    let t_obj = meas_val
        .get("targets")
        .and_then(Json::as_obj)
        .ok_or("Missing targets")?;
    for (tid, tv) in t_obj {
        if tv.as_obj().is_none() {
            return Err("Invalid target".into());
        }
        targets.insert(
            tid.clone(),
            EyeTargetMaterial {
                layer: tv
                    .get("layer")
                    .and_then(Json::as_str)
                    .ok_or("target.layer")?
                    .to_string(),
                parent: tv
                    .get("parent")
                    .and_then(Json::as_str)
                    .map(str::to_string),
                frame: parse_bounds(tv.get("frame").ok_or("target.frame")?)?,
                centroid_x: tv
                    .get("centroidX")
                    .and_then(Json::as_f64)
                    .unwrap_or(0.0) as f32,
                centroid_y: tv
                    .get("centroidY")
                    .and_then(Json::as_f64)
                    .unwrap_or(0.0) as f32,
                preset: tv
                    .get("preset")
                    .and_then(Json::as_bool)
                    .unwrap_or(false),
                automatic_opacity: tv
                    .get("automaticOpacity")
                    .and_then(Json::as_bool)
                    .unwrap_or(false),
                opacity: tv
                    .get("opacity")
                    .and_then(Json::as_f64)
                    .unwrap_or(1.0) as f32,
            },
        );
    }
    let jelly_squash = meas_val
        .get("jellySquash")
        .and_then(Json::as_f64)
        .unwrap_or(0.0) as f32;
    let jelly_stretch = meas_val
        .get("jellyStretch")
        .and_then(Json::as_f64)
        .unwrap_or(0.0) as f32;

    if art_val.as_obj().is_none() {
        return Err("Invalid art".into());
    }
    let mut layers = Vec::new();
    let mut rasters = HashMap::new();
    for lv in art_val
        .get("layers")
        .and_then(Json::as_arr)
        .ok_or("art.layers")?
    {
        if lv.as_obj().is_none() {
            return Err("layer".into());
        }
        let rgba_key = lv
            .get("rgba")
            .and_then(Json::as_str)
            .ok_or("layer.rgba")?
            .to_string();
        if !rasters.contains_key(&rgba_key) {
            let bytes = req
                .context_resource(&rgba_key)
                .ok_or_else(|| format!("Missing raster resource {rgba_key}"))?;
            rasters.insert(rgba_key.clone(), bytes.to_vec());
        }
        layers.push(SourceLayer {
            id: lv.get("id").and_then(Json::as_str).ok_or("id")?.to_string(),
            tag: lv
                .get("tag")
                .and_then(Json::as_str)
                .ok_or("tag")?
                .to_string(),
            side: lv
                .get("side")
                .and_then(Json::as_str)
                .ok_or("side")?
                .to_string(),
            role: lv.get("role").and_then(Json::as_str).map(str::to_string),
            left: lv.get("left").and_then(Json::as_f64).ok_or("left")? as f32,
            top: lv.get("top").and_then(Json::as_f64).ok_or("top")? as f32,
            width: lv.get("width").and_then(Json::as_i64).ok_or("width")? as usize,
            height: lv.get("height").and_then(Json::as_i64).ok_or("height")? as usize,
            rgba_key,
            bounds: parse_bounds(lv.get("bounds").ok_or("bounds")?)?,
            centroid_x: lv
                .get("centroidX")
                .and_then(Json::as_f64)
                .ok_or("centroidX")? as f32,
            centroid_y: lv
                .get("centroidY")
                .and_then(Json::as_f64)
                .ok_or("centroidY")? as f32,
            opaque_pixels: lv
                .get("opaquePixels")
                .and_then(Json::as_i64)
                .ok_or("opaquePixels")? as usize,
        });
    }
    let mut art_targets = HashMap::new();
    if let Some(at) = art_val.get("targets").and_then(Json::as_obj) {
        for (k, v) in at {
            if let Some(s) = v.as_str() {
                art_targets.insert(k.clone(), s.to_string());
            }
        }
    }

    let topo_bytes = req
        .context_resource(topo_key)
        .ok_or_else(|| format!("Missing {topo_key}"))?;
    let topo_rig = decode_rig_binary(&topo_bytes).map_err(|e| format!("Invalid topology: {e}"))?;
    let mut topology = HashMap::new();
    for mesh in topo_rig.meshes {
        if let Some(geom) = mesh.geometry {
            topology.insert(mesh.id, geom);
        }
    }

    Ok(DecodedEyeInputs {
        face_center_x,
        alignment,
        artwork_stamps,
        moves,
        corrections,
        targets,
        jelly_squash,
        jelly_stretch,
        layers,
        art_targets,
        rasters,
        topology,
        folder_name,
        parameter_names,
    })
}

const EYE_ALPHA: u8 = 96;

pub fn eye_fitting_fit(inputs: &DecodedEyeInputs) -> HashMap<Side, EyeFit> {
    let on_side = |side: Side, x: f32| -> bool {
        if side == Side::LEFT {
            x >= inputs.face_center_x
        } else {
            x < inputs.face_center_x
        }
    };
    let pixels_of = |layer: &SourceLayer, side_filter: Option<Side>| -> Vec<(f32, f32)> {
        let rgba = &inputs.rasters[&layer.rgba_key];
        let mut out = Vec::new();
        for y in 0..layer.height {
            for x in 0..layer.width {
                if rgba[(y * layer.width + x) * 4 + 3] < EYE_ALPHA {
                    continue;
                }
                let cx = layer.left + x as f32 + 0.5;
                let keep = match side_filter {
                    Some(s) if layer.side == "NONE" => on_side(s, cx),
                    _ => true,
                };
                if keep {
                    out.push((cx, layer.top + y as f32 + 0.5));
                }
            }
        }
        out
    };

    let mut whites: HashMap<Side, Option<(&SourceLayer, Vec<(f32, f32)>)>> = HashMap::new();
    let mut centres: HashMap<Side, (f32, f32)> = HashMap::new();
    for side in [Side::LEFT, Side::RIGHT] {
        let mut best: Option<(&SourceLayer, Vec<(f32, f32)>)> = None;
        for layer in &inputs.layers {
            if layer.opaque_pixels == 0 || layer.tag != "EYEWHITE" || layer.role.is_some() {
                continue;
            }
            if layer.side != side.name() && layer.side != "NONE" {
                continue;
            }
            let pts = pixels_of(layer, Some(side));
            if !pts.is_empty() && best.as_ref().map(|b| pts.len() > b.1.len()).unwrap_or(true) {
                best = Some((layer, pts));
            }
        }
        if let Some((_, ref pts)) = best {
            let sx: f64 = pts.iter().map(|p| p.0 as f64).sum();
            let sy: f64 = pts.iter().map(|p| p.1 as f64).sum();
            centres.insert(side, ((sx / pts.len() as f64) as f32, (sy / pts.len() as f64) as f32));
        }
        whites.insert(side, best);
    }

    let normalized = |v: (f32, f32)| -> Option<(f32, f32)> {
        let len = v.0.hypot(v.1);
        if len < 1e-3 {
            None
        } else {
            Some((v.0 / len, v.1 / len))
        }
    };
    let level_pair = centres.get(&Side::LEFT).and_then(|&l| {
        centres.get(&Side::RIGHT).map(|&r| {
            let canvas = (l.0 - r.0, l.1 - r.1);
            let rl = inputs.align(l.0, l.1);
            let rr = inputs.align(r.0, r.1);
            (canvas, (rl.0 - rr.0, rl.1 - rr.1))
        })
    });
    let canvas_level = level_pair
        .and_then(|(c, _)| normalized(c))
        .filter(|v| v.1.abs() < 0.7)
        .unwrap_or((1.0, 0.0));
    let rig_level = level_pair
        .and_then(|(_, r)| normalized(r))
        .filter(|v| v.1.abs() < 0.7)
        .unwrap_or_else(|| {
            let a = inputs.align(0.0, 0.0);
            let b = inputs.align(100.0, 0.0);
            normalized((b.0 - a.0, b.1 - a.1)).unwrap_or((1.0, 0.0))
        });

    let mut fits = HashMap::new();
    for side in [Side::LEFT, Side::RIGHT] {
        let Some((white, pts)) = whites.get(&side).and_then(|w| w.as_ref()) else {
            continue;
        };
        if pts.len() < 12 {
            continue;
        }
        let candidate = |tag: &str| -> Option<&SourceLayer> {
            inputs
                .layers
                .iter()
                .filter(|it| {
                    it.opaque_pixels > 0
                        && it.tag == tag
                        && it.role.is_none()
                        && (it.side == side.name() || (it.side == "NONE" && on_side(side, it.centroid_x)))
                })
                .max_by_key(|it| it.opaque_pixels)
        };
        if let Some(fit) = read_eye_fit(
            inputs,
            side,
            white,
            pts,
            canvas_level,
            rig_level,
            candidate("EYE_CLOSE"),
            candidate("IRIDES"),
        ) {
            if check_eye_fit(&fit) {
                let mut f = fit;
                f.opening_layers.insert(white.id.clone());
                fits.insert(side, f);
            }
        }
    }
    fits
}

fn read_eye_fit(
    inputs: &DecodedEyeInputs,
    side: Side,
    white: &SourceLayer,
    points: &[(f32, f32)],
    level: (f32, f32),
    rig_level: (f32, f32),
    closed_layer: Option<&SourceLayer>,
    iris_layer: Option<&SourceLayer>,
) -> Option<EyeFit> {
    let (lx, ly) = level;
    let dx = -ly;
    let dy = lx;
    let along = |p: (f32, f32)| p.0 * lx + p.1 * ly;
    let mut lo = f32::INFINITY;
    let mut hi = f32::NEG_INFINITY;
    for &p in points {
        let a = along(p);
        lo = lo.min(a);
        hi = hi.max(a);
    }
    if hi - lo < 4.0 {
        return None;
    }
    let band = (hi - lo) * 0.03;
    let avg = |pts: &[(f32, f32)]| -> (f32, f32) {
        let sx: f64 = pts.iter().map(|p| p.0 as f64).sum();
        let sy: f64 = pts.iter().map(|p| p.1 as f64).sum();
        ((sx / pts.len() as f64) as f32, (sy / pts.len() as f64) as f32)
    };
    let corner = |at: f32| -> (f32, f32) {
        let sub: Vec<(f32, f32)> = points
            .iter()
            .copied()
            .filter(|&p| (along(p) - at).abs() <= band)
            .collect();
        avg(&sub)
    };
    let low = corner(lo);
    let high = corner(hi);
    let low_inner = (low.0 - inputs.face_center_x).abs() < (high.0 - inputs.face_center_x).abs();
    let inner = if low_inner { low } else { high };
    let outer = if low_inner { high } else { low };
    let span = (along(outer) - along(inner)).abs();
    let r_inner = inputs.align(inner.0, inner.1);
    let r_outer = inputs.align(outer.0, outer.1);
    let sign = if (r_outer.0 - r_inner.0) * rig_level.0 + (r_outer.1 - r_inner.1) * rig_level.1 >= 0.0 {
        1.0
    } else {
        -1.0
    };
    let axis = (rig_level.0 * sign, rig_level.1 * sign);
    let width = ((r_outer.0 - r_inner.0) * axis.0 + (r_outer.1 - r_inner.1) * axis.1).max(1e-3);
    let frame = EyeFit {
        side,
        origin_x: r_inner.0,
        origin_y: r_inner.1,
        axis_x: axis.0,
        axis_y: axis.1,
        width,
        upper: vec![0.0],
        lower: vec![0.0],
        closed: None,
        iris: None,
        artwork: None,
        opening_layers: HashSet::new(),
        upper_correction: None,
    };
    let to_eye = |x: f32, y: f32| {
        let rx = inputs.align(x, y);
        frame.to_eye(rx.0, rx.1)
    };
    let corner_v = to_eye(outer.0, outer.1).1;
    let white_rgba = &inputs.rasters[&white.rgba_key];
    let n_samples = EyeFit::SAMPLES * 3;
    let mut samples = Vec::new();
    for i in 0..n_samples {
        let u = i as f32 / (n_samples - 1) as f32;
        let sign2 = if low_inner { 1.0 } else { -1.0 };
        let bx = inner.0 + sign2 * lx * u * span;
        let by = inner.1 + sign2 * ly * u * span;
        let reach = span * 1.2;
        let mut first = f32::NAN;
        let mut last = f32::NAN;
        let mut t = -reach;
        while t <= reach {
            let px = (bx + dx * t - white.left) as isize;
            let py = (by + dy * t - white.top) as isize;
            if white.alpha(white_rgba, px, py) >= EYE_ALPHA {
                if first.is_nan() {
                    first = t;
                }
                last = t;
            }
            t += 0.5;
        }
        if !first.is_nan() {
            samples.push((u, to_eye(bx + dx * first, by + dy * first), to_eye(bx + dx * last, by + dy * last)));
        }
    }
    if samples.len() < 6 {
        return None;
    }
    let interp = |pts: &[(f32, f32)], u: f32| -> f32 {
        match pts.iter().position(|p| p.0 >= u) {
            None | Some(0) => pts[0].1,
            Some(i) => {
                let a = pts[i - 1];
                let b = pts[i];
                let t = if b.0 - a.0 < 1e-6 { 0.0 } else { (u - a.0) / (b.0 - a.0) };
                a.1 + (b.1 - a.1) * t
            }
        }
    };
    let make_curve = |pick: fn(&(f32, (f32, f32), (f32, f32))) -> (f32, f32)| -> Vec<f32> {
        let mut raw: Vec<(f32, f32)> = samples.iter().map(pick).collect();
        raw.sort_by(|a, b| a.0.total_cmp(&b.0));
        let reach = (raw.len() / 12).max(1);
        let smooth: Vec<(f32, f32)> = (0..raw.len())
            .map(|i| {
                let a = i.saturating_sub(reach);
                let b = (i + reach + 1).min(raw.len());
                let avg_y = raw[a..b].iter().map(|p| p.1 as f64).sum::<f64>() / (b - a) as f64;
                (raw[i].0, avg_y as f32)
            })
            .collect();
        (0..EyeFit::SAMPLES)
            .map(|k| {
                if k == 0 {
                    0.0
                } else if k == EyeFit::SAMPLES - 1 {
                    corner_v
                } else {
                    interp(&smooth, EyeFit::u(k))
                }
            })
            .collect()
    };
    let upper = make_curve(|s| s.1);
    let lower = make_curve(|s| s.2);
    let closed = closed_layer.and_then(|layer| {
        let rgba = &inputs.rasters[&layer.rgba_key];
        let mut buckets: HashMap<i32, [f64; 3]> = HashMap::new();
        for y in 0..layer.height {
            for x in 0..layer.width {
                let a = rgba[(y * layer.width + x) * 4 + 3];
                if a < EYE_ALPHA {
                    continue;
                }
                let cx = layer.left + x as f32 + 0.5;
                let cy = layer.top + y as f32 + 0.5;
                let key = (cx * lx + cy * ly).round() as i32;
                let b = buckets.entry(key).or_insert([0.0; 3]);
                b[0] += a as f64;
                b[1] += cx as f64 * a as f64;
                b[2] += cy as f64 * a as f64;
            }
        }
        let mut line: Vec<(f32, f32)> = buckets
            .values()
            .map(|b| to_eye((b[1] / b[0]) as f32, (b[2] / b[0]) as f32))
            .collect();
        line.sort_by(|a, b| a.0.total_cmp(&b.0));
        if line.len() < 4 || line.last().unwrap().0 - line[0].0 < 0.6 {
            None
        } else {
            Some(
                (0..EyeFit::SAMPLES)
                    .map(|k| {
                        let u = EyeFit::u(k);
                        if u <= line[0].0 {
                            line[0].1 * (u / line[0].0.max(1e-3)).clamp(0.0, 1.0)
                        } else if u >= line.last().unwrap().0 {
                            let lx_last = line.last().unwrap().0;
                            let ly_last = line.last().unwrap().1;
                            corner_v + (ly_last - corner_v) * ((1.0 - u) / (1.0 - lx_last).max(1e-3)).clamp(0.0, 1.0)
                        } else {
                            interp(&line, u)
                        }
                    })
                    .collect(),
            )
        }
    });
    Some(EyeFit {
        upper,
        lower,
        closed,
        iris: iris_layer.map(|l| l.bounds),
        ..frame
    })
}

fn check_eye_fit(fit: &EyeFit) -> bool {
    if fit.width < 6.0 {
        return false;
    }
    let mut opening = f32::NEG_INFINITY;
    for k in 2..EyeFit::SAMPLES - 2 {
        opening = opening.max(fit.lower[k] - fit.upper[k]);
        if fit.upper[k] >= fit.lower[k] {
            return false;
        }
    }
    if !(0.12..=1.3).contains(&opening) {
        return false;
    }
    if fit.corner_v().abs() > 0.6 {
        return false;
    }
    true
}

struct Piece<'a> {
    layer: &'a SourceLayer,
    key: String,
    rw: usize,
    rh: usize,
    step: usize,
    pixels: Vec<usize>,
    samples: Vec<EyePoint>,
    side: Side,
    hint: Option<&'a PartOverride>,
}

pub fn eye_artwork_fitting_fit(
    inputs: &DecodedEyeInputs,
    fits: &HashMap<Side, EyeFit>,
) -> HashMap<Side, EyeArtwork> {
    if fits.is_empty() {
        return HashMap::new();
    }
    let mut pieces: Vec<Piece> = Vec::new();
    for layer in &inputs.layers {
        if layer.tag != "EYELASH" || layer.opaque_pixels == 0 {
            continue;
        }
        let lside = Side::from_str(&layer.side).unwrap_or(Side::NONE);
        if lside != Side::NONE && !fits.contains_key(&lside) {
            continue;
        }
        let rgba = &inputs.rasters[&layer.rgba_key];
        let step = ((layer.width.max(layer.height) as f32) / 512.0).ceil().max(1.0) as usize;
        let rw = (layer.width + step - 1) / step;
        let rh = (layer.height + step - 1) / step;
        let mut mask = vec![false; rw * rh];
        for y in 0..rh {
            for x in 0..rw {
                let mut opaque = false;
                'cell: for sy in y * step..layer.height.min((y + 1) * step) {
                    for sx in x * step..layer.width.min((x + 1) * step) {
                        if rgba[(sy * layer.width + sx) * 4 + 3] >= EYE_ALPHA {
                            opaque = true;
                            break 'cell;
                        }
                    }
                }
                mask[y * rw + x] = opaque;
            }
        }
        let islands = if step == 1 {
            let mut visited = vec![false; rw * rh];
            let mut res = Vec::new();
            let mut queue = Vec::new();
            for start in 0..rw * rh {
                if !mask[start] || visited[start] {
                    continue;
                }
                queue.clear();
                queue.push(start);
                visited[start] = true;
                let mut head = 0;
                while head < queue.len() {
                    let p = queue[head];
                    head += 1;
                    let x = (p % rw) as isize;
                    let y = (p / rw) as isize;
                    for dy in -1..=1 {
                        for dx in -1..=1 {
                            let xx = x + dx;
                            let yy = y + dy;
                            if xx < 0 || yy < 0 || xx >= rw as isize || yy >= rh as isize {
                                continue;
                            }
                            let q = yy as usize * rw + xx as usize;
                            if mask[q] && !visited[q] {
                                visited[q] = true;
                                queue.push(q);
                            }
                        }
                    }
                }
                res.push(queue.clone());
            }
            res
        } else {
            let total = layer.width * layer.height;
            let mut visited = vec![false; total];
            let mut res = Vec::new();
            let mut queue = Vec::new();
            for start in 0..total {
                if visited[start] || rgba[start * 4 + 3] < EYE_ALPHA {
                    continue;
                }
                queue.clear();
                queue.push(start);
                visited[start] = true;
                let mut reduced = HashSet::new();
                let mut head = 0;
                while head < queue.len() {
                    let p = queue[head];
                    head += 1;
                    let x = p % layer.width;
                    let y = p / layer.width;
                    reduced.insert((y / step) * rw + x / step);
                    for dy in -1isize..=1 {
                        for dx in -1isize..=1 {
                            let xx = x as isize + dx;
                            let yy = y as isize + dy;
                            if xx < 0 || yy < 0 || xx >= layer.width as isize || yy >= layer.height as isize {
                                continue;
                            }
                            let q = yy as usize * layer.width + xx as usize;
                            if !visited[q] && rgba[q * 4 + 3] >= EYE_ALPHA {
                                visited[q] = true;
                                queue.push(q);
                            }
                        }
                    }
                }
                if queue.len() >= 2 {
                    let mut sorted: Vec<usize> = reduced.into_iter().collect();
                    sorted.sort_unstable();
                    res.push(sorted);
                }
            }
            res
        };

        let digest = inputs
            .artwork_stamps
            .get(&layer.id)
            .map(String::as_str)
            .unwrap_or("");
        for (index, isl) in islands.into_iter().enumerate() {
            if isl.is_empty() {
                continue;
            }
            let canvas: Vec<(f32, f32)> = isl
                .iter()
                .map(|&p| {
                    inputs.align(
                        layer.left + ((p % rw) as f32 + 0.5) * step as f32,
                        layer.top + ((p / rw) as f32 + 0.5) * step as f32,
                    )
                })
                .collect();
            let mut by_side: HashMap<Side, Vec<usize>> = HashMap::new();
            for i in 0..canvas.len() {
                let assigned = if lside != Side::NONE {
                    lside
                } else {
                    *fits
                        .iter()
                        .min_by(|(_, a), (_, b)| {
                            let da = {
                                let (u, v) = a.to_eye(canvas[i].0, canvas[i].1);
                                let mid_v = (EyeFit::sample(&a.upper, u) + EyeFit::sample(&a.lower, u)) * 0.5;
                                (u - u.clamp(0.0, 1.0)).hypot(v - mid_v) * a.width
                            };
                            let db = {
                                let (u, v) = b.to_eye(canvas[i].0, canvas[i].1);
                                let mid_v = (EyeFit::sample(&b.upper, u) + EyeFit::sample(&b.lower, u)) * 0.5;
                                (u - u.clamp(0.0, 1.0)).hypot(v - mid_v) * b.width
                            };
                            da.total_cmp(&db)
                        })
                        .unwrap()
                        .0
                };
                by_side.entry(assigned).or_default().push(i);
            }
            for (assigned, indices) in by_side {
                let key = format!("c{index}-{}-{digest}", assigned.name());
                let correction = inputs
                    .corrections
                    .get(&layer.id)
                    .and_then(|m| m.get(&key))
                    .filter(|c| c.source_stamp == digest);
                let side = correction.and_then(|c| c.side).unwrap_or(assigned);
                let Some(eye) = fits.get(&side) else {
                    continue;
                };
                let sub_pixels = indices.iter().map(|&i| isl[i]).collect();
                let samples = indices
                    .iter()
                    .map(|&i| {
                        let p = eye.to_eye(canvas[i].0, canvas[i].1);
                        EyePoint { x: p.0, y: p.1 }
                    })
                    .collect();
                pieces.push(Piece {
                    layer,
                    key,
                    rw,
                    rh,
                    step,
                    pixels: sub_pixels,
                    samples,
                    side,
                    hint: correction,
                });
            }
        }
    }

    let mut result = HashMap::new();
    for (&side, eye) in fits {
        let members: Vec<&Piece> = pieces.iter().filter(|p| p.side == side).collect();
        let ink: Vec<&Piece> = members
            .iter()
            .copied()
            .filter(|p| {
                !matches!(p.layer.role.as_deref(), Some("LID") | Some("SHADOW"))
                    && p.hint.and_then(|h| h.primitive) != Some(EyePrimitive::SKIN)
            })
            .collect();
        let corrected_stroke = |region: EyeRegion| -> EyeStroke {
            let observed = fit_stroke(eye, region, &ink);
            let corr_path = members.iter().rev().find_map(|p| {
                let stamp = p.key.rsplit('-').next().unwrap_or("");
                inputs
                    .corrections
                    .get(&p.layer.id)
                    .and_then(|m| m.get(&p.key))
                    .filter(|c| c.source_stamp == stamp && c.region == Some(region))
                    .and_then(|c| c.path.as_ref())
            });
            if let Some(path) = corr_path {
                EyeStroke {
                    region,
                    half_widths: path.iter().map(|pt| observed.half_width(pt.x)).collect(),
                    observed: vec![true; path.len()],
                    points: path.clone(),
                }
            } else {
                observed
            }
        };
        let upper = corrected_stroke(EyeRegion::UPPER);
        let lower = corrected_stroke(EyeRegion::LOWER);
        let components: Vec<EyeComponent> = members
            .iter()
            .map(|&p| {
                let mut c = build_component(inputs, eye, p, &upper, &lower, true);
                if let Some(corr) = inputs
                    .corrections
                    .get(&c.layer_id)
                    .and_then(|m| m.get(&c.id))
                    .filter(|o| o.source_stamp == c.source_stamp)
                {
                    if let Some(r) = corr.region {
                        c.region = r;
                    }
                    if let Some(pr) = corr.primitive {
                        c.primitive = pr;
                    }
                    if let Some(ref cts) = corr.contacts {
                        c.contacts = cts.clone();
                        if let Some(first) = cts.first() {
                            c.contact = first.clone();
                        }
                    }
                    for part in &mut c.parts {
                        if let Some(r) = corr.region {
                            part.region = r;
                        }
                        if let Some(pr) = corr.primitive {
                            part.primitive = pr;
                        }
                        if let Some(ref cts) = corr.contacts {
                            part.contacts = cts.clone();
                        }
                    }
                }
                c
            })
            .collect();
        result.insert(
            side,
            EyeArtwork {
                side,
                upper,
                lower,
                components,
                opening_layers: eye.opening_layers.clone(),
            },
        );
    }
    result
}

fn fit_stroke(eye: &EyeFit, region: EyeRegion, pieces: &[&Piece]) -> EyeStroke {
    let rim = if region == EyeRegion::UPPER {
        &eye.upper
    } else {
        &eye.lower
    };
    let mut points = Vec::new();
    for &p in pieces {
        let mut min_x = f32::INFINITY;
        let mut max_x = f32::NEG_INFINITY;
        let mut min_y = f32::INFINITY;
        let mut max_y = f32::NEG_INFINITY;
        for pt in &p.samples {
            min_x = min_x.min(pt.x);
            max_x = max_x.max(pt.x);
            min_y = min_y.min(pt.y);
            max_y = max_y.max(pt.y);
        }
        let w = max_x - min_x;
        let h = max_y - min_y;
        let ok_role = region != EyeRegion::UPPER || p.layer.role.as_deref() != Some("LOWER");
        let ok_hint_r = p.hint.and_then(|h| h.region).map(|r| r == region).unwrap_or(true);
        let ok_prim =
            p.hint.and_then(|h| h.primitive) == Some(EyePrimitive::LINE) || w > 0.4 || w > h * 2.0;
        if ok_role && ok_hint_r && ok_prim {
            for &pt in &p.samples {
                let top = (pt.y - EyeFit::sample(&eye.upper, pt.x)).abs();
                let bottom = (pt.y - EyeFit::sample(&eye.lower, pt.x)).abs();
                if (region == EyeRegion::UPPER && top <= bottom)
                    || (region == EyeRegion::LOWER && bottom <= top)
                {
                    points.push(pt);
                }
            }
        }
    }
    let aperture = (eye.lower[EyeFit::SAMPLES / 2] - eye.upper[EyeFit::SAMPLES / 2]).max(0.01);
    let mut lo = 0.0f32;
    let mut hi = 1.0f32;
    for pt in &points {
        lo = lo.min(pt.x);
        hi = hi.max(pt.x);
    }
    lo = lo.max(-0.5);
    hi = hi.min(1.5);
    let stations = 65usize;
    let step = (hi - lo) / (stations - 1) as f32;
    let mut raw: Vec<Option<(EyePoint, f32)>> = Vec::with_capacity(stations);
    for k in 0..stations {
        let u = lo + k as f32 * step;
        let edge = EyeFit::sample(rim, u);
        let mut ys: Vec<f32> = points
            .iter()
            .filter(|pt| (pt.x - u).abs() <= step * 0.6 && (pt.y - edge).abs() <= aperture * 0.55)
            .map(|pt| pt.y)
            .collect();
        if ys.is_empty() {
            raw.push(None);
        } else {
            ys.sort_by(|a, b| a.total_cmp(b));
            let gap = (1.5 / eye.width).max(step * 0.6);
            let mut runs: Vec<(f32, f32)> = Vec::new();
            let mut start = ys[0];
            let mut last = ys[0];
            for &v in &ys[1..] {
                if v - last > gap {
                    runs.push((start, last));
                    start = v;
                }
                last = v;
            }
            runs.push((start, last));
            let best = runs
                .into_iter()
                .min_by(|a, b| {
                    let da = (a.0 - edge).abs().min((a.1 - edge).abs());
                    let db = (b.0 - edge).abs().min((b.1 - edge).abs());
                    da.total_cmp(&db)
                })
                .unwrap();
            raw.push(Some((
                EyePoint {
                    x: u,
                    y: (best.0 + best.1) * 0.5,
                },
                (0.5 / eye.width).max((best.1 - best.0) * 0.5),
            )));
        }
    }
    let known: Vec<usize> = (0..stations).filter(|&i| raw[i].is_some()).collect();
    let mut out_pts = Vec::with_capacity(stations);
    let mut out_hw = Vec::with_capacity(stations);
    let mut out_obs = Vec::with_capacity(stations);
    for k in 0..stations {
        let x = lo + k as f32 * step;
        out_obs.push(raw[k].is_some());
        if known.is_empty() {
            out_pts.push(EyePoint {
                x,
                y: EyeFit::sample(rim, x),
            });
            out_hw.push(0.0);
            continue;
        }
        let a = known.iter().copied().rfind(|&i| i <= k).unwrap_or(known[0]);
        let b = known
            .iter()
            .copied()
            .find(|&i| i >= k)
            .unwrap_or(*known.last().unwrap());
        if (b.abs_diff(a) > 4 && k != a && k != b) || k.abs_diff(a) > 4 || k.abs_diff(b) > 4 {
            out_pts.push(EyePoint {
                x,
                y: EyeFit::sample(rim, x),
            });
            out_hw.push(0.0);
        } else {
            let t = if a == b {
                0.0
            } else {
                (k as f32 - a as f32) / (b as f32 - a as f32)
            };
            let pa = raw[a].unwrap();
            let pb = raw[b].unwrap();
            out_pts.push(EyePoint {
                x,
                y: pa.0.y + (pb.0.y - pa.0.y) * t,
            });
            out_hw.push(pa.1 + (pb.1 - pa.1) * t);
        }
    }
    EyeStroke {
        region,
        points: out_pts,
        half_widths: out_hw,
        observed: out_obs,
    }
}

fn build_component(
    inputs: &DecodedEyeInputs,
    eye: &EyeFit,
    piece: &Piece,
    upper: &EyeStroke,
    lower: &EyeStroke,
    split: bool,
) -> EyeComponent {
    let p = &piece.samples;
    let cx = p.iter().map(|q| q.x as f64).sum::<f64>() / p.len() as f64;
    let cy = p.iter().map(|q| q.y as f64).sum::<f64>() / p.len() as f64;
    let centre = EyePoint {
        x: cx as f32,
        y: cy as f32,
    };
    let mut top_d: Vec<f32> = p.iter().map(|q| (q.y - upper.at(q.x).y).abs()).collect();
    let mut low_d: Vec<f32> = p.iter().map(|q| (q.y - lower.at(q.x).y).abs()).collect();
    top_d.sort_by(|a, b| a.total_cmp(b));
    low_d.sort_by(|a, b| a.total_cmp(b));
    let region = if piece.layer.role.as_deref() == Some("LOWER") {
        EyeRegion::LOWER
    } else if low_d[low_d.len() / 4] < top_d[top_d.len() / 4] {
        EyeRegion::LOWER
    } else {
        EyeRegion::UPPER
    };
    let stroke = if region == EyeRegion::UPPER {
        upper
    } else {
        lower
    };
    let mut contact_points: Vec<EyePoint> = p
        .iter()
        .copied()
        .filter(|q| {
            stroke.is_observed(q.x)
                && (q.y - stroke.at(q.x).y).abs() <= stroke.half_width(q.x).max(1.5 / eye.width)
        })
        .collect();
    let contact_set = if contact_points.is_empty() {
        let mut sorted = p.clone();
        sorted.sort_by(|a, b| {
            (a.y - stroke.at(a.x).y)
                .abs()
                .total_cmp(&(b.y - stroke.at(b.x).y).abs())
        });
        sorted.truncate((p.len() / 10).max(1));
        sorted
    } else {
        contact_points.clone()
    };
    let make_contact = |pts: &[EyePoint]| -> EyeContact {
        let mut f = f32::INFINITY;
        let mut t = f32::NEG_INFINITY;
        let mut sx = 0.0f64;
        let mut sy = 0.0f64;
        for pt in pts {
            f = f.min(pt.x);
            t = t.max(pt.x);
            sx += pt.x as f64;
            sy += pt.y as f64;
        }
        EyeContact {
            region,
            from: f,
            to: t,
            centre: EyePoint {
                x: (sx / pts.len() as f64) as f32,
                y: (sy / pts.len() as f64) as f32,
            },
        }
    };
    contact_points.sort_by(|a, b| a.x.total_cmp(&b.x));
    let contact_gap = (3.0 / eye.width).max((stroke.points[1].x - stroke.points[0].x) * 2.0);
    let mut groups: Vec<Vec<EyePoint>> = Vec::new();
    let mut group: Vec<EyePoint> = Vec::new();
    for &q in &contact_points {
        if !group.is_empty() && q.x - group.last().unwrap().x > contact_gap {
            groups.push(group);
            group = Vec::new();
        }
        group.push(q);
    }
    if !group.is_empty() {
        groups.push(group);
    }
    let contacts: Vec<EyeContact> = groups.iter().map(|g| make_contact(g)).collect();
    let contact = groups
        .iter()
        .max_by_key(|g| g.len())
        .map(|g| make_contact(g))
        .unwrap_or_else(|| make_contact(&contact_set));
    let mut min_x = f32::INFINITY;
    let mut max_x = f32::NEG_INFINITY;
    let mut min_y = f32::INFINITY;
    let mut max_y = f32::NEG_INFINITY;
    for pt in p {
        min_x = min_x.min(pt.x);
        max_x = max_x.max(pt.x);
        min_y = min_y.min(pt.y);
        max_y = max_y.max(pt.y);
    }
    let span = max_x - min_x;
    let primitive = if matches!(piece.layer.role.as_deref(), Some("LID") | Some("SHADOW")) {
        EyePrimitive::SKIN
    } else if contact_points.is_empty() {
        EyePrimitive::AUTO
    } else if span > 0.45 && contact.to - contact.from > span * 0.65 {
        EyePrimitive::LINE
    } else if centre.x > 0.78 && max_y - min_y > span {
        EyePrimitive::SIDE
    } else {
        EyePrimitive::TUFT
    };
    let branches = if primitive == EyePrimitive::SKIN {
        Vec::new()
    } else {
        trace_branches(inputs, piece, eye, stroke)
    };
    let confidence = if contact_points.is_empty() || !stroke.observed.iter().any(|&o| o) {
        0.3
    } else {
        0.9
    };
    let stamp = piece.key.rsplit('-').next().unwrap_or("").to_string();
    let obs = EyeComponent {
        id: piece.key.clone(),
        layer_id: piece.layer.id.clone(),
        side: piece.side,
        region,
        primitive,
        samples: p.clone(),
        centre,
        contact,
        branches,
        confidence,
        source_stamp: stamp,
        contacts,
        parts: Vec::new(),
    };
    let as_part = |c: &EyeComponent| EyeMaterialPart {
        id: c.id.clone(),
        region: c.region,
        primitive: c.primitive,
        samples: c.samples.clone(),
        centre: c.centre,
        contacts: c.contacts.clone(),
        branches: c.branches.clone(),
    };
    if !split || primitive == EyePrimitive::SKIN || piece.layer.role.as_deref() == Some("LOWER") {
        let mut out = obs;
        out.parts = vec![as_part(&out)];
        return out;
    }
    let mut upper_idx = Vec::new();
    let mut lower_idx = Vec::new();
    for (i, q) in p.iter().enumerate() {
        if (q.y - upper.at(q.x).y).abs() <= (q.y - lower.at(q.x).y).abs() {
            upper_idx.push(i);
        } else {
            lower_idx.push(i);
        }
    }
    let lower_stations = lower
        .points
        .iter()
        .enumerate()
        .filter(|&(i, pt)| lower.observed[i] && (0.15..=0.85).contains(&pt.x))
        .count();
    let lower_span = if lower_idx.is_empty() {
        0.0
    } else {
        let mut mn = f32::INFINITY;
        let mut mx = f32::NEG_INFINITY;
        for &i in &lower_idx {
            mn = mn.min(p[i].x);
            mx = mx.max(p[i].x);
        }
        mx - mn
    };
    let min_grp = (p.len() / 20).max(3);
    let has_both = !upper_idx.is_empty()
        && !lower_idx.is_empty()
        && lower_stations >= 6
        && lower_span > 0.25
        && upper_idx.len() >= min_grp
        && lower_idx.len() >= min_grp;
    if !has_both {
        let mut out = obs;
        out.parts = vec![as_part(&out)];
        return out;
    }
    let mut parts = Vec::with_capacity(2);
    for (rim, idxs) in [(EyeRegion::UPPER, upper_idx), (EyeRegion::LOWER, lower_idx)] {
        let sub = Piece {
            layer: piece.layer,
            key: format!("{}:{}", piece.key, rim.lower_name()),
            rw: piece.rw,
            rh: piece.rh,
            step: piece.step,
            pixels: idxs.iter().map(|&i| piece.pixels[i]).collect(),
            samples: idxs.iter().map(|&i| p[i]).collect(),
            side: piece.side,
            hint: piece.hint,
        };
        let sub_comp = build_component(inputs, eye, &sub, upper, lower, false);
        let mut pt = as_part(&sub_comp);
        pt.region = rim;
        parts.push(pt);
    }
    let mut out = obs;
    out.parts = parts;
    out
}

fn trace_branches(
    inputs: &DecodedEyeInputs,
    piece: &Piece,
    eye: &EyeFit,
    stroke: &EyeStroke,
) -> Vec<EyeBranch> {
    let mut skeleton = vec![false; piece.rw * piece.rh];
    for &p in &piece.pixels {
        skeleton[p] = true;
    }
    let on = |skel: &[bool], x: isize, y: isize| -> bool {
        x >= 0
            && y >= 0
            && x < piece.rw as isize
            && y < piece.rh as isize
            && skel[y as usize * piece.rw + x as usize]
    };
    let mut removed = Vec::with_capacity(piece.pixels.len());
    let mut changed = true;
    while changed {
        changed = false;
        for phase in 0..2 {
            removed.clear();
            for &p in &piece.pixels {
                if !skeleton[p] {
                    continue;
                }
                let x = (p % piece.rw) as isize;
                let y = (p / piece.rw) as isize;
                let n = [
                    on(&skeleton, x, y - 1),
                    on(&skeleton, x + 1, y - 1),
                    on(&skeleton, x + 1, y),
                    on(&skeleton, x + 1, y + 1),
                    on(&skeleton, x, y + 1),
                    on(&skeleton, x - 1, y + 1),
                    on(&skeleton, x - 1, y),
                    on(&skeleton, x - 1, y - 1),
                ];
                let neighbours = n.iter().filter(|&&b| b).count();
                let transitions = (0..8).filter(|&i| !n[i] && n[(i + 1) % 8]).count();
                let keep = if phase == 0 {
                    (n[0] && n[2] && n[4]) || (n[2] && n[4] && n[6])
                } else {
                    (n[0] && n[2] && n[6]) || (n[0] && n[4] && n[6])
                };
                if (2..=6).contains(&neighbours) && transitions == 1 && !keep {
                    removed.push(p);
                }
            }
            if !removed.is_empty() {
                for &p in &removed {
                    skeleton[p] = false;
                }
                changed = true;
            }
        }
    }
    let neighbours = |skel: &[bool], p: usize| -> Vec<usize> {
        let x = (p % piece.rw) as isize;
        let y = (p / piece.rw) as isize;
        let mut out = Vec::new();
        for dy in -1..=1 {
            for dx in -1..=1 {
                if (dx != 0 || dy != 0) && on(skel, x + dx, y + dy) {
                    out.push((y + dy) as usize * piece.rw + (x + dx) as usize);
                }
            }
        }
        out
    };
    let to_pt = |p: usize| -> EyePoint {
        let rx = inputs.align(
            piece.layer.left + ((p % piece.rw) as f32 + 0.5) * piece.step as f32,
            piece.layer.top + ((p / piece.rw) as f32 + 0.5) * piece.step as f32,
        );
        let q = eye.to_eye(rx.0, rx.1);
        EyePoint { x: q.0, y: q.1 }
    };
    let endpoints: Vec<usize> = piece
        .pixels
        .iter()
        .copied()
        .filter(|&p| skeleton[p] && neighbours(&skeleton, p).len() == 1)
        .collect();
    let Some(root) = piece
        .pixels
        .iter()
        .copied()
        .filter(|&p| skeleton[p])
        .min_by(|&a, &b| {
            let qa = to_pt(a);
            let qb = to_pt(b);
            (qa.y - stroke.at(qa.x).y)
                .abs()
                .total_cmp(&(qb.y - stroke.at(qb.x).y).abs())
        })
    else {
        return Vec::new();
    };
    let mut parents = vec![-1isize; skeleton.len()];
    let mut queue = Vec::with_capacity(piece.pixels.len());
    queue.push(root);
    parents[root] = root as isize;
    let mut head = 0;
    while head < queue.len() {
        let p = queue[head];
        head += 1;
        for q in neighbours(&skeleton, p) {
            if parents[q] < 0 {
                parents[q] = p as isize;
                queue.push(q);
            }
        }
    }
    let mut result = Vec::new();
    for tip in endpoints {
        if tip == root || parents[tip] < 0 {
            continue;
        }
        let tip_pt = to_pt(tip);
        if (tip_pt.y - stroke.at(tip_pt.x).y).abs() <= stroke.half_width(tip_pt.x) {
            continue;
        }
        let mut chain = Vec::new();
        let mut cursor = tip;
        loop {
            chain.push(cursor);
            let q = to_pt(cursor);
            if (q.y - stroke.at(q.x).y).abs() <= stroke.half_width(q.x) && chain.len() > 1 {
                break;
            }
            if cursor == root {
                break;
            }
            cursor = parents[cursor] as usize;
        }
        let q: Vec<EyePoint> = chain.into_iter().map(to_pt).collect();
        if q.len() >= 2 && q[0].distance(*q.last().unwrap()) > 1.5 / eye.width {
            let root_pt = *q.last().unwrap();
            let tip_p = q[0];
            let rev: Vec<EyePoint> = q.into_iter().rev().collect();
            result.push(EyeBranch {
                root: root_pt,
                tip: tip_p,
                points: rev,
            });
        }
    }
    result
}

