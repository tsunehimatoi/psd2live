//! The evaluation rules, each on a small rig with the editor's result for it.

use crate::eval::Evaluator;
use crate::rig::*;

pub(crate) fn parameter(id: &str, min: f32, max: f32, default: f32) -> Parameter {
    Parameter { id: id.into(), name: id.into(), min, max, default, blend: false, repeat: false }
}

fn blend_parameter(id: &str, min: f32, max: f32) -> Parameter {
    Parameter { blend: true, ..parameter(id, min, max, 0.0) }
}

pub(crate) fn single<F>(form: F) -> Grid<F> {
    Grid::new(vec![], vec![(vec![], form)]).unwrap()
}

pub(crate) fn grid<F>(parameter: usize, keys: &[f32], forms: Vec<F>) -> Grid<F> {
    Grid::new(vec![Axis { parameter, keys: keys.to_vec() }], forms.into_iter().enumerate().map(|(i, f)| (vec![i as u16], f)).collect()).unwrap()
}

fn deformer(id: &str, parent: Option<usize>, kind: DeformerKind) -> Deformer {
    Deformer { id: id.into(), parent, part: None, visible: true, enabled: true, opacity: 1.0, multiply: WHITE, screen: BLACK, channels: vec![], kind }
}

pub(crate) fn rotation(id: &str, parent: Option<usize>, base_angle: f32, pivot: Grid<Pivot>, flip_x: bool, flip_y: bool) -> Deformer {
    deformer(id, parent, DeformerKind::Rotation { base_angle, pivot: Some(pivot), flip_x, flip_y, shapes: vec![] })
}

fn warp(id: &str, parent: Option<usize>, points: Vec<f32>) -> Deformer {
    deformer(id, parent, DeformerKind::Warp { columns: 1, rows: 1, bilinear: true, lattice: Some(single(points)), shapes: vec![] })
}

pub(crate) fn pivot(x: f32, y: f32, angle: f32, scale: f32) -> Pivot {
    Pivot { x, y, angle, scale }
}

/// A mesh with its first vertices at [positions]; the triangle is only for validity.
pub(crate) fn mesh(id: &str, parent: Option<usize>, positions: Vec<f32>) -> Mesh {
    let n = positions.len();
    Mesh {
        id: id.into(), name: id.into(), parent, blend: 0, alpha_blend: 0, masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
        geometry: Some(Geometry { uvs: vec![0.0; n], indices: vec![0, 1, 2], positions }),
        offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK, shapes: vec![],
        influences: vec![], slice_of: None, slice_shapes: vec![],
    }
}

pub(crate) fn rig(parameters: Vec<Parameter>, deformers: Vec<Deformer>, meshes: Vec<Mesh>) -> Rig {
    let transform_order = (0..deformers.len()).collect();
    Rig {
        canvas: Canvas { width: 512.0, height: 512.0, origin_x: 0.0, origin_y: 0.0, pixels_per_unit: None },
        parameters, deformers, bones: vec![], parts: vec![], meshes, surface_slices: vec![], glues: vec![],
        render: RenderGroup { part: None, draw_order: 500, channels: vec![], composite: None, children: vec![] },
        textures: vec![], physics_fps: 0.0, physics_gravity: [0.0, -1.0], physics_wind: [0.0, 0.0], physics: vec![], clips: vec![], roles: vec![], gui: None, meta: vec![], expressions: vec![], hit_areas: vec![], user_data: vec![], poses: vec![], pose_fade_in: 0.0, extensions: Extensions::default(),
        transform_order,
    }
}

fn close(got: &[f32], want: &[f32], tolerance: f32) {
    assert_eq!(got.len(), want.len());
    for (g, w) in got.iter().zip(want) {
        assert!((g - w).abs() <= tolerance, "got {:?}, want {:?}", got, want);
    }
}

/// The frame of the child of the last deformer: origin and the 10 px unit axes.
const AXES: [f32; 6] = [0.0, 0.0, 10.0, 0.0, 0.0, 10.0];

fn frame(r: &Rig, values: &[f32]) -> Vec<f32> {
    let mut e = Evaluator::new();
    let v = e.evaluate(r, values).vertices[0].clone();
    vec![v[0], v[1], v[2] - v[0], v[3] - v[1], v[4] - v[0], v[5] - v[1]]
}

fn axis_angle(f: &[f32]) -> f32 {
    f[3].atan2(f[2]).to_degrees()
}

#[test]
fn the_base_angle_turns_a_rotation_on_top_of_its_keyed_angle() {
    let r = rig(vec![], vec![rotation("R", None, 45.0, single(pivot(100.0, 100.0, 20.0, 1.0)), false, false)], vec![mesh("M", Some(0), AXES.to_vec())]);
    assert!((axis_angle(&frame(&r, &[])) - 65.0).abs() < 1e-3);
}

#[test]
fn a_rotation_under_a_warp_turns_with_the_lattice_and_keeps_its_size() {
    // A lattice turned by half a radian (28.648°) and scaled by 20.
    let (c, s) = (0.5f32.cos(), 0.5f32.sin());
    let points = vec![200.0, 200.0, 200.0 + 200.0 * c, 200.0 + 200.0 * s, 200.0 - 200.0 * s, 200.0 + 200.0 * c, 200.0 + 200.0 * (c - s), 200.0 + 200.0 * (s + c)];
    let r = rig(vec![], vec![warp("W", None, points), rotation("R", Some(0), 45.0, single(pivot(0.5, 0.5, 0.0, 1.0)), false, false)], vec![mesh("M", Some(1), AXES.to_vec())]);
    let f = frame(&r, &[]);
    close(&f[..2], &[239.82, 335.70], 0.01);
    assert!((axis_angle(&f) - 73.648).abs() < 1e-2);
    assert!(((f[2] * f[2] + f[3] * f[3]).sqrt() - 10.0).abs() < 1e-3);
}

#[test]
fn a_parent_flip_places_the_child_and_a_vertical_one_turns_it_half_way() {
    for (parent_x, parent_y, want) in [(true, false, 30.0f32), (false, true, -150.0)] {
        let r = rig(vec![], vec![
            rotation("P", None, 0.0, single(pivot(250.0, 250.0, 30.0, 1.5)), parent_x, parent_y),
            rotation("R", Some(0), 0.0, single(pivot(20.0, 10.0, 0.0, 1.0)), false, false),
        ], vec![mesh("M", Some(1), AXES.to_vec())]);
        assert!((axis_angle(&frame(&r, &[])) - want).abs() < 1e-3, "flips {} {}", parent_x, parent_y);
    }
}

#[test]
fn a_negative_parent_scale_keeps_the_child_upright() {
    let r = rig(vec![], vec![
        rotation("P", None, 0.0, single(pivot(100.0, 100.0, 0.0, -1.0)), false, false),
        rotation("R", Some(0), 0.0, single(pivot(0.0, 0.0, 0.0, 1.0)), false, false),
    ], vec![mesh("M", Some(1), AXES.to_vec())]);
    // The scale negates the axes and the half turn negates them back.
    close(&frame(&r, &[]), &[100.0, 100.0, 10.0, 0.0, 0.0, 10.0], 1e-3);
}

#[test]
fn missing_cells_hold_zero_offsets_and_zero_lattices() {
    let axes = vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }, Axis { parameter: 1, keys: vec![0.0, 1.0] }];
    // Vertex i moves 1 px in x only in cell i; cell 3 is missing.
    let cells: Vec<(Vec<u16>, Vec<f32>)> = [(0, 0), (1, 0), (0, 1)].iter().enumerate()
        .map(|(i, (a, b))| (vec![*a, *b], (0..8).map(|k| if k == i * 2 { 1.0 } else { 0.0 }).collect())).collect();
    let mut m = mesh("M", None, vec![1000.0, 2000.0, 1000.0, 2000.0, 1000.0, 2000.0, 1000.0, 2000.0]);
    m.offsets = Some(Grid::new(axes, cells).unwrap());
    let r = rig(vec![parameter("A", 0.0, 1.0, 0.0), parameter("B", 0.0, 1.0, 0.0)], vec![], vec![m]);
    let mut e = Evaluator::new();
    close(&e.evaluate(&r, &[0.5, 0.5]).vertices[0], &[1000.25, 2000.0, 1000.25, 2000.0, 1000.25, 2000.0, 1000.0, 2000.0], 1e-4);
}

#[test]
fn keyforms_snap_to_keys_within_a_thousandth_and_blend_shapes_do_not() {
    let mut m = mesh("M", None, vec![0.0; 6]);
    m.offsets = Some(grid(0, &[0.0, 1.0], vec![vec![0.0; 6], vec![100.0; 6]]));
    m.shapes = vec![Binding {
        parameter: 1, keys: vec![0.0, 1.0], neutral: 0, limits: vec![],
        shapes: vec![None, Some(MeshShape { deltas: vec![0.0; 6], draw_order: 500.0, opacity: 0.0, multiply: WHITE, screen: BLACK })],
    }];
    let r = rig(vec![parameter("A", 0.0, 1.0, 0.0), blend_parameter("S", 0.0, 1.0)], vec![], vec![m]);
    let mut e = Evaluator::new();
    let pose = e.evaluate(&r, &[0.9995, 0.9995]);
    assert_eq!(pose.vertices[0][0], 100.0);
    assert!((pose.opacity[0] - 0.0005).abs() < 1e-5);
}

#[test]
fn a_repeating_parameter_keeps_both_ends_and_wraps_beyond() {
    let mut p = parameter("C", -30.0, 30.0, 0.0);
    p.repeat = true;
    assert_eq!(p.normalize(30.0), -30.0);
    assert_eq!(p.normalize(-30.0), -30.0);
    assert!((p.normalize(40.0) + 20.0).abs() < 1e-4);
}

#[test]
fn blend_shapes_move_toward_targets_from_the_default_pose_with_limits() {
    // A rotation keyed on A, with a shape on S whose target is relative to the pivot at A's default.
    let pivots = grid(2, &[0.0, 1.0], vec![pivot(20.0, 10.0, 10.0, 1.0), pivot(30.0, 10.0, 30.0, 2.0)]);
    let mut child = rotation("R", None, 0.0, pivots, false, false);
    if let DeformerKind::Rotation { shapes, .. } = &mut child.kind {
        shapes.push(Binding {
            parameter: 1, keys: vec![0.0, 1.0], neutral: 0,
            shapes: vec![None, Some(PivotShape { pivot: pivot(10.0, 0.0, 40.0, 1.5), flip_x: false, flip_y: false, opacity: 1.0, multiply: BLACK, screen: BLACK })],
            limits: vec![Limit { parameter: 2, points: vec![(-1.0, 0.2), (0.0, 1.0), (1.0, 0.5)] }],
        });
    }
    let params = vec![blend_parameter("S", -1.0, 1.0), blend_parameter("T", 0.0, 1.0), parameter("A", 0.0, 1.0, 0.25)];
    let r = rig(params, vec![child], vec![mesh("M", Some(0), AXES.to_vec())]);
    // A = 1: the pivot is at 30° and the shape adds (40 - 15) at the limit's weight of 0.5.
    let f = frame(&r, &[0.0, 1.0, 1.0]);
    assert!((axis_angle(&f) - 42.5).abs() < 1e-3);
    // Scale 2 + (1.5 - 1.25) / 2.
    assert!(((f[2] * f[2] + f[3] * f[3]).sqrt() / 10.0 - 2.125).abs() < 1e-4);
}

#[test]
fn opacity_clamps_at_every_stage() {
    let mut w = warp("W", None, vec![0.0, 0.0, 100.0, 0.0, 0.0, 100.0, 100.0, 100.0]);
    w.opacity = -0.5;
    let mut m = mesh("M", Some(0), vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0]);
    m.opacity = -0.5;
    let r = rig(vec![], vec![w], vec![m]);
    let mut e = Evaluator::new();
    assert_eq!(e.evaluate(&r, &[]).opacity[0], 0.0);
}

#[test]
fn behaviors_blink_breathe_and_follow_the_gaze() {
    use crate::behavior::*;
    let params = vec![parameter("Eye", 0.0, 1.0, 1.0), parameter("Breath", 0.0, 1.0, 0.0), parameter("AngleX", -30.0, 30.0, 0.0), parameter("Mouth", 0.0, 1.0, 0.0)];
    let mut r = rig(params, vec![], vec![]);
    r.roles = vec![
        Role { role: "EyeBlink".into(), parameters: vec![0] },
        Role { role: "Breath".into(), parameters: vec![1] },
        Role { role: "AngleX".into(), parameters: vec![2] },
        Role { role: "LipSync".into(), parameters: vec![3] },
    ];
    let mut b = Behaviors::default();
    b.enabled = BLINK | LOOK | LIP_SYNC;
    b.look_at(1.0, 0.0);
    b.lip_sync(0.5);
    let mut closed = false;
    let mut last = vec![];
    for _ in 0..600 {
        let mut values = r.defaults();
        b.update(&r, 1.0 / 60.0, &mut values);
        closed |= values[0] < 0.05;
        last = values;
    }
    assert!(closed, "the eyes close within ten seconds");
    assert!((last[2] - 30.0).abs() < 0.5, "gaze settles at the target: {}", last[2]);
    assert_eq!(last[3], 0.5);
    assert_eq!(last[1], 0.0, "breathing is off");
}

#[test]
fn groups_sort_by_their_parts_blended_draw_order_and_orders_tie_within_one() {
    use crate::eval::render_order;
    let part = |id: &str, order: i32, channels: Channels| Part {
        id: id.into(), name: id.into(), visible: true, sketch: false, group_mode: 0, draw_order: order, children: vec![], channels,
        composite: Composite { blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK },
        shapes: vec![],
    };
    let keyed = vec![(Channel::DrawOrder, grid(0, &[0.0, 1.0], vec![ChannelValue::Scalar(500.0), ChannelValue::Scalar(100.0)]))];
    let mut r = rig(vec![parameter("A", 0.0, 1.0, 0.0)], vec![], vec![mesh("a", None, vec![0.0; 6]), mesh("b", None, vec![0.0; 6]), mesh("c", None, vec![0.0; 6])]);
    r.parts = vec![part("P", 500, keyed), part("Q", 300, vec![])];
    let group = |part: usize, meshes: &[usize]| RenderNode::Group(RenderGroup {
        part: Some(part), draw_order: 0, channels: vec![], composite: None, children: meshes.iter().map(|m| RenderNode::Mesh(*m)).collect(),
    });
    r.render = RenderGroup { part: None, draw_order: 500, channels: vec![], composite: None, children: vec![group(0, &[0, 1]), group(1, &[2])] };
    // Within P, a (500.6) and b (500.4) tie at 500 and keep tree order.
    r.meshes[0].draw_order = 500.6;
    r.meshes[1].draw_order = 500.4;
    let mut e = Evaluator::new();
    assert_eq!(render_order(&r, e.evaluate(&r, &[0.0])), vec![2, 0, 1], "Q (300) behind P (500)");
    assert_eq!(render_order(&r, e.evaluate(&r, &[1.0])), vec![0, 1, 2], "P keyed to 100 moves behind Q");
}

#[test]
fn deformer_multiply_and_screen_colors_cascade_to_child_deformers_and_meshes() {
    let mut parent = rotation("P", None, 0.0, single(pivot(0.0, 0.0, 0.0, 1.0)), false, false);
    parent.multiply = [0.5, 0.8, 1.0];
    parent.screen = [0.2, 0.0, 0.5];

    let mut child = warp("W", Some(0), vec![0.0, 0.0, 100.0, 0.0, 0.0, 100.0, 100.0, 100.0]);
    child.multiply = [0.6, 0.5, 0.4];
    child.screen = [0.5, 0.25, 0.2];

    let mut m = mesh("M", Some(1), vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0]);
    m.multiply = [0.5, 1.0, 0.5];
    m.screen = [0.0, 0.2, 0.5];

    let r = rig(vec![], vec![parent, child], vec![m]);
    let mut e = Evaluator::new();
    let pose = e.evaluate(&r, &[]);
    // Multiply: 0.5 * 0.6 * 0.5 = 0.15; 0.8 * 0.5 * 1.0 = 0.40; 1.0 * 0.4 * 0.5 = 0.20
    close(&pose.multiply[0], &[0.15, 0.40, 0.20], 1e-5);
    // Screen(a, b) = a + b - a*b:
    // ch0: screen(0.0, screen(0.5, 0.2)) = screen(0.0, 0.6) = 0.6
    // ch1: screen(0.2, screen(0.25, 0.0)) = screen(0.2, 0.25) = 0.4
    // ch2: screen(0.5, screen(0.2, 0.5)) = screen(0.5, 0.6) = 0.8
    close(&pose.screen[0], &[0.6, 0.4, 0.8], 1e-5);
}

#[test]
fn multiple_blend_limits_take_minimum_instead_of_product() {
    let mut m = mesh("M", None, vec![0.0; 6]);
    m.shapes = vec![Binding {
        parameter: 0,
        keys: vec![0.0, 1.0],
        neutral: 0,
        shapes: vec![
            None,
            Some(MeshShape {
                deltas: vec![100.0, 0.0, 0.0, 0.0, 0.0, 0.0],
                draw_order: 500.0,
                opacity: 1.0,
                multiply: WHITE,
                screen: BLACK,
            }),
        ],
        limits: vec![
            Limit { parameter: 1, points: vec![(0.0, 1.0), (1.0, 0.5)] },
            Limit { parameter: 2, points: vec![(0.0, 1.0), (1.0, 0.6)] },
        ],
    }];
    let r = rig(
        vec![
            blend_parameter("S", 0.0, 1.0),
            parameter("L1", 0.0, 1.0, 0.0),
            parameter("L2", 0.0, 1.0, 0.0),
        ],
        vec![],
        vec![m],
    );
    let mut e = Evaluator::new();
    // min(0.5, 0.6) = 0.5 -> delta 50.0 (not 0.5 * 0.6 = 0.30 -> 30.0)
    let pose = e.evaluate(&r, &[1.0, 1.0, 1.0]);
    assert!((pose.vertices[0][0] - 50.0).abs() < 1e-4, "got {}", pose.vertices[0][0]);
}

#[test]
fn hidden_parts_and_out_of_range_keyform_axes_omit_meshes_from_render_and_hit_tests() {
    use crate::eval::{hit_area_at, render_commands, render_order};

    // Mesh 0 is only authored on [0.5, 1.0] of parameter T in [0.0, 1.0].
    // Mesh 1 sits under a hidden parent part P0 -> child part P1.
    // Mesh 2 sits under a visible part P2.
    let mut m0 = mesh("Toggle", None, vec![0.0, 0.0, 20.0, 0.0, 0.0, 20.0]);
    m0.offsets = Some(grid(0, &[0.5, 1.0], vec![vec![0.0; 6], vec![10.0, 0.0, 10.0, 0.0, 10.0, 0.0]]));
    let m1 = mesh("HiddenPartMesh", None, vec![0.0, 0.0, 20.0, 0.0, 0.0, 20.0]);
    let m2 = mesh("ShownMesh", None, vec![50.0, 50.0, 70.0, 50.0, 50.0, 70.0]);

    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    let mut r = rig(vec![parameter("T", 0.0, 1.0, 0.0)], vec![], vec![m0, m1, m2]);
    r.parts = vec![
        Part { id: "P0".into(), name: "P0".into(), visible: false, sketch: false, group_mode: 0, draw_order: 500, children: vec![Child::Part(1)], channels: vec![], composite: comp.clone(), shapes: vec![] },
        Part { id: "P1".into(), name: "P1".into(), visible: true, sketch: false, group_mode: 2, draw_order: 500, children: vec![Child::Mesh(1)], channels: vec![], composite: comp.clone(), shapes: vec![] },
        Part { id: "P2".into(), name: "P2".into(), visible: true, sketch: false, group_mode: 0, draw_order: 500, children: vec![Child::Mesh(2)], channels: vec![], composite: comp.clone(), shapes: vec![] },
    ];
    r.render.children = vec![
        RenderNode::Mesh(0),
        RenderNode::Group(RenderGroup { part: Some(1), draw_order: 500, channels: vec![], composite: Some(comp), children: vec![RenderNode::Mesh(1)] }),
        RenderNode::Mesh(2),
    ];
    r.hit_areas = vec![
        ("ToggleArea".into(), "ToggleArea".into(), vec![0]),
        ("HiddenArea".into(), "HiddenArea".into(), vec![1]),
        ("ShownArea".into(), "ShownArea".into(), vec![2]),
    ];

    let mut e = Evaluator::new();
    // At T = 0.0, Mesh 0 is out of [0.5, 1.0] and Mesh 1 is hidden by ancestor Part P0 -> only Mesh 2 draws!
    let pose_off = e.evaluate(&r, &[0.0]);
    assert_eq!(pose_off.opacity[0], 0.0);
    assert_eq!(pose_off.vertices[0].len(), 6, "clamped vertices remain finite and sized for mask references");
    assert_eq!(render_order(&r, pose_off), vec![2]);
    assert_eq!(render_commands(&r, pose_off), vec![2]);
    assert_eq!(hit_area_at(&r, pose_off, 5.0, 5.0), None);
    assert_eq!(hit_area_at(&r, pose_off, 55.0, 55.0), Some(2));

    // At T = 0.75, Mesh 0 enters its active key range [0.5, 1.0] -> draws and hits!
    let pose_on = e.evaluate(&r, &[0.75]);
    assert_eq!(pose_on.opacity[0], 1.0);
    assert!((pose_on.vertices[0][0] - 5.0).abs() < 1e-4);
    assert_eq!(render_order(&r, pose_on), vec![0, 2]);
    assert_eq!(hit_area_at(&r, pose_on, 8.0, 5.0), Some(0));
}

#[test]
fn zero_vertex_meshes_are_omitted_from_render_order_while_surface_slices_draw() {
    let mut empty_mesh = mesh("Empty", None, vec![]);
    empty_mesh.draw_order = 100.0;
    let mut host = mesh("Host", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    host.draw_order = 200.0;
    let mut slice = mesh("Slice", None, vec![]);
    slice.draw_order = 300.0;
    slice.slice_of = Some(1);
    slice.geometry = Some(Geometry { positions: vec![], uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0], indices: vec![0, 1, 2] });
    let mut r = rig(vec![], vec![], vec![empty_mesh, host, slice]);
    r.render.children = vec![RenderNode::Mesh(0), RenderNode::Mesh(1), RenderNode::Mesh(2)];
    let mut e = Evaluator::new();
    let pose = e.evaluate(&r, &[]);
    assert_eq!(crate::render_order(&r, pose), vec![1, 2]);
    let mut cmds = Vec::new();
    let mut order = Vec::new();
    e.fill_render_lists(&r, &mut cmds, &mut order);
    assert_eq!(order, vec![1, 2]);
    assert_eq!(cmds, vec![1, 2]);
}

#[test]
fn parity_eps_span_isolated_part_blend_shapes_and_physics_forces() {
    // 1. EPS_SPAN = 0.0015 guard: keys closer than 0.0015 produce fraction = 0.
    let s = crate::eval::span(&[0.0, 0.001], 0.0005);
    assert_eq!(s.t, 0.0);

    // 2. Isolated Part BlendShapes apply opacity/multiply/screen deltas to part composite state.
    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    let mut r = rig(vec![parameter("B", 0.0, 1.0, 0.0)], vec![], vec![mesh("M0", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0])]);
    r.parts = vec![Part {
        id: "P_Iso".into(), name: "Iso".into(), visible: true, sketch: false, group_mode: 2, draw_order: 500,
        children: vec![Child::Mesh(0)], channels: vec![], composite: comp.clone(),
        shapes: vec![Binding {
            parameter: 0,
            keys: vec![0.0, 1.0],
            neutral: 0,
            shapes: vec![None, Some(PartShape { draw_order: 500.0, opacity: 0.4, multiply: [0.5, 0.5, 0.5], screen: [0.2, 0.2, 0.2] })],
            limits: vec![],
        }],
    }];
    r.render.children = vec![RenderNode::Group(RenderGroup {
        part: Some(0), draw_order: 500, channels: vec![], composite: Some(comp), children: vec![RenderNode::Mesh(0)],
    })];
    let mut e = Evaluator::new();
    let pose = e.evaluate(&r, &[0.5]);
    assert!((pose.part_opacity[0] - 0.7).abs() < 1e-4, "got {}", pose.part_opacity[0]);
    assert!((pose.part_multiply[0][0] - 0.75).abs() < 1e-4);
    assert!((pose.part_screen[0][0] - 0.1).abs() < 1e-4);

    // 3. Physics initializes gravity and wind from Rig.
    r.physics_gravity = [0.5, -0.5];
    r.physics_wind = [0.25, -0.1];
    let phys = crate::physics::Physics::new(&r);
    assert_eq!(phys.gravity, (0.5, 0.5));
    assert_eq!(phys.wind, (0.25, 0.1));
}

#[test]
fn render_mask_skips_inactive_masks() {
    let mut mask_mesh = mesh("Mask", None, vec![0.0, 0.0, 8.0, 0.0, 8.0, 8.0, 0.0, 8.0]);
    mask_mesh.visible = false;
    mask_mesh.page = 0;
    mask_mesh.geometry.as_mut().unwrap().indices = vec![0, 1, 2, 0, 2, 3];
    mask_mesh.geometry.as_mut().unwrap().uvs = vec![0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0];
    // Mask is only active when parameter 0 is in [0.5, 1.0].
    mask_mesh.offsets = Some(grid(0, &[0.5, 1.0], vec![vec![0.0; 8], vec![0.0; 8]]));

    let mut target_mesh = mesh("Target", None, vec![0.0, 0.0, 8.0, 0.0, 8.0, 8.0, 0.0, 8.0]);
    target_mesh.page = 0;
    target_mesh.masked_by = vec![0];
    target_mesh.geometry.as_mut().unwrap().indices = vec![0, 1, 2, 0, 2, 3];
    target_mesh.geometry.as_mut().unwrap().uvs = vec![0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0];

    let mut r = rig(vec![parameter("T", 0.0, 1.0, 0.0)], vec![], vec![mask_mesh, target_mesh]);
    r.render.children = vec![RenderNode::Mesh(0), RenderNode::Mesh(1)];
    let mut e = Evaluator::new();
    let tex = crate::png::Image { width: 2, height: 2, rgba: vec![255; 16] };

    // At T = 0.0, mask is out of range (mesh_active[0] == false) -> 0 coverage -> target draws 0 alpha.
    let pose_off = e.evaluate(&r, &[0.0]);
    let cmds_off = crate::eval::render_commands(&r, pose_off);
    let scene_off = crate::render::Scene { rig: &r, pose: pose_off, commands: &cmds_off, textures: &[Some(&tex)], groups: &[] };
    let mut out_off = vec![0.0f32; 8 * 8 * 4];
    crate::render::render(&scene_off, crate::render::Affine { a: 1.0, b: 0.0, c: 0.0, d: 1.0, tx: 0.0, ty: 0.0 }, 8, 8, &mut out_off, false);
    assert!(out_off.iter().all(|&v| v == 0.0), "Inactive mask mesh must not contribute coverage");

    // At T = 0.75, mask is in range (even though visible = false) -> contributes coverage -> target draws!
    let pose_on = e.evaluate(&r, &[0.75]);
    let cmds_on = crate::eval::render_commands(&r, pose_on);
    let scene_on = crate::render::Scene { rig: &r, pose: pose_on, commands: &cmds_on, textures: &[Some(&tex)], groups: &[] };
    let mut out_on = vec![0.0f32; 8 * 8 * 4];
    crate::render::render(&scene_on, crate::render::Affine { a: 1.0, b: 0.0, c: 0.0, d: 1.0, tx: 0.0, ty: 0.0 }, 8, 8, &mut out_on, false);
    assert!(out_on.iter().any(|&v| v > 0.5), "Active mask mesh (even with visible=false) must contribute coverage");
}

fn assert_pose_bit_exact(got: &crate::eval::Pose, want: &crate::eval::Pose, label: &str) {
    assert_eq!(got.vertices.len(), want.vertices.len(), "{label}: vertices count");
    for (m, (gv, wv)) in got.vertices.iter().zip(&want.vertices).enumerate() {
        let gb: Vec<u32> = gv.iter().map(|v| v.to_bits()).collect();
        let wb: Vec<u32> = wv.iter().map(|v| v.to_bits()).collect();
        assert_eq!(gb, wb, "{label}: mesh {m} vertices mismatch");
    }
    let bits_f32 = |s: &[f32]| -> Vec<u32> { s.iter().map(|v| v.to_bits()).collect() };
    let bits_rgb = |s: &[Rgb]| -> Vec<[u32; 3]> { s.iter().map(|c| [c[0].to_bits(), c[1].to_bits(), c[2].to_bits()]).collect() };
    assert_eq!(bits_f32(&got.opacity), bits_f32(&want.opacity), "{label}: opacity");
    assert_eq!(bits_f32(&got.draw_order), bits_f32(&want.draw_order), "{label}: draw_order");
    assert_eq!(bits_rgb(&got.multiply), bits_rgb(&want.multiply), "{label}: multiply");
    assert_eq!(bits_rgb(&got.screen), bits_rgb(&want.screen), "{label}: screen");
    assert_eq!(got.mesh_active, want.mesh_active, "{label}: mesh_active");
    assert_eq!(bits_f32(&got.deformer_opacity), bits_f32(&want.deformer_opacity), "{label}: deformer_opacity");
    assert_eq!(bits_rgb(&got.deformer_multiply), bits_rgb(&want.deformer_multiply), "{label}: deformer_multiply");
    assert_eq!(bits_rgb(&got.deformer_screen), bits_rgb(&want.deformer_screen), "{label}: deformer_screen");
    assert_eq!(bits_f32(&got.part_draw_order), bits_f32(&want.part_draw_order), "{label}: part_draw_order");
    assert_eq!(bits_f32(&got.part_opacity), bits_f32(&want.part_opacity), "{label}: part_opacity");
    assert_eq!(bits_rgb(&got.part_multiply), bits_rgb(&want.part_multiply), "{label}: part_multiply");
    assert_eq!(bits_rgb(&got.part_screen), bits_rgb(&want.part_screen), "{label}: part_screen");
    assert_eq!(got.deformers.len(), want.deformers.len(), "{label}: deformer count");
    for (i, (gd, wd)) in got.deformers.iter().zip(&want.deformers).enumerate() {
        match (gd, wd) {
            (
                crate::eval::Transform::Warp { points: gp, columns: gc, rows: gr, bilinear: gb, scale: gs },
                crate::eval::Transform::Warp { points: wp, columns: wc, rows: wr, bilinear: wb, scale: ws },
            ) => {
                assert_eq!((gc, gr, gb, gs.to_bits()), (wc, wr, wb, ws.to_bits()), "{label}: warp {i} meta");
                assert_eq!(bits_f32(gp), bits_f32(wp), "{label}: warp {i} points");
            }
            (
                crate::eval::Transform::Rotation { origin: go, angle: ga, scale: gs, flip_x: gfx, flip_y: gfy },
                crate::eval::Transform::Rotation { origin: wo, angle: wa, scale: ws, flip_x: wfx, flip_y: wfy },
            ) => {
                assert_eq!(
                    ([go[0].to_bits(), go[1].to_bits()], ga.to_bits(), gs.to_bits(), gfx, gfy),
                    ([wo[0].to_bits(), wo[1].to_bits()], wa.to_bits(), ws.to_bits(), wfx, wfy),
                    "{label}: rotation {i}"
                );
            }
            _ => panic!("{label}: transform kind mismatch at {i}"),
        }
    }
}

#[test]
fn incremental_dirty_eval_matches_fresh_full_eval_across_hierarchy_bones_influences_and_slices() {
    use crate::eval::{hit_area_at, render_commands, render_order};

    let mut p0 = parameter("Rot", -1.0, 1.0, 0.0);
    p0.repeat = true;
    let p1 = parameter("Warp", 0.0, 1.0, 0.25);
    let p2 = parameter("BoneA", -90.0, 90.0, 0.0);
    let p3 = parameter("BoneB", -90.0, 90.0, 0.0);
    let p4 = blend_parameter("Blend", 0.0, 1.0);
    let p5 = parameter("Gate", 0.0, 1.0, 0.5);

    // Deformer 0: Root rotation keyed on P0 with opacity & color channels on P0 and shape on P4.
    let mut d_rot = rotation(
        "RootRot",
        None,
        5.0,
        grid(0, &[-1.0, 0.0, 1.0], vec![pivot(50.0, 40.0, -30.0, 0.9), pivot(50.0, 40.0, 0.0, 1.0), pivot(50.0, 40.0, 30.0, 1.1)]),
        false,
        false,
    );
    d_rot.channels = vec![
        (Channel::Opacity, grid(0, &[-1.0, 1.0], vec![ChannelValue::Scalar(0.6), ChannelValue::Scalar(1.0)])),
        (Channel::MultiplyColor, grid(0, &[-1.0, 1.0], vec![ChannelValue::Color([0.8, 0.9, 1.0]), ChannelValue::Color(WHITE)])),
    ];
    if let DeformerKind::Rotation { shapes, .. } = &mut d_rot.kind {
        shapes.push(Binding {
            parameter: 4,
            keys: vec![0.0, 1.0],
            neutral: 0,
            shapes: vec![None, Some(PivotShape { pivot: pivot(60.0, 45.0, 15.0, 1.2), flip_x: false, flip_y: false, opacity: 0.8, multiply: [0.9, 0.8, 1.0], screen: [0.1, 0.0, 0.0] })],
            limits: vec![],
        });
    }

    // Deformer 1: Child 1x1 warp under RootRot, keyed on P1.
    let d_warp = deformer(
        "ChildWarp",
        Some(0),
        DeformerKind::Warp {
            columns: 1,
            rows: 1,
            bilinear: true,
            lattice: Some(grid(
                1,
                &[0.0, 1.0],
                vec![
                    vec![0.0, 0.0, 100.0, 0.0, 0.0, 100.0, 100.0, 100.0],
                    vec![-10.0, 5.0, 120.0, -5.0, 5.0, 115.0, 110.0, 125.0],
                ],
            )),
            shapes: vec![],
        },
    );

    // Bone 0 (unified transform 2) under ChildWarp, keyed on P2.
    let bone0 = Bone {
        id: "B0".into(),
        name: "B0".into(),
        parent: Some(1),
        part: None,
        visible: true,
        enabled: true,
        flip_x: false,
        flip_y: false,
        rest_x: 0.2,
        rest_y: 0.3,
        rest_angle: 10.0,
        length: 40.0,
        pivot: Some(grid(
            2,
            &[-90.0, 0.0, 90.0],
            vec![pivot(0.2, 0.3, -45.0, 0.9), pivot(0.2, 0.3, 0.0, 1.0), pivot(0.2, 0.3, 45.0, 1.15)],
        )),
        shapes: vec![],
    };
    // Bone 1 (unified transform 3) under Bone 0 (transform 2), keyed on P3 with blend shape on P4.
    let bone1 = Bone {
        id: "B1".into(),
        name: "B1".into(),
        parent: Some(2),
        part: None,
        visible: true,
        enabled: true,
        flip_x: false,
        flip_y: false,
        rest_x: 20.0,
        rest_y: 0.0,
        rest_angle: -5.0,
        length: 30.0,
        pivot: Some(grid(
            3,
            &[-90.0, 0.0, 90.0],
            vec![pivot(20.0, 0.0, -60.0, 1.0), pivot(20.0, 0.0, 0.0, 1.0), pivot(20.0, 0.0, 60.0, 1.0)],
        )),
        shapes: vec![Binding {
            parameter: 4,
            keys: vec![0.0, 1.0],
            neutral: 0,
            shapes: vec![None, Some(PivotShape { pivot: pivot(25.0, 5.0, 12.0, 1.1), flip_x: false, flip_y: false, opacity: 1.0, multiply: WHITE, screen: BLACK })],
            limits: vec![],
        }],
    };

    // Mesh 0: Host mesh under ChildWarp, with offsets on P0, blend shape on P4, draw order on P1.
    let mut m0 = mesh("Host", Some(1), vec![0.1, 0.1, 0.9, 0.1, 0.5, 0.9]);
    m0.offsets = Some(grid(0, &[-0.8, 0.8], vec![vec![0.0; 6], vec![0.05, -0.02, -0.03, 0.04, 0.02, -0.05]]));
    m0.channels = vec![(Channel::DrawOrder, grid(1, &[0.0, 1.0], vec![ChannelValue::Scalar(400.0), ChannelValue::Scalar(600.0)]))];
    m0.shapes = vec![Binding {
        parameter: 4,
        keys: vec![0.0, 1.0],
        neutral: 0,
        shapes: vec![None, Some(MeshShape { deltas: vec![0.02, 0.03, -0.01, 0.02, 0.0, -0.04], draw_order: 550.0, opacity: 0.75, multiply: [0.9, 1.0, 0.8], screen: [0.05, 0.0, 0.0] })],
        limits: vec![],
    }];

    // Mesh 1: DQS bone-skinned mesh driven by Bone 0 & Bone 1 with intensity channel on P5.
    let mut m1 = mesh("DqsMesh", None, vec![10.0, 20.0, 40.0, 20.0, 25.0, 60.0, 55.0, 50.0]);
    m1.geometry.as_mut().unwrap().indices = vec![0, 1, 2, 1, 3, 2];
    m1.influences = vec![
        DeformInfluence {
            source: InfluenceSource::Bone(0),
            blend_mode: InfluenceBlendMode::SkinDqs,
            intensity: 1.0,
            weights: vec![0.8, 0.5, 0.2, 0.0],
            vertex_indices: vec![],
            intensity_channels: vec![grid(5, &[0.0, 1.0], vec![0.25, 1.0])],
            intensity_modulators: vec![],
            source_rest_positions: None,
            local_offsets: None,
            local_shapes: vec![],
        },
        DeformInfluence {
            source: InfluenceSource::Bone(1),
            blend_mode: InfluenceBlendMode::SkinDqs,
            intensity: 1.0,
            weights: vec![0.5, 0.8, 1.0],
            vertex_indices: vec![1, 2, 3],
            intensity_channels: vec![],
            intensity_modulators: vec![],
            source_rest_positions: None,
            local_offsets: None,
            local_shapes: vec![],
        },
    ];

    // Mesh 2: LBS bone-skinned mesh driven by Bone 0 & Bone 1.
    let mut m2 = mesh("LbsMesh", None, vec![5.0, 5.0, 35.0, 5.0, 20.0, 45.0]);
    m2.influences = vec![
        DeformInfluence {
            source: InfluenceSource::Bone(0),
            blend_mode: InfluenceBlendMode::SkinLbs,
            intensity: 0.9,
            weights: vec![0.7, 0.4, 0.1],
            vertex_indices: vec![],
            intensity_channels: vec![],
            intensity_modulators: vec![],
            source_rest_positions: None,
            local_offsets: None,
            local_shapes: vec![],
        },
        DeformInfluence {
            source: InfluenceSource::Bone(1),
            blend_mode: InfluenceBlendMode::SkinLbs,
            intensity: 1.0,
            weights: vec![0.3, 0.6, 0.9],
            vertex_indices: vec![],
            intensity_channels: vec![grid(5, &[0.0, 1.0], vec![0.0, 1.0])],
            intensity_modulators: vec![],
            source_rest_positions: None,
            local_offsets: None,
            local_shapes: vec![],
        },
    ];

    // Mesh 3: WeightedSum INFL pulling from ChildWarp (transform 1) with local_offsets (P2) + local_shapes (P4) and Bone 1.
    let mut m3 = mesh("WeightedMesh", None, vec![0.2, 0.2, 0.8, 0.2, 0.5, 0.8]);
    m3.influences = vec![
        DeformInfluence {
            source: InfluenceSource::DeformerChain(Some(1)),
            blend_mode: InfluenceBlendMode::WeightedSum,
            intensity: 0.8,
            weights: vec![0.5, 0.75, 1.0],
            vertex_indices: vec![],
            intensity_channels: vec![grid(5, &[0.0, 1.0], vec![0.5, 1.0])],
            intensity_modulators: vec![],
            source_rest_positions: Some(vec![0.2, 0.2, 0.8, 0.2, 0.5, 0.8]),
            local_offsets: Some(grid(2, &[-90.0, 90.0], vec![vec![-0.05; 6], vec![0.05; 6]])),
            local_shapes: vec![Binding {
                parameter: 4,
                keys: vec![0.0, 1.0],
                neutral: 0,
                shapes: vec![None, Some(MeshShape { deltas: vec![0.03, -0.02, 0.01, 0.04, -0.03, 0.01], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK })],
                limits: vec![],
            }],
        },
        DeformInfluence {
            source: InfluenceSource::Bone(1),
            blend_mode: InfluenceBlendMode::WeightedSum,
            intensity: 0.4,
            weights: vec![0.25, 0.5],
            vertex_indices: vec![0, 2],
            intensity_channels: vec![],
            intensity_modulators: vec![],
            source_rest_positions: None,
            local_offsets: None,
            local_shapes: vec![],
        },
    ];

    // Mesh 4: SurfaceSlice sharing Host mesh 0, with its own channels (P5) and slice_shapes (P4).
    let mut m4 = mesh("SliceOfHost", None, vec![]);
    m4.geometry = None;
    m4.slice_of = Some(0);
    m4.channels = vec![(Channel::Opacity, grid(5, &[0.0, 1.0], vec![ChannelValue::Scalar(0.2), ChannelValue::Scalar(0.9)]))];
    m4.slice_shapes = vec![Binding {
        parameter: 4,
        keys: vec![0.0, 1.0],
        neutral: 0,
        shapes: vec![None, Some(PartShape { draw_order: 700.0, opacity: 0.5, multiply: [0.7, 0.8, 0.9], screen: [0.1, 0.2, 0.0] })],
        limits: vec![],
    }];

    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    let mut r = rig(vec![p0, p1, p2, p3, p4, p5], vec![d_rot, d_warp], vec![m0, m1, m2, m3, m4]);
    r.bones = vec![bone0, bone1];
    r.transform_order = Rig::compute_transform_order(&r.deformers, &r.bones).unwrap();
    r.parts = vec![Part {
        id: "IsoPart".into(),
        name: "IsoPart".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 500,
        children: vec![Child::Mesh(0), Child::Mesh(4)],
        channels: vec![(Channel::DrawOrder, grid(5, &[0.0, 1.0], vec![ChannelValue::Scalar(200.0), ChannelValue::Scalar(800.0)]))],
        composite: comp.clone(),
        shapes: vec![Binding {
            parameter: 4,
            keys: vec![0.0, 1.0],
            neutral: 0,
            shapes: vec![None, Some(PartShape { draw_order: 650.0, opacity: 0.4, multiply: [0.8, 0.7, 0.6], screen: [0.05, 0.1, 0.15] })],
            limits: vec![],
        }],
    }];
    r.render.children = vec![
        RenderNode::Group(RenderGroup {
            part: Some(0),
            draw_order: 500,
            channels: vec![(Channel::Opacity, grid(5, &[0.0, 1.0], vec![ChannelValue::Scalar(0.3), ChannelValue::Scalar(1.0)]))],
            composite: Some(comp),
            children: vec![RenderNode::Mesh(0), RenderNode::Mesh(4)],
        }),
        RenderNode::Mesh(1),
        RenderNode::Mesh(2),
        RenderNode::Mesh(3),
    ];
    r.hit_areas = vec![("Body".into(), "Body".into(), vec![0, 1, 2])];

    let sequence: Vec<[f32; 6]> = vec![
        [0.0, 0.25, 0.0, 0.0, 0.0, 0.5],     // initial defaults
        [0.0, 0.25, 0.0, 0.0, 0.0, 0.5],     // zero-change fast path
        [0.0, 0.25, 35.0, 0.0, 0.0, 0.5],    // only BoneA changes
        [0.0, 0.25, 35.0, -45.0, 0.0, 0.5],  // only BoneB changes
        [0.0, 0.8, 35.0, -45.0, 0.0, 0.5],   // only ChildWarp changes (cascades to bones & meshes)
        [0.4, 0.8, 35.0, -45.0, 0.0, 0.5],   // only RootRot changes
        [0.95, 0.8, 35.0, -45.0, 0.0, 0.5],  // P0 out of Host offsets [-0.8, 0.8] -> active=false cascades to Slice!
        [1.2, 0.8, 35.0, -45.0, 0.0, 0.5],   // P0 wraps via repeat -> -0.8 -> active=true again!
        [1.2, 0.8, 35.0, -45.0, 0.7, 0.5],   // only Blend changes
        [1.2, 0.8, 35.0, -45.0, 0.7, 0.0],   // only Gate changes (slice/parts/intensity)
        [1.2, 0.8, 35.0, -45.0, 0.7, 1.0],   // Gate changes back up
        [-0.5, 0.1, -60.0, 75.0, 0.3, 0.8],  // all parameters change at once
        [0.0, 0.25, 0.0, 0.0, 0.0, 0.5],     // return to defaults
    ];

    let mut inc = Evaluator::new();
    for (step, params) in sequence.iter().enumerate() {
        let mut fresh = Evaluator::new();
        let want = fresh.evaluate(&r, params);
        let got = inc.evaluate(&r, params);
        let label = format!("step {step} params={params:?}");
        assert_pose_bit_exact(got, want, &label);
        assert_eq!(render_order(&r, got), render_order(&r, want), "{label}: render_order");
        assert_eq!(render_commands(&r, got), render_commands(&r, want), "{label}: render_commands");
        let want_hit = hit_area_at(&r, want, 80.0, 70.0);
        assert_eq!(inc.hit_area_at(&r, 80.0, 70.0), want_hit, "{label}: hit_area_at");
    }
}

#[test]
fn evaluator_handles_rig_swap_invalidate_and_external_pose_channel_mutations() {
    let mut m_a = mesh("A", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m_a.offsets = Some(grid(0, &[0.0, 1.0], vec![vec![0.0; 6], vec![20.0; 6]]));
    let r_a = rig(vec![parameter("P0", 0.0, 1.0, 0.0), parameter("Unused", 0.0, 1.0, 0.0)], vec![], vec![m_a]);

    let mut m_b = mesh("B", None, vec![5.0, 5.0, 15.0, 5.0, 5.0, 15.0]);
    m_b.opacity = 0.75;
    m_b.multiply = [0.5, 0.6, 0.7];
    m_b.screen = [0.1, 0.2, 0.3];
    let r_b = rig(vec![parameter("Q0", 0.0, 1.0, 0.0)], vec![], vec![m_b]);

    let mut ev = Evaluator::new();
    let p1 = ev.evaluate(&r_a, &[0.5, 0.0]).clone();
    assert_pose_bit_exact(&p1, Evaluator::new().evaluate(&r_a, &[0.5, 0.0]), "r_a initial");

    // Simulate external pose mutations (like PosePlayer::apply and ffi::apply_pose_overrides).
    ev.pose.opacity[0] *= 0.25;
    ev.pose.multiply[0] = [0.1, 0.2, 0.3];
    ev.pose.screen[0] = [0.9, 0.8, 0.7];

    // Zero-parameter-change fast path must restore clean pre-override opacity/multiply/screen!
    let p2 = ev.evaluate(&r_a, &[0.5, 0.0]).clone();
    assert_pose_bit_exact(&p2, &p1, "r_a restored on zero-change fast path");

    // Changing only an unrelated parameter must also restore clean scalars on skipped meshes.
    ev.pose.opacity[0] = 0.0;
    let p3 = ev.evaluate(&r_a, &[0.5, 1.0]).clone();
    assert_pose_bit_exact(&p3, Evaluator::new().evaluate(&r_a, &[0.5, 1.0]), "r_a restored on unrelated param change");

    // Swapping rigs on the same Evaluator must rebuild plan and produce exact parity.
    let pb = ev.evaluate(&r_b, &[0.0]).clone();
    assert_pose_bit_exact(&pb, Evaluator::new().evaluate(&r_b, &[0.0]), "r_b after swap");

    // Swapping back + explicit invalidate() must also match fresh evaluation.
    ev.invalidate();
    let pa_back = ev.evaluate(&r_a, &[0.75, 0.0]).clone();
    assert_pose_bit_exact(&pa_back, Evaluator::new().evaluate(&r_a, &[0.75, 0.0]), "r_a after swap back");
}

/// The weight of key [at] on an axis at [value], in double precision: 1 on the key, 0 at its neighbours and past them.
fn key_weight(keys: &[f32], at: usize, value: f32) -> f64 {
    let key = |i: usize| keys[i] as f64;
    let value = (value as f64).clamp(key(0), key(keys.len() - 1));
    if value < key(at) {
        ((value - key(at - 1)) / (key(at) - key(at - 1))).max(0.0)
    } else if value > key(at) {
        ((key(at + 1) - value) / (key(at + 1) - key(at))).max(0.0)
    } else {
        1.0
    }
}

/// What [grid] adds to coordinate [k] at [values], in double precision. A cell that is missing or empty adds nothing.
fn exact_offset(grid: &Grid<Vec<f32>>, values: &[f32], k: usize) -> f64 {
    grid.cells
        .iter()
        .filter_map(|(coordinate, offsets)| {
            let weight: f64 = grid.axes.iter().zip(coordinate).map(|(axis, &at)| key_weight(&axis.keys, at as usize, values[axis.parameter])).product();
            offsets.get(k).map(|offset| weight * *offset as f64)
        })
        .sum()
}

/// A grid over [axes] (parameter, keys) whose cells place [rest] inside the 0..1 of its parent, a different place per cell.
fn grid_into_unit_square(rest: &[f32], axes: &[(usize, &[f32])]) -> Grid<Vec<f32>> {
    let axes: Vec<Axis> = axes.iter().map(|(parameter, keys)| Axis { parameter: *parameter, keys: keys.to_vec() }).collect();
    let count: usize = axes.iter().map(|a| a.keys.len()).product();
    let cells = (0..count).map(|cell| {
        let mut left = cell;
        let coordinate = axes.iter().map(|a| { let at = left % a.keys.len(); left /= a.keys.len(); at as u16 }).collect();
        (coordinate, unit_square_offsets(rest, cell))
    }).collect();
    Grid::new(axes, cells).unwrap()
}

/// Offsets taking [rest] to made-up places in 0..1; [seed] picks the places.
fn unit_square_offsets(rest: &[f32], seed: usize) -> Vec<f32> {
    rest.iter().enumerate().map(|(k, r)| (0.1373 * (seed + 1) as f32 * (k + 3) as f32 + 0.0719 * k as f32).fract() - r).collect()
}

/// Rest positions in the canvas pixels of a 5000 x 6000 canvas.
fn canvas_rest(vertices: usize) -> Vec<f32> {
    (0..vertices).flat_map(|v| [2000.37 + 13.71 * v as f32, 4500.61 - 27.33 * v as f32]).collect()
}

/// A lattice 2600 x 3000 px large, and where it puts a coordinate of its 0..1.
const LARGE_WARP: [f32; 8] = [500.0, 1200.0, 3100.0, 1200.0, 500.0, 4200.0, 3100.0, 4200.0];
fn in_large_warp(k: usize, coordinate: f64) -> f64 {
    if k % 2 == 0 { 500.0 + 2600.0 * coordinate } else { 1200.0 + 3000.0 * coordinate }
}

fn within(got: &[f32], tolerance: f64, label: &str, want: impl Fn(usize) -> f64) {
    for (k, g) in got.iter().enumerate() {
        let error = (*g as f64 - want(k)).abs();
        assert!(error <= tolerance, "{label}: coordinate {k} is {g}, {error} px from {}", want(k));
    }
}

/// Rigs imported from `.cmo3` rest in canvas pixels under a warp, so each key takes away nearly all of the rest. Those
/// pixels must not leave their rounding on the 0..1 coordinate the warp then scales up by its size.
#[test]
fn keys_that_cancel_a_rest_in_canvas_pixels_keep_their_precision() {
    let rest = canvas_rest(9);
    let keys: [(usize, &[f32]); 3] = [(0, &[-1.0, 0.0, 1.0]), (1, &[0.0, 1.0]), (2, &[-30.0, 0.0, 30.0])];
    let poses = [[-0.93, 0.13, 4.7], [-0.4, 0.5, -21.3], [0.31, 0.86, 0.0], [0.77, 0.0, 12.9], [0.0, 1.0, -30.0], [0.0, 0.37, 0.0]];
    // One, two and three axes: up to eight cells at a time.
    for axes in 1..=3 {
        let offsets = grid_into_unit_square(&rest, &keys[..axes]);
        let mut m = mesh("M", Some(0), rest.clone());
        m.offsets = Some(offsets.clone());
        let r = rig(vec![parameter("A", -1.0, 1.0, 0.0), parameter("B", 0.0, 1.0, 0.0), parameter("C", -30.0, 30.0, 0.0)], vec![warp("W", None, LARGE_WARP.to_vec())], vec![m]);
        let mut e = Evaluator::new();
        for pose in poses {
            within(&e.evaluate(&r, &pose).vertices[0], 0.01, &format!("{axes} axes at {pose:?}"), |k| in_large_warp(k, rest[k] as f64 + exact_offset(&offsets, &pose, k)));
        }
    }
}

/// The offsets a shape replaces are as large as its own when the mesh rests in canvas pixels, also at a default between keys.
#[test]
fn blend_shapes_over_a_rest_in_canvas_pixels_keep_their_precision() {
    let rest = canvas_rest(9);
    let default = [0.37f32, 0.0, 0.0];
    let offsets = grid_into_unit_square(&rest, &[(0, &[-1.0, 0.0, 1.0])]);
    let targets = [unit_square_offsets(&rest, 40), unit_square_offsets(&rest, 41)];
    let mut m = mesh("M", Some(0), rest.clone());
    m.offsets = Some(offsets.clone());
    m.shapes = targets.iter().enumerate().map(|(i, target)| Binding {
        parameter: 1 + i, keys: vec![0.0, 1.0], neutral: 0, limits: vec![],
        shapes: vec![None, Some(MeshShape { deltas: target.clone(), draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK })],
    }).collect();
    let r = rig(vec![parameter("A", -1.0, 1.0, default[0]), blend_parameter("S", 0.0, 1.0), blend_parameter("T", 0.0, 1.0)], vec![warp("W", None, LARGE_WARP.to_vec())], vec![m]);
    let mut e = Evaluator::new();
    for pose in [[0.37, 1.0, 0.0], [0.0, 0.63, 0.29], [-0.71, 0.41, 0.9], [0.37, 0.0, 0.0]] {
        within(&e.evaluate(&r, &pose).vertices[0], 0.01, &format!("{pose:?}"), |k| {
            let moved: f64 = targets.iter().zip(&pose[1..]).map(|(target, w)| *w as f64 * (target[k] as f64 - exact_offset(&offsets, &default, k))).sum();
            in_large_warp(k, rest[k] as f64 + exact_offset(&offsets, &pose, k) + moved)
        });
    }
}

/// A glued mesh follows the other one's keys and shapes through an influence of its own.
#[test]
fn glue_to_a_mesh_resting_in_canvas_pixels_keeps_its_precision() {
    let rest = canvas_rest(9);
    let offsets = grid_into_unit_square(&rest, &[(0, &[-1.0, 0.0, 1.0])]);
    let target = unit_square_offsets(&rest, 40);
    let mut m = mesh("M", Some(0), rest.clone());
    m.offsets = Some(offsets.clone());
    m.shapes = vec![Binding {
        parameter: 1, keys: vec![0.0, 1.0], neutral: 0, limits: vec![],
        shapes: vec![None, Some(MeshShape { deltas: target.clone(), draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK })],
    }];
    let follower = mesh("F", None, vec![100.0; rest.len()]);
    let default = [0.37f32, 0.0];
    let mut r = rig(vec![parameter("A", -1.0, 1.0, default[0]), blend_parameter("S", 0.0, 1.0)], vec![warp("W", None, LARGE_WARP.to_vec())], vec![m, follower]);
    r.glues = vec![Glue {
        id: "G".into(), mesh_a: 0, mesh_b: 1, intensity: 1.0, channels: vec![],
        pairs: (0..rest.len() / 2).map(|v| GluePair { a: v, b: v, weight_a: 0.0, weight_b: 1.0 }).collect(),
    }];
    r.lift_legacy_glues().unwrap();
    let mut e = Evaluator::new();
    for pose in [[0.37, 0.0], [-0.71, 0.0], [0.52, 0.8]] {
        within(&e.evaluate(&r, &pose).vertices[1], 0.01, &format!("{pose:?}"), |k| {
            let moved = pose[1] as f64 * (target[k] as f64 - exact_offset(&offsets, &default, k));
            in_large_warp(k, rest[k] as f64 + exact_offset(&offsets, &pose, k) + moved)
        });
    }
}

/// The exporter leaves out keys that move nothing, and writes a mesh no key moves as one key with an empty array. Either
/// way the vertices stay at rest there: they must not take the offsets of the keys that are left, nor go to the origin.
#[test]
fn a_missing_or_empty_key_leaves_the_vertices_at_rest() {
    let rest = canvas_rest(3);
    let moved: Vec<f32> = (0..6).map(|k| 310.25 - 97.5 * k as f32).collect();
    let axis = || vec![Axis { parameter: 0, keys: vec![-1.0, 0.0, 1.0] }];
    let grids = [
        ("missing", Grid::new(axis(), vec![(vec![0], moved.clone()), (vec![2], moved.iter().map(|d| -2.0 * d).collect())]).unwrap()),
        ("empty", Grid::new(axis(), vec![(vec![0], moved.clone()), (vec![1], vec![]), (vec![2], moved.iter().map(|d| -2.0 * d).collect())]).unwrap()),
        ("never moved", Grid::new(axis(), vec![(vec![0], vec![])]).unwrap()),
    ];
    let target: Vec<f32> = moved.iter().rev().map(|d| 0.5 * d).collect();
    for (label, offsets) in grids {
        let mut m = mesh("M", None, rest.clone());
        m.offsets = Some(offsets.clone());
        m.shapes = vec![Binding {
            parameter: 1, keys: vec![0.0, 1.0], neutral: 0, limits: vec![],
            shapes: vec![None, Some(MeshShape { deltas: target.clone(), draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK })],
        }];
        let mut shapeless = mesh("N", None, rest.clone());
        shapeless.offsets = Some(offsets.clone());
        let r = rig(vec![parameter("A", -1.0, 1.0, 0.0), blend_parameter("S", 0.0, 1.0)], vec![], vec![m, shapeless]);
        let mut e = Evaluator::new();
        assert_eq!(e.evaluate(&r, &[0.0, 0.0]).vertices, [rest.clone(), rest.clone()], "{label}: at rest on the key");
        for pose in [[-1.0, 0.0], [-0.99, 0.0], [-0.25, 0.0], [0.6, 0.0], [1.0, 0.0], [0.0, 1.0], [0.6, 0.3], [-1.0, 0.7]] {
            let vertices = &e.evaluate(&r, &pose).vertices;
            let keyed = |k: usize| rest[k] as f64 + exact_offset(&offsets, &pose, k);
            within(&vertices[0], 0.002, &format!("{label} at {pose:?}"), |k| keyed(k) + pose[1] as f64 * target[k] as f64);
            within(&vertices[1], 0.002, &format!("{label} without shapes at {pose:?}"), keyed);
        }
    }
}

/// Outside its keys a mesh has no offsets. None are taken back for a shape when the default pose lies there, and a glued
/// mesh finds the vertices it follows at rest.
#[test]
fn keys_out_of_reach_leave_the_vertices_at_rest() {
    let rest = canvas_rest(3);
    let moved: Vec<f32> = (0..6).map(|k| 310.25 - 97.5 * k as f32).collect();
    let target: Vec<f32> = moved.iter().rev().map(|d| 0.5 * d).collect();
    let offsets = Grid::new(
        vec![Axis { parameter: 0, keys: vec![0.5, 1.0] }],
        vec![(vec![0], moved.clone()), (vec![1], moved.iter().map(|d| -2.0 * d).collect())],
    ).unwrap();
    let mut m = mesh("M", None, rest.clone());
    m.offsets = Some(offsets.clone());
    m.shapes = vec![Binding {
        parameter: 1, keys: vec![0.0, 1.0], neutral: 0, limits: vec![],
        shapes: vec![None, Some(MeshShape { deltas: target.clone(), draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK })],
    }];
    let follower = mesh("F", None, vec![100.0; rest.len()]);
    let mut r = rig(vec![parameter("A", 0.0, 1.0, 0.0), blend_parameter("S", 0.0, 1.0)], vec![], vec![m, follower]);
    r.glues = vec![Glue {
        id: "G".into(), mesh_a: 0, mesh_b: 1, intensity: 1.0, channels: vec![],
        pairs: (0..rest.len() / 2).map(|v| GluePair { a: v, b: v, weight_a: 0.0, weight_b: 1.0 }).collect(),
    }];
    r.lift_legacy_glues().unwrap();
    let mut e = Evaluator::new();
    for pose in [[0.5, 0.0], [0.75, 0.6], [1.0, 1.0], [0.0, 0.0], [0.2, 0.7]] {
        let reached = pose[0] >= 0.5;
        let want = |k: usize| {
            let keyed = if reached { exact_offset(&offsets, &pose, k) } else { 0.0 };
            rest[k] as f64 + keyed + pose[1] as f64 * target[k] as f64
        };
        let vertices = &e.evaluate(&r, &pose).vertices;
        // The mesh itself is hidden where its keys do not reach.
        if reached {
            within(&vertices[0], 0.002, &format!("mesh at {pose:?}"), want);
        }
        within(&vertices[1], 0.002, &format!("glued at {pose:?}"), want);
    }
}

/// An influence without keys or shapes of its own moves the vertices from where they rest: from the place it has for
/// them, or else from that of the mesh.
#[test]
fn an_influence_without_keys_takes_the_vertices_from_rest() {
    let rest = vec![0.25, 0.5, 0.5, 0.25, 0.75, 0.75];
    let own = vec![0.1, 0.2, 0.9, 0.3];
    let cases = [
        ("painted on the mesh", vec![], vec![0.0, 0.4, 1.0], None, vec![0.25, 0.5, 0.5, 0.25, 0.75, 0.75]),
        ("some vertices of the mesh", vec![2u32, 0], vec![0.4, 1.0], None, vec![0.75, 0.75, 0.25, 0.5]),
        ("vertices with places of their own", vec![2, 0], vec![0.4, 1.0], Some(own.clone()), own.clone()),
        ("a place for the first one only", vec![2, 0], vec![0.4, 1.0], Some(own[..2].to_vec()), vec![0.1, 0.2, 0.25, 0.5]),
    ];
    for (label, indices, weights, own, from) in cases {
        let mut m = mesh("M", None, rest.clone());
        m.influences = vec![DeformInfluence {
            source: InfluenceSource::DeformerChain(Some(0)), blend_mode: InfluenceBlendMode::WeightedSum, intensity: 1.0,
            weights: weights.clone(), vertex_indices: indices.clone(), intensity_channels: vec![], intensity_modulators: vec![],
            source_rest_positions: own, local_offsets: None, local_shapes: vec![],
        }];
        let r = rig(vec![], vec![warp("W", None, LARGE_WARP.to_vec())], vec![m]);
        within(&Evaluator::new().evaluate(&r, &[]).vertices[0], 0.002, label, |k| {
            let entry = if indices.is_empty() { Some(k / 2) } else { indices.iter().position(|v| *v as usize == k / 2) };
            let at = rest[k] as f64;
            entry.map_or(at, |i| at + weights[i] as f64 * (in_large_warp(k, from[i * 2 + k % 2] as f64) - at))
        });
    }
}
