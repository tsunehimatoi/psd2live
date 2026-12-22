//! Advanced mode on small rigs whose exact answer is known: a forearm baked at 30° keys, a link baked along an arc.

use crate::advanced::{Advanced, EXACT_LINKS, SKIN};
use crate::eval::Evaluator;
use crate::rig::*;

fn rotate(x: f32, y: f32, degrees: f32) -> [f32; 2] {
    let (s, c) = degrees.to_radians().sin_cos();
    [x * c - y * s, x * s + y * c]
}

fn rotation(id: &str, parent: Option<usize>, pivot: Option<Grid<Pivot>>) -> Deformer {
    Deformer {
        id: id.into(), parent, part: None, visible: true, enabled: true, opacity: 1.0, multiply: WHITE, screen: BLACK, channels: vec![],
        kind: DeformerKind::Rotation { base_angle: 0.0, pivot, flip_x: false, flip_y: false, shapes: vec![] },
    }
}

fn axis_grid<F>(parameter: usize, keys: &[f32], forms: Vec<F>) -> Grid<F> {
    Grid::new(vec![Axis { parameter, keys: keys.to_vec() }], forms.into_iter().enumerate().map(|(i, f)| (vec![i as u16], f)).collect()).unwrap()
}

fn base_rig(parameters: Vec<Parameter>, deformers: Vec<Deformer>, meshes: Vec<Mesh>) -> Rig {
    let transform_order = (0..deformers.len()).collect();
    Rig {
        canvas: Canvas { width: 512.0, height: 512.0, origin_x: 0.0, origin_y: 0.0, pixels_per_unit: None },
        parameters, deformers, bones: vec![], parts: vec![], meshes, surface_slices: vec![], glues: vec![],
        render: RenderGroup { part: None, draw_order: 500, channels: vec![], composite: None, children: vec![] },
        textures: vec![], physics_fps: 0.0, physics_gravity: [0.0, -1.0], physics_wind: [0.0, 0.0], physics: vec![], clips: vec![], roles: vec![], gui: None, meta: vec![], expressions: vec![], hit_areas: vec![], user_data: vec![], poses: vec![], pose_fade_in: 0.0,
        extensions: Extensions::default(),
        transform_order,
    }
}

const KEYS: [f32; 7] = [-90.0, -60.0, -30.0, 0.0, 30.0, 60.0, 90.0];
const ELBOW: [f32; 2] = [0.0, 100.0];

/// An upper arm (home, at the origin) and a forearm turning about the elbow on parameter 0. The mesh hangs
/// from the upper arm: its first two vertices on the upper arm, the rest along the forearm, baked rigidly at
/// every key and so interpolated along chords between them.
pub(crate) fn arm() -> (Rig, Vec<f32>) {
    let forearm: Vec<[f32; 2]> = vec![[10.0, 40.0], [-10.0, 80.0], [0.0, 60.0], [20.0, 120.0], [-15.0, 160.0]];
    let rest: Vec<f32> = forearm.iter().enumerate().flat_map(|(i, p)| if i < 2 { [p[0], p[1]] } else { [p[0] + ELBOW[0], p[1] + ELBOW[1]] }).collect();
    let offsets = KEYS.iter().map(|k| {
        let mut d = vec![0.0; rest.len()];
        for v in 2..forearm.len() {
            let q = rotate(forearm[v][0], forearm[v][1], *k);
            d[v * 2] = q[0] - forearm[v][0];
            d[v * 2 + 1] = q[1] - forearm[v][1];
        }
        d
    }).collect();
    let pivots = KEYS.iter().map(|k| Pivot { x: ELBOW[0], y: ELBOW[1], angle: *k, scale: 1.0 }).collect();
    let mesh = Mesh {
        id: "arm".into(), name: "arm".into(), parent: Some(0), blend: 0, alpha_blend: 0, masked_by: vec![], invert_mask: false, culling: false,
        visible: true, page: -1,
        geometry: Some(Geometry { positions: rest.clone(), uvs: vec![0.0; rest.len()], indices: vec![0, 1, 2, 2, 3, 4] }),
        offsets: Some(axis_grid(0, &KEYS, offsets)), channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK, shapes: vec![],
        influences: vec![], slice_of: None, slice_shapes: vec![],
    };
    let mut rig = base_rig(
        vec![Parameter { id: "Elbow".into(), name: "Elbow".into(), min: -90.0, max: 90.0, default: 0.0, blend: false, repeat: false }],
        vec![rotation("upper", None, None), rotation("forearm", Some(0), Some(axis_grid(0, &KEYS, pivots)))],
        vec![mesh],
    );
    rig.extensions.skins.push(Skin { mesh: 0, axes: vec![(0, KEYS.to_vec())], bones: vec![0, 1], from: vec![], to: vec![], weight: vec![] });
    (rig, forearm.iter().flat_map(|p| *p).collect())
}

/// Where the forearm's vertices truly are at [angle]: rotated rigidly about the elbow.
fn exact(forearm: &[f32], angle: f32) -> Vec<f32> {
    (0..forearm.len() / 2).flat_map(|v| {
        let (x, y) = (forearm[v * 2], forearm[v * 2 + 1]);
        if v < 2 { [x, y] } else { let q = rotate(x, y, angle); [q[0] + ELBOW[0], q[1] + ELBOW[1]] }
    }).collect()
}

fn worst(a: &[f32], b: &[f32]) -> f32 {
    a.iter().zip(b).map(|(x, y)| (x - y).abs()).fold(0.0, f32::max)
}

#[test]
fn a_cut_vertex_can_follow_another_vertex_on_its_mesh() {
    let (mut rig, _) = arm();
    let mut evaluator = Evaluator::new();
    let before = evaluator.evaluate(&rig, &[30.0]).vertices[0].clone();
    rig.glues.push(Glue {
        id: "partition-follow".into(), mesh_a: 0, mesh_b: 0, intensity: 1.0,
        pairs: vec![GluePair { a: 2, b: 0, weight_a: 0.5, weight_b: 0.0 }], channels: vec![],
    });
    rig.lift_legacy_glues().unwrap();
    assert!(rig.glues.is_empty());
    let after = &evaluator.evaluate(&rig, &[30.0]).vertices[0];
    assert_eq!(&after[..4], &before[..4]);
    assert_eq!(&after[6..], &before[6..]);
    for k in 0..2 {
        assert!((after[4 + k] - (before[4 + k] + before[k]) * 0.5).abs() < 1e-5);
    }
}

#[test]
fn skinning_follows_the_arc_between_keys_and_the_bake_at_them() {
    let (rig, forearm) = arm();
    let mut advanced = Advanced::new();
    assert_eq!(advanced.set(&rig, SKIN | EXACT_LINKS), SKIN);
    let (mut core, mut skinned) = (Evaluator::new(), Evaluator::new());
    for angle in [-90.0, -75.0, -44.0, -30.0, 0.0, 7.5, 15.0, 30.0, 51.0, 90.0] {
        let want = exact(&forearm, angle);
        let baked = core.evaluate(&rig, &[angle]).vertices[0].clone();
        let live = skinned.evaluate_ext(&rig, &[angle], Some(&mut advanced)).vertices[0].clone();
        assert!(worst(&live, &want) < 1e-3, "at {}: {:?} vs {:?}", angle, live, want);
        if KEYS.contains(&angle) {
            assert!(worst(&live, &baked) < 1e-3);
        } else if angle != 7.5 && angle != 51.0 {
            // Halfway between keys the chord of the outermost vertex falls short by r (1 - cos 15°), over a pixel.
            assert!(worst(&baked, &want) > 0.5, "the bake should cut the chord at {}", angle);
        }
    }
}

#[test]
fn off_or_without_extensions_advanced_evaluation_is_the_core_one() {
    let (rig, _) = arm();
    let mut advanced = Advanced::new();
    let (mut core, mut off) = (Evaluator::new(), Evaluator::new());
    for angle in [-80.0, -12.5, 0.0, 44.0] {
        let a = core.evaluate(&rig, &[angle]).vertices[0].clone();
        let b = off.evaluate_ext(&rig, &[angle], Some(&mut advanced)).vertices[0].clone();
        assert_eq!(a.iter().map(|v| v.to_bits()).collect::<Vec<_>>(), b.iter().map(|v| v.to_bits()).collect::<Vec<_>>());
    }
    // Turned on and off again, nothing remains of it.
    advanced.set(&rig, SKIN);
    off.evaluate_ext(&rig, &[20.0], Some(&mut advanced));
    advanced.set(&rig, 0);
    let a = core.evaluate(&rig, &[20.0]).vertices[0].clone();
    let b = off.evaluate_ext(&rig, &[20.0], Some(&mut advanced)).vertices[0].clone();
    assert_eq!(a, b);
}

#[test]
fn a_virtual_bone_skins_as_the_rigs_own_rotation_would() {
    // The forearm folded away, as a skeleton bake leaves it: only the skinning knows it, as deformer 1 (= 1 + 0).
    let (mut rig, forearm) = arm();
    let bone = rig.deformers.pop().unwrap();
    rig.extensions.virtual_bones.push(bone);
    let mut advanced = Advanced::new();
    assert_eq!(advanced.set(&rig, SKIN), SKIN);
    for angle in [-77.0, -30.0, 12.0, 45.0, 88.0] {
        let live = Evaluator::new().evaluate_ext(&rig, &[angle], Some(&mut advanced)).vertices[0].clone();
        assert!(worst(&live, &exact(&forearm, angle)) < 1e-3, "at {}", angle);
    }
    // Hosts can read its frame: the elbow, turned.
    let frame = advanced.bone_frame(&rig, &[45.0], 1).unwrap();
    let elbow = frame.apply(0.0, 0.0);
    assert!((elbow[0] - ELBOW[0]).abs() < 1e-4 && (elbow[1] - ELBOW[1]).abs() < 1e-4);
    assert!((frame.c - 45f32.to_radians().sin()).abs() < 1e-5);
}

/// A triangle hanging from its two top corners, its free corner dropping onto a circle collider below.
fn hanging() -> Rig {
    use crate::sim::Simulation;
    let mesh = Mesh {
        id: "cloth".into(), name: "cloth".into(), parent: None, blend: 0, alpha_blend: 0, masked_by: vec![], invert_mask: false, culling: false,
        visible: true, page: -1,
        geometry: Some(Geometry { positions: vec![0.0, 0.0, 20.0, 0.0, 10.0, 30.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
        offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK, shapes: vec![],
        influences: vec![], slice_of: None, slice_shapes: vec![],
    };
    let mut rig = base_rig(vec![], vec![], vec![mesh]);
    let sim = Simulation {
        fps: 60.0, substeps: 8, gravity: [0.0, -980.0], wind: [0.0, 0.0], pin_compliance: 1e-4, targets: vec![(0, 0)],
        inv_mass: vec![1.0; 3], damping: vec![1.0; 3], wind_factor: vec![1.0; 3], pin_weight: vec![1.0, 1.0, 0.0],
        goal_compliance: vec![-1.0; 3], goal_offset_x: vec![0.0; 3], goal_offset_y: vec![0.0; 3], anchors: vec![None; 3],
        stretch_a: vec![0, 1], stretch_b: vec![2, 2], stretch_rest: vec![31.6, 31.6], stretch_compliance: vec![1e-8; 2], compression_compliance: vec![1e-3; 2],
        colliders: vec![0],
        ..Default::default()
    };
    rig.extensions.simulations.push(sim);
    rig.extensions.simulation_overrides.push((vec![], vec![]));
    // A circle of radius 8 just left of where the free corner hangs, in canvas pixels (y down).
    rig.extensions.colliders.push(Collider {
        id: "ball".into(), capsule: false, deformer: None, mesh: None, vertex_a: 0, vertex_b: 0,
        a: [4.0, 36.0], b: [4.0, 36.0], radius_a: 8.0, radius_b: 8.0, friction: 0.0, mode: 0,
        stiffness: 1.0, restitution: 0.0, normal_angle: 90.0,
        open_arc_start: 0.0, open_arc_sweep: 0.0, inside: false,
    });
    rig
}

#[test]
fn a_simulated_mesh_hangs_and_keeps_out_of_its_collider() {
    use crate::advanced::{COLLISION, SIM};
    let rig = hanging();
    let mut advanced = Advanced::new();
    assert_eq!(Advanced::available(&rig), SIM | COLLISION);
    assert_eq!(advanced.set(&rig, SIM | COLLISION), SIM | COLLISION);
    let mut evaluator = Evaluator::new();
    let mut free = [0.0f32; 2];
    for frame in 0..240 {
        evaluator.evaluate_ext(&rig, &[], Some(&mut advanced));
        advanced.step_simulations(&rig, &[], if frame == 0 { 0.0 } else { 1.0 / 60.0 }, &mut evaluator.pose);
        let v = &evaluator.pose.vertices[0];
        // The pinned corners stay put; the free one never enters the ball.
        assert_eq!(&v[..4], &[0.0, 0.0, 20.0, 0.0]);
        free = [v[4], v[5]];
        assert!(free.iter().all(|c| c.is_finite()));
        assert!((free[0] - 4.0).hypot(free[1] - 36.0) >= 8.0 - 1e-3, "frame {} at {:?}", frame, free);
    }
    // At rest it hangs below its pins, pushed off the ball to the right and kept at its length.
    assert!(free[0] > 10.0 && free[1] > 25.0, "{:?}", free);
    assert!((free[0] - 0.0).hypot(free[1]) < 31.6 * 1.05);
    // Without collision it drops back to where it was drawn, straight under its pins.
    advanced.set(&rig, SIM);
    for frame in 0..240 {
        evaluator.evaluate_ext(&rig, &[], Some(&mut advanced));
        advanced.step_simulations(&rig, &[], if frame == 0 { 0.0 } else { 1.0 / 60.0 }, &mut evaluator.pose);
    }
    let v = &evaluator.pose.vertices[0];
    assert!((v[4] - 10.0).abs() < 1.0, "{:?}", v);
}

#[test]
fn cloth_grab_click_has_zero_jump_and_drag_is_critically_damped() {
    use crate::advanced::SIM;
    let rig = hanging();
    let mut advanced = Advanced::new();
    assert_eq!(advanced.set(&rig, SIM), SIM);
    let mut evaluator = Evaluator::new();
    // Let the hanging triangle settle to rest under gravity.
    for frame in 0..180 {
        evaluator.evaluate_ext(&rig, &[], Some(&mut advanced));
        advanced.step_simulations(&rig, &[], if frame == 0 { 0.0 } else { 1.0 / 60.0 }, &mut evaluator.pose);
    }
    let rest_x = evaluator.pose.vertices[0][4];
    let rest_y = evaluator.pose.vertices[0][5];

    // 1. Click 30 px away from the free vertex with single-point mode (radius = 0) and DO NOT drag.
    let grab_id = advanced.grab_begin(&rig, rest_x + 30.0, rest_y - 10.0, 0.0, 0.0012, 18000.0);
    assert!(grab_id != 0, "Expected grab to pick the free vertex within tolerance");
    for _ in 0..12 {
        evaluator.evaluate_ext(&rig, &[], Some(&mut advanced));
        advanced.step_simulations(&rig, &[], 1.0 / 60.0, &mut evaluator.pose);
        let dx = evaluator.pose.vertices[0][4] - rest_x;
        let dy = evaluator.pose.vertices[0][5] - rest_y;
        assert!(dx.hypot(dy) < 0.75, "Click without drag jumped by ({}, {})", dx, dy);
    }

    // 2. Smoothly drag +18 px to the right: cloth must follow smoothly without overshooting or exploding.
    let mut prev_x = evaluator.pose.vertices[0][4];
    let mut max_frame_jump = 0.0f32;
    for step in 1..=20 {
        let target_x = rest_x + 30.0 + (step as f32 / 20.0) * 18.0;
        assert!(advanced.grab_move(grab_id, target_x, rest_y - 10.0));
        evaluator.evaluate_ext(&rig, &[], Some(&mut advanced));
        advanced.step_simulations(&rig, &[], 1.0 / 60.0, &mut evaluator.pose);
        let cur_x = evaluator.pose.vertices[0][4];
        assert!(cur_x.is_finite() && evaluator.pose.vertices[0][5].is_finite());
        max_frame_jump = max_frame_jump.max((cur_x - prev_x).abs());
        prev_x = cur_x;
    }
    assert!(prev_x > rest_x + 5.0, "Cloth should follow drag smoothly, got x={} vs rest={}", prev_x, rest_x);
    assert!(max_frame_jump < 2.0, "Per-frame displacement should stay smooth, got {}", max_frame_jump);

    // 3. Sudden 400 px mouse fling past stretch limits must remain finite and well-damped.
    assert!(advanced.grab_move(grab_id, rest_x + 430.0, rest_y - 10.0));
    for _ in 0..30 {
        evaluator.evaluate_ext(&rig, &[], Some(&mut advanced));
        advanced.step_simulations(&rig, &[], 1.0 / 60.0, &mut evaluator.pose);
        let v = &evaluator.pose.vertices[0];
        assert!(v.iter().all(|c| c.is_finite()));
        assert!((v[4] - 0.0).hypot(v[5]) < 35.0, "Taut stretch must stay bounded, got {:?}", &v[4..6]);
    }
    assert!(advanced.grab_end(grab_id));
}

#[test]
fn behaviors_and_expressions_do_not_pile_up_over_updates() {
    use crate::expression::{Blend, Expression};
    use crate::ffi::*;
    // A head turn with the roles breathing and gaze drive, and an expression that adds to it.
    let (mut rig, _) = arm();
    rig.parameters[0].id = "ParamAngleX".into();
    rig.roles = vec![Role { role: "AngleX".into(), parameters: vec![0] }];
    rig.expressions = vec![Expression { id: "add".into(), name: "add".into(), fade_in: 0.1, fade_out: 0.1, parameters: vec![(0, Blend::Add, 5.0)] }];
    let handle = Box::into_raw(Box::new(Handle::new(std::sync::Arc::new(Model::new(rig)))));
    unsafe {
        p2l_behaviors(handle, 2 | 4);
        p2l_look_at(handle, 1.0, 0.0);
        p2l_expression(handle, 0);
        for _ in 0..3000 {
            p2l_update(handle, 1.0 / 60.0);
        }
        // The host's pose is untouched; what was evaluated is that pose with one frame's layers on it.
        assert_eq!(*p2l_parameter_values(handle), 0.0);
        let current = *p2l_parameter_current(handle);
        assert!(current > 5.0 && current <= 90.0 + 5.0 + 1.0, "{}", current);
        p2l_rig_free(handle);
    }
}

#[test]
fn given_weights_are_used_as_they_are() {
    let (mut rig, forearm) = arm();
    // The fit would find these: the upper arm's two vertices on bone 0, the forearm's on bone 1.
    rig.extensions.skins[0].from = vec![0, 0, 1, 1, 1];
    rig.extensions.skins[0].to = vec![0, 0, 1, 1, 1];
    rig.extensions.skins[0].weight = vec![0.0; 5];
    let mut advanced = Advanced::new();
    advanced.set(&rig, SKIN);
    let live = Evaluator::new().evaluate_ext(&rig, &[45.0], Some(&mut advanced)).vertices[0].clone();
    assert!(worst(&live, &exact(&forearm, 45.0)) < 1e-3);
}

#[test]
fn a_link_baked_along_an_arc_interpolates_on_it() {
    // A child pivot keyed every 60° on a circle of radius 50 about (20, 30) in its parent's space.
    let keys = [-60.0, 0.0, 60.0];
    let at = |a: f32| { let q = rotate(0.0, 50.0, a); Pivot { x: 20.0 + q[0], y: 30.0 + q[1], angle: a, scale: 1.0 } };
    let mut rig = base_rig(
        vec![Parameter { id: "Link".into(), name: "Link".into(), min: -60.0, max: 60.0, default: 0.0, blend: false, repeat: false }],
        vec![rotation("host", None, None), rotation("child", Some(0), Some(axis_grid(0, &keys, keys.iter().map(|k| at(*k)).collect())))],
        vec![],
    );
    rig.extensions.arcs.push(Arc { deformer: 1, parameter: 0, center: [20.0, 30.0] });
    let mut advanced = Advanced::new();
    assert_eq!(advanced.set(&rig, EXACT_LINKS), EXACT_LINKS);
    let origin = |t: &crate::eval::Transform| match t { crate::eval::Transform::Rotation { origin, .. } => *origin, _ => unreachable!() };
    for angle in [-45.0, -20.0, 10.0, 30.0, 59.0] {
        let want = at(angle);
        let live = origin(&Evaluator::new().evaluate_ext(&rig, &[angle], Some(&mut advanced)).deformers[1]);
        assert!((live[0] - want.x).abs() < 1e-3 && (live[1] - want.y).abs() < 1e-3, "{} {:?} vs {:?}", angle, live, (want.x, want.y));
        let chord = origin(&Evaluator::new().evaluate(&rig, &[angle]).deformers[1]);
        assert!((chord[0] - 20.0).hypot(chord[1] - 30.0) < 50.0 - 1e-2);
    }
}

#[test]
fn incremental_eval_matches_fresh_eval_across_advanced_modes_and_toggles() {
    // 1. Virtual-bone SKIN + toggling SKIN on/off on a reused Evaluator.
    let (mut rig_vb, _) = arm();
    let bone = rig_vb.deformers.pop().unwrap();
    rig_vb.extensions.virtual_bones.push(bone);
    let mut adv_inc = Advanced::new();
    let mut adv_fresh = Advanced::new();
    let mut ev_inc = Evaluator::new();

    for &(flags, angle) in &[
        (0u32, 0.0f32),
        (SKIN, 0.0),
        (SKIN, 0.0),
        (SKIN, 22.5),
        (SKIN, -48.0),
        (0, -48.0),
        (0, 15.0),
        (SKIN, 15.0),
    ] {
        adv_inc.set(&rig_vb, flags);
        adv_fresh.set(&rig_vb, flags);
        let got = ev_inc.evaluate_ext(&rig_vb, &[angle], Some(&mut adv_inc)).vertices[0].clone();
        let want = Evaluator::new().evaluate_ext(&rig_vb, &[angle], Some(&mut adv_fresh)).vertices[0].clone();
        assert_eq!(
            got.iter().map(|v| v.to_bits()).collect::<Vec<_>>(),
            want.iter().map(|v| v.to_bits()).collect::<Vec<_>>(),
            "SKIN virtual bone parity failed at flags={flags}, angle={angle}"
        );
    }

    // 2. EXACT_LINKS arc toggle and incremental sweep on a reused Evaluator.
    let keys = [-60.0, 0.0, 60.0];
    let at = |a: f32| { let q = rotate(0.0, 50.0, a); Pivot { x: 20.0 + q[0], y: 30.0 + q[1], angle: a, scale: 1.0 } };
    let mut rig_arc = base_rig(
        vec![Parameter { id: "Link".into(), name: "Link".into(), min: -60.0, max: 60.0, default: 0.0, blend: false, repeat: false }],
        vec![rotation("host", None, None), rotation("child", Some(0), Some(axis_grid(0, &keys, keys.iter().map(|k| at(*k)).collect())))],
        vec![],
    );
    rig_arc.extensions.arcs.push(Arc { deformer: 1, parameter: 0, center: [20.0, 30.0] });
    let mut adv_arc_inc = Advanced::new();
    let mut adv_arc_fresh = Advanced::new();
    let mut ev_arc = Evaluator::new();
    for &(flags, angle) in &[(0u32, 15.0f32), (EXACT_LINKS, 15.0), (EXACT_LINKS, 15.0), (EXACT_LINKS, -35.0), (0, -35.0)] {
        adv_arc_inc.set(&rig_arc, flags);
        adv_arc_fresh.set(&rig_arc, flags);
        let got = format!("{:?}", ev_arc.evaluate_ext(&rig_arc, &[angle], Some(&mut adv_arc_inc)).deformers[1]);
        let want = format!("{:?}", Evaluator::new().evaluate_ext(&rig_arc, &[angle], Some(&mut adv_arc_fresh)).deformers[1]);
        assert_eq!(got, want, "EXACT_LINKS parity failed at flags={flags}, angle={angle}");
    }

    // 3. SIM mode: repeated frames with identical parameters must still regenerate clean goal vertices before stepping.
    let rig_sim = hanging();
    let mut adv_sim_inc = Advanced::new();
    let mut adv_sim_fresh = Advanced::new();
    adv_sim_inc.set(&rig_sim, crate::advanced::SIM | crate::advanced::COLLISION);
    adv_sim_fresh.set(&rig_sim, crate::advanced::SIM | crate::advanced::COLLISION);
    let mut ev_sim = Evaluator::new();
    for frame in 0..30 {
        let dt = if frame == 0 { 0.0 } else { 1.0 / 60.0 };
        ev_sim.evaluate_ext(&rig_sim, &[], Some(&mut adv_sim_inc));
        adv_sim_inc.step_simulations(&rig_sim, &[], dt, &mut ev_sim.pose);

        let mut fresh_ev = Evaluator::new();
        fresh_ev.evaluate_ext(&rig_sim, &[], Some(&mut adv_sim_fresh));
        adv_sim_fresh.step_simulations(&rig_sim, &[], dt, &mut fresh_ev.pose);

        assert_eq!(
            ev_sim.pose.vertices[0].iter().map(|v| v.to_bits()).collect::<Vec<_>>(),
            fresh_ev.pose.vertices[0].iter().map(|v| v.to_bits()).collect::<Vec<_>>(),
            "SIM parity mismatch at frame {frame}"
        );
    }
}

#[test]
fn native_bone_collider_and_surface_slice_anchors_resolve_without_panic() {
    let mut rig = hanging();
    // Add a parameter + a native Bone (at transform index = deformers.len() = 0) that rotates 90 deg.
    rig.parameters.push(Parameter {
        id: "Turn".into(), name: "Turn".into(), min: 0.0, max: 90.0, default: 0.0, blend: false, repeat: false,
    });
    let bone = Bone {
        id: "B_coll".into(), name: "B_coll".into(), parent: None, part: None,
        visible: true, enabled: true, flip_x: false, flip_y: false,
        rest_x: 10.0, rest_y: 20.0, rest_angle: 0.0, length: 40.0,
        pivot: Some(axis_grid(0, &[0.0, 90.0], vec![
            Pivot { x: 10.0, y: 20.0, angle: 0.0, scale: 1.0 },
            Pivot { x: 10.0, y: 20.0, angle: 90.0, scale: 1.0 },
        ])),
        shapes: vec![],
    };
    let bone_transform_idx = rig.deformers.len();
    rig.bones.push(bone);
    rig.transform_order = Rig::compute_transform_order(&rig.deformers, &rig.bones).unwrap();

    // Add a SurfaceSlice sharing host mesh 0's deformed vertices.
    let slice_idx = rig.meshes.len();
    rig.meshes.push(Mesh {
        id: "strand_slice".into(), name: "strand_slice".into(), parent: None,
        blend: 0, alpha_blend: 0, masked_by: vec![], invert_mask: false, culling: false,
        visible: true, page: -1,
        geometry: Some(Geometry { positions: vec![], uvs: vec![0.0; 10], indices: vec![0, 1, 2] }),
        offsets: None, channels: vec![], draw_order: 501.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
        shapes: vec![], influences: vec![], slice_of: Some(0), slice_shapes: vec![],
    });
    // Point simulation target + pin anchor + mesh-attached collider + wall collider at the SurfaceSlice,
    // and attach a second collider to the native Bone!
    rig.extensions.simulations[0].targets = vec![(slice_idx, 0)];
    rig.extensions.simulations[0].anchors[0] = Some((slice_idx, 0));
    rig.extensions.colliders.clear();
    rig.extensions.colliders.push(Collider {
        id: "bone_ball".into(), capsule: false, deformer: Some(bone_transform_idx), mesh: None,
        vertex_a: 0, vertex_b: 0, a: [20.0, 0.0], b: [20.0, 0.0], radius_a: 12.0, radius_b: 12.0, friction: 0.2,
        mode: 0, stiffness: 1.0, restitution: 0.0, normal_angle: 90.0, open_arc_start: 0.0, open_arc_sweep: 0.0, inside: false,
    });
    rig.extensions.colliders.push(Collider {
        id: "slice_ball".into(), capsule: false, deformer: None, mesh: Some(slice_idx),
        vertex_a: 0, vertex_b: 0, a: [0.0, 0.0], b: [0.0, 0.0], radius_a: 8.0, radius_b: 8.0, friction: 0.1,
        mode: 0, stiffness: 1.0, restitution: 0.0, normal_angle: 90.0, open_arc_start: 0.0, open_arc_sweep: 0.0, inside: false,
    });
    rig.extensions.simulations[0].colliders = vec![0, 1];
    rig.extensions.wall_colliders.push(WallCollider {
        id: "slice_wall".into(), mesh: Some(slice_idx), vertex: 0,
        points: vec![0.0, 0.0, 20.0, 0.0], open_segments: vec![],
        two_sided: true, flip_normal: false, friction: 0.1, stiffness: 1.0, restitution: 0.0, sim_mask: u32::MAX,
    });

    let mut adv = Advanced::new();
    // Verify `bone_frame` resolves the native bone at Turn=90 deg directly (before/without pose.deformers):
    // local (20, 0) rotated 90 deg around (10, 20) -> (10, 40) in canvas space (Y down).
    let frame = adv.bone_frame(&rig, &[90.0], bone_transform_idx).expect("native bone frame");
    let pt = frame.apply(20.0, 0.0);
    assert!((pt[0] - 10.0).abs() < 1e-3 && (pt[1] - 40.0).abs() < 1e-3, "bone_frame applied={pt:?}");

    // Step simulation with SIM | COLLISION enabled at Turn=90 deg: must not panic on SurfaceSlice target/anchor/wall/collider
    // and must place the native-bone collider at (10, 40).
    let enabled = adv.set(&rig, crate::advanced::SIM | crate::advanced::COLLISION);
    assert_eq!(enabled, crate::advanced::SIM | crate::advanced::COLLISION);
    let mut ev = Evaluator::new();
    for frame in 0..5 {
        let dt = if frame == 0 { 0.0 } else { 1.0 / 60.0 };
        ev.evaluate_ext(&rig, &[90.0], Some(&mut adv));
        adv.step_simulations(&rig, &[90.0], dt, &mut ev.pose);
    }
    let placed: Vec<[f32; 6]> = adv.placed_colliders().collect();
    assert_eq!(placed.len(), 2);
    assert!(
        (placed[0][0] - 10.0).abs() < 1e-3 && (placed[0][1] - 40.0).abs() < 1e-3,
        "native-bone collider placed at {:?}, expected (10, 40)",
        placed[0]
    );
    assert!(ev.pose.vertices[0].iter().all(|v| v.is_finite()));
}
