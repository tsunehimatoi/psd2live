//! The evaluation rules, each on a small rig with the editor's result for it.

use crate::eval::Evaluator;
use crate::rig::*;

pub(crate) fn parameter(id: &str, min: f32, max: f32, default: f32) -> Parameter {
    Parameter { id: id.into(), name: id.into(), min, max, default, blend: false, repeat: false }
}

fn blend_parameter(id: &str, min: f32, max: f32) -> Parameter {
    Parameter { blend: true, ..parameter(id, min, max, 0.0) }
}

fn single<F>(form: F) -> Grid<F> {
    Grid::new(vec![], vec![(vec![], form)]).unwrap()
}

fn grid<F>(parameter: usize, keys: &[f32], forms: Vec<F>) -> Grid<F> {
    Grid::new(vec![Axis { parameter, keys: keys.to_vec() }], forms.into_iter().enumerate().map(|(i, f)| (vec![i as u16], f)).collect()).unwrap()
}

fn deformer(id: &str, parent: Option<usize>, kind: DeformerKind) -> Deformer {
    Deformer { id: id.into(), parent, part: None, visible: true, enabled: true, opacity: 1.0, multiply: WHITE, screen: BLACK, channels: vec![], kind }
}

fn rotation(id: &str, parent: Option<usize>, base_angle: f32, pivot: Grid<Pivot>, flip_x: bool, flip_y: bool) -> Deformer {
    deformer(id, parent, DeformerKind::Rotation { base_angle, pivot: Some(pivot), flip_x, flip_y, shapes: vec![] })
}

fn warp(id: &str, parent: Option<usize>, points: Vec<f32>) -> Deformer {
    deformer(id, parent, DeformerKind::Warp { columns: 1, rows: 1, bilinear: true, lattice: Some(single(points)), shapes: vec![] })
}

fn pivot(x: f32, y: f32, angle: f32, scale: f32) -> Pivot {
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
