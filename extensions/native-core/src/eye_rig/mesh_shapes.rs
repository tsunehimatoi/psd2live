//! Fitted eye motion parameter naming, keyframe grid generation, and lid/pupil blend shapes.

#![allow(dead_code, non_camel_case_types)]

use super::{hump, sample_min_dist, Bounds, EyeFit, EyeMesh, EyeOptions, EyePoint, EyePose, EyeRig, Side};
use crate::rig_ir::{
    BlendBinding, BlendLimit, BlendLimitPoint, ChannelValue, KeyAxis, KeyCell, KeyGrid, MeshShape,
    Rgb,
};
use std::collections::HashMap;

pub struct FittedEyeMotion {
    pub rigs: HashMap<Side, EyeRig>,
    pub options: EyeOptions,
}

impl FittedEyeMotion {
    pub fn side_at(&self, layer_id: &str, x: f32, y: f32) -> Option<Side> {
        let mut best: Option<(Side, f32)> = None;
        for (&side, eye) in &self.rigs {
            let (u, v) = eye.fit.to_eye(x, y);
            let pt = EyePoint { x: u, y: v };
            let mut min_d = f32::INFINITY;
            let mut has_samples = false;
            if let Some(ref art) = eye.fit.artwork {
                for c in art.components_for_layer(layer_id) {
                    if !c.samples.is_empty() {
                        has_samples = true;
                        min_d = min_d.min(sample_min_dist(&c.samples, pt));
                    }
                }
            }
            let d = if has_samples {
                min_d
            } else {
                let cu = u.clamp(0.0, 1.0);
                let cv = v.clamp(
                    EyeFit::sample(&eye.fit.upper, u),
                    EyeFit::sample(&eye.fit.lower, u),
                );
                (u - cu).hypot(v - cv)
            } * eye.fit.width;
            if best.map(|b| d < b.1).unwrap_or(true) {
                best = Some((side, d));
            }
        }
        best.map(|b| b.0)
    }
}

pub fn open_param(side: Side) -> &'static str {
    if side == Side::LEFT {
        "ParamEyeLOpen"
    } else {
        "ParamEyeROpen"
    }
}

pub fn smile_param(side: Side) -> &'static str {
    if side == Side::LEFT {
        "ParamEyeLSmile"
    } else {
        "ParamEyeRSmile"
    }
}

pub fn form_param(side: Side) -> &'static str {
    if side == Side::LEFT {
        "ParamEyeLForm"
    } else {
        "ParamEyeRForm"
    }
}

pub fn squint_param(side: Side) -> &'static str {
    if side == Side::LEFT {
        "ParamEyeLSquint"
    } else {
        "ParamEyeRSquint"
    }
}

pub fn bounce_param(side: Side) -> &'static str {
    if side == Side::LEFT {
        "ParamEyeLBounce"
    } else {
        "ParamEyeRBounce"
    }
}

pub fn open_keys(eye: &EyeRig, options: &EyeOptions) -> Vec<f32> {
    let mut keys = eye.keys.clone();
    if options.wide {
        keys.push(1.5);
        keys.push(2.0);
    }
    keys
}

fn form_deltas(
    mesh: EyeMesh,
    positions: &[f32],
    frame: Bounds,
    eye: &EyeRig,
    pose: &EyePose,
    layer_id: Option<&str>,
) -> Vec<f32> {
    let mut delta = vec![0.0f32; positions.len()];
    let fw = frame.width().max(1e-4);
    let fh = frame.height().max(1e-4);
    for i in (0..positions.len()).step_by(2) {
        let (dx, dy) = eye.move_vertex(mesh, positions[i], positions[i + 1], pose, layer_id);
        delta[i] = dx / fw;
        delta[i + 1] = dy / fh;
    }
    delta
}

pub fn lid_grid(
    mesh: EyeMesh,
    side: Side,
    positions: &[f32],
    frame: Bounds,
    eye: &EyeRig,
    options: &EyeOptions,
    layer_id: Option<&str>,
) -> KeyGrid<Vec<f32>> {
    let keys = open_keys(eye, options);
    let mut axes = vec![KeyAxis {
        parameter: open_param(side).to_string(),
        keys: keys.clone(),
    }];
    if options.smile {
        axes.push(KeyAxis {
            parameter: smile_param(side).to_string(),
            keys: vec![0.0, 1.0],
        });
    }
    let smiles: &[f32] = if options.smile { &[0.0, 1.0] } else { &[0.0] };
    let mut cells = Vec::with_capacity(smiles.len() * keys.len());
    for (s, &smile_val) in smiles.iter().enumerate() {
        for (o, &open_val) in keys.iter().enumerate() {
            let d = if open_val == 1.0 && smile_val == 0.0 {
                vec![0.0f32; positions.len()]
            } else {
                let pose = if smile_val == 0.0 || open_val > 1.0 {
                    eye.pose(open_val)
                } else {
                    eye.smile_pose(open_val)
                };
                form_deltas(mesh, positions, frame, eye, &pose, layer_id)
            };
            cells.push(KeyCell {
                coordinate: if options.smile {
                    vec![o as i32, s as i32]
                } else {
                    vec![o as i32]
                },
                form: d,
            });
        }
    }
    KeyGrid { axes, cells }
}

pub fn paired_lid_grid(
    mesh: EyeMesh,
    layer_id: &str,
    positions: &[f32],
    frame: Bounds,
    eyes: &FittedEyeMotion,
) -> Option<KeyGrid<Vec<f32>>> {
    if eyes.rigs.is_empty() {
        return None;
    }
    let mut ordered: Vec<(Side, &EyeRig)> = eyes.rigs.iter().map(|(&s, r)| (s, r)).collect();
    ordered.sort_by_key(|(s, _)| *s);
    let owner: Vec<Option<usize>> = (0..positions.len() / 2)
        .map(|i| {
            eyes.side_at(layer_id, positions[i * 2], positions[i * 2 + 1])
                .and_then(|s| ordered.iter().position(|(os, _)| *os == s))
        })
        .collect();
    let grids: Vec<KeyGrid<Vec<f32>>> = ordered
        .iter()
        .map(|&(s, r)| lid_grid(mesh, s, positions, frame, r, &eyes.options, Some(layer_id)))
        .collect();
    let mut cells = vec![KeyCell {
        coordinate: Vec::new(),
        form: vec![0.0f32; positions.len()],
    }];
    for (index, grid) in grids.iter().enumerate() {
        let mut next = Vec::with_capacity(cells.len() * grid.cells.len());
        for prefix in &cells {
            for cell in &grid.cells {
                let mut delta = prefix.form.clone();
                for i in 0..delta.len() {
                    if owner[i / 2] == Some(index) {
                        delta[i] = cell.form[i];
                    }
                }
                let mut coordinate = prefix.coordinate.clone();
                coordinate.extend_from_slice(&cell.coordinate);
                next.push(KeyCell { coordinate, form: delta });
            }
        }
        cells = next;
    }
    let axes = grids.into_iter().flat_map(|g| g.axes).collect();
    Some(KeyGrid { axes, cells })
}

pub fn iris_grid(
    side: Side,
    positions: &[f32],
    frame: Bounds,
    iris_bottom: f32,
    eye: &EyeRig,
    options: &EyeOptions,
    centroid_x: f32,
    centroid_y: f32,
    jelly_squash: f32,
    jelly_stretch: f32,
) -> Option<KeyGrid<Vec<f32>>> {
    if !options.squash {
        return None;
    }
    let mut opens = vec![0.0f32, eye.crease, 1.0];
    if options.wide {
        opens.push(2.0);
    }
    let jellies = [-1.0f32, 0.0, 1.0];
    let fw = frame.width().max(1e-4);
    let fh = frame.height().max(1e-4);
    let mut cells = Vec::with_capacity(opens.len() * jellies.len());
    for (o, &open) in opens.iter().enumerate() {
        let scale_y = if open < 1.0 {
            0.82 + 0.18 * (open / eye.crease).clamp(0.0, 1.0)
        } else {
            1.0
        };
        for (j, &val) in jellies.iter().enumerate() {
            let sx = 1.0 - val * jelly_squash / 100.0;
            let sy = 1.0 + val * jelly_stretch / 100.0;
            let mut delta = vec![0.0f32; positions.len()];
            for i in (0..positions.len()).step_by(2) {
                let jx = centroid_x + (positions[i] - centroid_x) * sx;
                let jy = centroid_y + (positions[i + 1] - centroid_y) * sy;
                let y = iris_bottom + (jy - iris_bottom) * scale_y;
                delta[i] = (jx - positions[i]) / fw;
                delta[i + 1] = (y - positions[i + 1]) / fh;
            }
            cells.push(KeyCell {
                coordinate: vec![j as i32, o as i32],
                form: delta,
            });
        }
    }
    Some(KeyGrid {
        axes: vec![
            KeyAxis {
                parameter: "ParamEyeBallForm".into(),
                keys: jellies.to_vec(),
            },
            KeyAxis {
                parameter: open_param(side).into(),
                keys: opens,
            },
        ],
        cells,
    })
}

pub fn drawing_opacity(
    side: Side,
    closed_line: bool,
    swap: bool,
    max_open: f32,
) -> KeyGrid<ChannelValue> {
    let mut keys = if swap {
        vec![0.0, EyeRig::SWAP, 1.0]
    } else {
        vec![0.0, 1.0]
    };
    if max_open > 1.0 {
        keys.push(max_open);
    }
    let cells = keys
        .iter()
        .enumerate()
        .map(|(i, &v)| {
            let alpha = if !closed_line {
                if v == 0.0 {
                    0.0
                } else {
                    1.0
                }
            } else if swap {
                if v == 0.0 {
                    1.0
                } else {
                    0.0
                }
            } else {
                (1.0 - v).clamp(0.0, 1.0)
            };
            KeyCell {
                coordinate: vec![i as i32],
                form: ChannelValue::Scalar(alpha),
            }
        })
        .collect();
    KeyGrid {
        axes: vec![KeyAxis {
            parameter: open_param(side).into(),
            keys,
        }],
        cells,
    }
}

pub fn opacity_grid(
    tag: &str,
    role: Option<&str>,
    side: Side,
    eye: &EyeRig,
    options: &EyeOptions,
) -> Option<KeyGrid<ChannelValue>> {
    let (mut keys, mut vals) = if options.lid_fade
        && tag == "EYELASH"
        && matches!(role, Some("LID") | Some("SHADOW"))
    {
        (
            vec![0.0, eye.crease + 0.15, 0.75, 1.0],
            vec![0.0, 0.0, 1.0, 1.0],
        )
    } else if options.highlight && tag == "IRIDES" && role == Some("HIGHLIGHT") {
        (
            vec![0.0, eye.crease, (eye.crease + 1.0) * 0.5, 1.0],
            vec![0.0, 0.0, 1.0, 1.0],
        )
    } else {
        return None;
    };
    if options.wide {
        keys.push(2.0);
        vals.push(*vals.last().unwrap());
    }
    let cells = vals
        .into_iter()
        .enumerate()
        .map(|(i, v)| KeyCell {
            coordinate: vec![i as i32],
            form: ChannelValue::Scalar(v),
        })
        .collect();
    Some(KeyGrid {
        axes: vec![KeyAxis {
            parameter: open_param(side).into(),
            keys,
        }],
        cells,
    })
}

pub fn closed_line_grid(
    side: Side,
    positions: &[f32],
    frame: Bounds,
    eye: &EyeRig,
    options: &EyeOptions,
) -> Option<KeyGrid<Vec<f32>>> {
    let drawn = eye.fit.closed.as_ref()?;
    if !options.smile {
        return None;
    }
    let fw = frame.width().max(1e-4);
    let fh = frame.height().max(1e-4);
    let mut bent = vec![0.0f32; positions.len()];
    for i in (0..positions.len()).step_by(2) {
        let (u, _) = eye.fit.to_eye(positions[i], positions[i + 1]);
        let (dx, dy) = eye.fit.canvas_delta(
            0.0,
            EyeFit::sample(&eye.smile_stroke_closed, u) - EyeFit::sample(drawn, u),
        );
        bent[i] = dx / fw;
        bent[i + 1] = dy / fh;
    }
    Some(KeyGrid {
        axes: vec![KeyAxis {
            parameter: smile_param(side).into(),
            keys: vec![0.0, 1.0],
        }],
        cells: vec![
            KeyCell {
                coordinate: vec![0],
                form: vec![0.0; positions.len()],
            },
            KeyCell {
                coordinate: vec![1],
                form: bent,
            },
        ],
    })
}

pub fn lid_shapes(
    mesh: EyeMesh,
    side: Side,
    positions: &[f32],
    frame: Bounds,
    eye: &EyeRig,
    options: &EyeOptions,
    layer_id: Option<&str>,
    rest_order: f32,
    rest_opacity: f32,
    rest_mul: Rgb,
    rest_scr: Rgb,
) -> Vec<BlendBinding<MeshShape>> {
    let h = eye.opening;
    let fade = vec![BlendLimit {
        parameter: open_param(side).into(),
        points: vec![
            BlendLimitPoint {
                value: eye.crease,
                weight: 0.0,
            },
            BlendLimitPoint {
                value: (eye.crease + 1.0) * 0.5,
                weight: 1.0,
            },
        ],
    }];
    let make_shape = |param: &str,
                      keys: &[f32],
                      neutral: usize,
                      limits: Vec<BlendLimit>,
                      pose_at: &dyn Fn(f32) -> EyePose|
     -> BlendBinding<MeshShape> {
        let shapes = keys
            .iter()
            .enumerate()
            .map(|(i, &key)| {
                if i == neutral {
                    None
                } else {
                    let pose = pose_at(key);
                    let deltas = form_deltas(mesh, positions, frame, eye, &pose, layer_id);
                    Some(MeshShape {
                        deltas,
                        draw_order: rest_order,
                        opacity: rest_opacity,
                        multiply: rest_mul.clone(),
                        screen: rest_scr.clone(),
                    })
                }
            })
            .collect();
        BlendBinding {
            parameter: param.to_string(),
            keys: keys.to_vec(),
            neutral_index: neutral as i32,
            shapes,
            limits,
        }
    };

    let mut out = Vec::new();
    if options.gaze {
        let k = options.gaze_follow;
        let by = make_shape("ParamEyeBallY", &[-1.0, 0.0, 1.0], 1, fade.clone(), &|y| {
            if y > 0.0 {
                eye.shape(
                    |u| -0.14 * k * h * hump(u),
                    |u| -0.05 * k * h * hump(u),
                )
            } else {
                eye.shape(
                    |u| 0.22 * k * h * hump(u),
                    |u| 0.06 * k * h * hump(u),
                )
            }
        });
        let bx = make_shape("ParamEyeBallX", &[-1.0, 0.0, 1.0], 1, fade.clone(), &|x| {
            let toward = x * if eye.fit.axis_x >= 0.0 { 1.0 } else { -1.0 };
            eye.shape(
                |u| -0.06 * k * h * hump(u) * (u - 0.5) * 2.0 * toward,
                |_| 0.0,
            )
        });
        out.push(by.clone());
        out.push(bx.clone());
        if side != Side::NONE {
            let mut sx = bx;
            sx.parameter = if side == Side::LEFT {
                "ParamEyeBallLX"
            } else {
                "ParamEyeBallRX"
            }
            .into();
            let mut sy = by;
            sy.parameter = if side == Side::LEFT {
                "ParamEyeBallLY"
            } else {
                "ParamEyeBallRY"
            }
            .into();
            out.push(sy);
            out.push(sx);
        }
    }
    if options.emotion {
        let k = options.emotion_strength;
        out.push(make_shape(
            form_param(side),
            &[-1.0, 0.0, 1.0],
            1,
            fade.clone(),
            &|f| {
                if f > 0.0 {
                    eye.shape(
                        |u| 0.32 * k * h * hump(u) * (1.15 - u),
                        |u| -0.08 * k * h * hump(u),
                    )
                } else {
                    eye.shape(
                        |u| k * h * hump(u) * (-0.18 * (1.0 - u) + 0.22 * u),
                        |u| -0.04 * k * h * hump(u),
                    )
                }
            },
        ));
        out.push(make_shape(
            squint_param(side),
            &[0.0, 1.0],
            0,
            fade.clone(),
            &|_| {
                eye.shape(
                    |u| 0.1 * k * h * hump(u),
                    |u| -0.32 * k * h * hump(u),
                )
            },
        ));
    }
    if options.brow_coupling {
        let k = options.brow_strength;
        let yp = if side == Side::LEFT {
            "ParamBrowLY"
        } else {
            "ParamBrowRY"
        };
        let ap = if side == Side::LEFT {
            "ParamBrowLAngle"
        } else {
            "ParamBrowRAngle"
        };
        out.push(make_shape(yp, &[-1.0, 0.0, 1.0], 1, fade.clone(), &|b| {
            if b < 0.0 {
                eye.shape(
                    |u| 0.16 * k * h * hump(u) * (1.1 - 0.4 * u),
                    |_| 0.0,
                )
            } else {
                eye.shape(|u| -0.1 * k * h * hump(u), |_| 0.0)
            }
        }));
        out.push(make_shape(ap, &[-1.0, 0.0, 1.0], 1, fade.clone(), &|a| {
            eye.shape(
                |u| -0.14 * k * a * h * hump(u) * (1.0 - u) * 1.6,
                |_| 0.0,
            )
        }));
    }
    if options.aftershock {
        let k = options.softness;
        out.push(make_shape(
            bounce_param(side),
            &[-1.0, 0.0, 1.0],
            1,
            Vec::new(),
            &|b| {
                eye.shape(
                    |u| -0.09 * k * b * h * hump(u),
                    |u| 0.02 * k * b * h * hump(u),
                )
            },
        ));
    }
    out
}

pub fn pupil_shapes(
    side: Side,
    positions: &[f32],
    frame: Bounds,
    iris: Bounds,
    options: &EyeOptions,
    rest_order: f32,
    rest_opacity: f32,
    rest_mul: Rgb,
    rest_scr: Rgb,
) -> Vec<BlendBinding<MeshShape>> {
    if !options.brow_coupling {
        return Vec::new();
    }
    let fw = frame.width().max(1e-4);
    let fh = frame.height().max(1e-4);
    let cx = iris.center_x();
    let cy = iris.center_y();
    let scaled = |k: f32| -> MeshShape {
        let mut deltas = vec![0.0f32; positions.len()];
        for i in (0..positions.len()).step_by(2) {
            deltas[i] = (positions[i] - cx) * (k - 1.0) / fw;
            deltas[i + 1] = (positions[i + 1] - cy) * (k - 1.0) / fh;
        }
        MeshShape {
            deltas,
            draw_order: rest_order,
            opacity: rest_opacity,
            multiply: rest_mul.clone(),
            screen: rest_scr.clone(),
        }
    };
    let y = if side == Side::LEFT {
        "ParamBrowLY"
    } else {
        "ParamBrowRY"
    };
    let k = 0.08 * options.brow_strength;
    vec![BlendBinding {
        parameter: y.to_string(),
        keys: vec![-1.0, 0.0, 1.0],
        neutral_index: 1,
        shapes: vec![Some(scaled(1.0 + k * 0.5)), None, Some(scaled(1.0 - k))],
        limits: Vec::new(),
    }]
}
