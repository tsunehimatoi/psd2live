//! Unit tests for dual quaternion skinning, influences, and collapsed warp rotation inheritance.

use super::deform::{apply_influences, rotation_frame, InfluenceScratch};
use super::plan::{BoneSkinTransform, InverseBind};
use super::*;

mod skin_dqs_tests {
    use super::*;

    const POSITIONS: [f32; 6] = [50.0, -10.0, 100.0, 0.0, 30.0, 20.0];

    fn rotation(angle: f32, scale: f32) -> Transform {
        Transform::Rotation { origin: [50.0, 0.0], angle, scale, flip_x: false, flip_y: false }
    }

    fn skin_dqs(weights: &[f32], posed: &Transform) -> Vec<f32> {
        let bind = rotation(0.0, 1.0);
        let inv_bind = InverseBind::from_bind_transform(&bind);
        let skins: Vec<Option<BoneSkinTransform>> = weights.iter().map(|_| Some(BoneSkinTransform::from_inv_bind(&inv_bind, posed))).collect();
        let influences: Vec<DeformInfluence> = weights
            .iter()
            .enumerate()
            .map(|(i, &w)| DeformInfluence {
                source: InfluenceSource::Bone(i),
                blend_mode: InfluenceBlendMode::SkinDqs,
                intensity: 1.0,
                weights: vec![w; POSITIONS.len() / 2],
                vertex_indices: Vec::new(),
                intensity_channels: Vec::new(),
                intensity_modulators: Vec::new(),
                source_rest_positions: None,
                local_offsets: None,
                local_shapes: Vec::new(),
            })
            .collect();
        let base = POSITIONS.to_vec();
        let mut world = POSITIONS.to_vec();
        let mut cells = Vec::new();
        let mut infl_scratch = InfluenceScratch::default();
        apply_influences(&base, &mut world, &influences, &[], &[], &skins, &[], &[], &mut cells, &mut infl_scratch);
        world
    }

    #[test]
    fn overweight_dqs_keeps_rest_pose() {
        for weights in [[0.8f32, 0.8], [1.0, 0.6]] {
            let out = skin_dqs(&weights, &rotation(0.0, 1.0));
            for (a, e) in out.iter().zip(POSITIONS.iter()) {
                assert!((a - e).abs() < 1e-5, "{weights:?}: got {out:?}, expected {POSITIONS:?}");
            }
        }
    }

    #[test]
    fn overweight_dqs_matches_unit_weight_when_posed() {
        for posed in [rotation(90.0, 1.0), rotation(30.0, 2.0), rotation(-45.0, 0.5)] {
            let expected = skin_dqs(&[1.0], &posed);
            for weights in [[0.8f32, 0.8], [1.0, 0.6]] {
                let out = skin_dqs(&weights, &posed);
                for (a, e) in out.iter().zip(expected.iter()) {
                    assert!((a - e).abs() < 1e-4, "{weights:?} {posed:?}: got {out:?}, expected {expected:?}");
                }
            }
        }
        // 90 degrees around (50, 0): (100, 0) -> (50, 50) in canvas space (Y down).
        let bent = skin_dqs(&[0.8, 0.8], &rotation(90.0, 1.0));
        assert!((bent[2] - 50.0).abs() < 1e-3 && (bent[3] - 50.0).abs() < 1e-3, "{bent:?}");
    }

    fn minimal_rig(parameters: Vec<Parameter>, deformers: Vec<Deformer>, bones: Vec<Bone>, meshes: Vec<Mesh>) -> Rig {
        let transform_order = Rig::compute_transform_order(&deformers, &bones).unwrap();
        let children = (0..meshes.len()).map(RenderNode::Mesh).collect();
        Rig {
            canvas: Canvas { width: 200.0, height: 200.0, origin_x: 0.0, origin_y: 0.0, pixels_per_unit: None },
            parameters,
            deformers,
            bones,
            parts: vec![],
            meshes,
            surface_slices: vec![],
            glues: vec![],
            render: RenderGroup { part: None, draw_order: 500, channels: vec![], composite: None, children },
            textures: vec![],
            physics_fps: 0.0,
            physics_gravity: [0.0, -1.0],
            physics_wind: [0.0, 0.0],
            physics: vec![],
            clips: vec![],
            roles: vec![],
            gui: None,
            meta: vec![],
            extensions: Extensions::default(),
            expressions: vec![],
            hit_areas: vec![],
            user_data: vec![],
            poses: vec![],
            pose_fade_in: 0.0,
            transform_order,
        }
    }

    #[test]
    fn disabled_bones_are_skipped_in_dqs_lbs_and_weighted_sum() {
        let p = Parameter { id: "Angle".into(), name: "Angle".into(), min: -90.0, max: 90.0, default: 0.0, blend: false, repeat: false };
        let pivot_grid = Grid::new(
            vec![Axis { parameter: 0, keys: vec![0.0, 90.0] }],
            vec![
                (vec![0], Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                (vec![1], Pivot { x: 0.0, y: 0.0, angle: 90.0, scale: 1.0 }),
            ],
        )
        .unwrap();
        let enabled_bone = Bone {
            id: "B_on".into(), name: "B_on".into(), parent: None, part: None, visible: true, enabled: true,
            flip_x: false, flip_y: false, rest_x: 0.0, rest_y: 0.0, rest_angle: 0.0, length: 50.0,
            pivot: Some(pivot_grid.clone()), shapes: vec![],
        };
        let disabled_bone = Bone {
            id: "B_off".into(), name: "B_off".into(), parent: None, part: None, visible: true, enabled: false,
            flip_x: false, flip_y: false, rest_x: 0.0, rest_y: 0.0, rest_angle: 0.0, length: 50.0,
            pivot: Some(pivot_grid), shapes: vec![],
        };

        for mode in [InfluenceBlendMode::SkinDqs, InfluenceBlendMode::SkinLbs, InfluenceBlendMode::WeightedSum] {
            let mesh_only_disabled = Mesh {
                id: "m".into(), name: "m".into(), parent: None, blend: 0, alpha_blend: 0,
                masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
                geometry: Some(Geometry { positions: vec![100.0, 0.0], uvs: vec![0.0, 0.0], indices: vec![] }),
                offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
                shapes: vec![],
                influences: vec![DeformInfluence {
                    source: InfluenceSource::Bone(1),
                    blend_mode: mode,
                    intensity: 1.0,
                    weights: vec![1.0],
                    vertex_indices: vec![],
                    intensity_channels: vec![],
                    intensity_modulators: vec![],
                    source_rest_positions: None,
                    local_offsets: None,
                    local_shapes: vec![],
                }],
                slice_of: None, slice_shapes: vec![],
            };
            let rig = minimal_rig(vec![p.clone()], vec![], vec![enabled_bone.clone(), disabled_bone.clone()], vec![mesh_only_disabled]);
            let mut ev = Evaluator::new();
            let pose = ev.evaluate(&rig, &[90.0]);
            assert!(
                (pose.vertices[0][0] - 100.0).abs() < 1e-4 && pose.vertices[0][1].abs() < 1e-4,
                "disabled bone should leave vertex unchanged for {mode:?}, got {:?}",
                pose.vertices[0]
            );
        }

        // Mixed enabled (w=0.8) + disabled (w=0.8) in DQS: skipping the disabled bone gives w_sum=0.8
        // (0.8 * rot90 + 0.2 * identity), NOT normalized 0.5/0.5 as if the disabled bone contributed identity.
        let mk_mixed = |include_disabled: bool| {
            let mut infs = vec![DeformInfluence {
                source: InfluenceSource::Bone(0),
                blend_mode: InfluenceBlendMode::SkinDqs,
                intensity: 1.0,
                weights: vec![0.8],
                vertex_indices: vec![],
                intensity_channels: vec![],
                intensity_modulators: vec![],
                source_rest_positions: None,
                local_offsets: None,
                local_shapes: vec![],
            }];
            if include_disabled {
                infs.push(DeformInfluence {
                    source: InfluenceSource::Bone(1),
                    blend_mode: InfluenceBlendMode::SkinDqs,
                    intensity: 1.0,
                    weights: vec![0.8],
                    vertex_indices: vec![],
                    intensity_channels: vec![],
                    intensity_modulators: vec![],
                    source_rest_positions: None,
                    local_offsets: None,
                    local_shapes: vec![],
                });
            }
            let mesh = Mesh {
                id: "m".into(), name: "m".into(), parent: None, blend: 0, alpha_blend: 0,
                masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
                geometry: Some(Geometry { positions: vec![100.0, 0.0], uvs: vec![0.0, 0.0], indices: vec![] }),
                offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
                shapes: vec![], influences: infs, slice_of: None, slice_shapes: vec![],
            };
            minimal_rig(vec![p.clone()], vec![], vec![enabled_bone.clone(), disabled_bone.clone()], vec![mesh])
        };
        let mut ev_with = Evaluator::new();
        let mut ev_without = Evaluator::new();
        let v_with = ev_with.evaluate(&mk_mixed(true), &[90.0]).vertices[0].clone();
        let v_without = ev_without.evaluate(&mk_mixed(false), &[90.0]).vertices[0].clone();
        assert!((v_with[0] - v_without[0]).abs() < 1e-4 && (v_with[1] - v_without[1]).abs() < 1e-4, "with={v_with:?} without={v_without:?}");
    }

    #[test]
    fn out_of_range_deformer_chain_influence_is_skipped() {
        let p = Parameter { id: "Gate".into(), name: "Gate".into(), min: 0.0, max: 1.0, default: 0.0, blend: false, repeat: false };
        // Rotation deformer whose authored key range is [0.5, 1.0] (out of range at Gate = 0.0).
        let gated_rot = Deformer {
            id: "R".into(), parent: None, part: None, visible: true, enabled: true,
            opacity: 1.0, multiply: WHITE, screen: BLACK, channels: vec![],
            kind: DeformerKind::Rotation {
                base_angle: 0.0,
                pivot: Some(
                    Grid::new(
                        vec![Axis { parameter: 0, keys: vec![0.5, 1.0] }],
                        vec![
                            (vec![0], Pivot { x: 40.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                            (vec![1], Pivot { x: 80.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                        ],
                    )
                    .unwrap(),
                ),
                flip_x: false,
                flip_y: false,
                shapes: vec![],
            },
        };
        let mesh = Mesh {
            id: "M".into(), name: "M".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![10.0, 5.0], uvs: vec![0.0, 0.0], indices: vec![] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![],
            influences: vec![DeformInfluence {
                source: InfluenceSource::DeformerChain(Some(0)),
                blend_mode: InfluenceBlendMode::WeightedSum,
                intensity: 1.0,
                weights: vec![1.0],
                vertex_indices: vec![],
                intensity_channels: vec![],
                intensity_modulators: vec![],
                source_rest_positions: Some(vec![10.0, 5.0]),
                local_offsets: None,
                local_shapes: vec![],
            }],
            slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p], vec![gated_rot], vec![], vec![mesh]);
        let mut ev = Evaluator::new();

        // Out of range (Gate = 0.0): DeformerChain influence must be skipped -> vertex stays at (10, 5).
        let out_of_range = ev.evaluate(&rig, &[0.0]).vertices[0].clone();
        assert!((out_of_range[0] - 10.0).abs() < 1e-4 && (out_of_range[1] - 5.0).abs() < 1e-4, "out_of_range={out_of_range:?}");

        // Move in range (Gate = 0.5): DeformerChain applies (+40, 0) -> vertex becomes (50, 5).
        let in_range = ev.evaluate(&rig, &[0.5]).vertices[0].clone();
        assert!((in_range[0] - 50.0).abs() < 1e-4 && (in_range[1] - 5.0).abs() < 1e-4, "in_range={in_range:?}");

        // Move back out of range incrementally (Gate = 0.0): influence skipped again -> (10, 5).
        let back_out = ev.evaluate(&rig, &[0.0]).vertices[0].clone();
        assert!((back_out[0] - 10.0).abs() < 1e-4 && (back_out[1] - 5.0).abs() < 1e-4, "back_out={back_out:?}");
    }

    #[test]
    fn span_left_to_right_snaps_tight_and_duplicate_keys() {
        // Sub-KEY_SNAP adjacent pair: value 0.0 sits within KEY_SNAP of index 1 (-1e-6), so leftmost key 1 wins.
        let tight = [-60.0, -1e-6, 0.0, 60.0];
        let s1 = span(&tight, 0.0);
        assert_eq!((s1.lo, s1.hi, s1.t), (1, 1, 0.0));

        // Duplicate endpoint key: value 60.0 must snap to leftmost 60.0 (index 2), not index 3.
        let dup_end = [-60.0, 0.0, 60.0, 60.0];
        let s2 = span(&dup_end, 60.0);
        assert_eq!((s2.lo, s2.hi, s2.t), (2, 2, 0.0));
        // Out of range above still clamps to the last key.
        let s2_over = span(&dup_end, 61.0);
        assert_eq!((s2_over.lo, s2_over.hi, s2_over.t), (3, 3, 0.0));

        // Long (>8) key array exercises the binary-search path with identical left-to-right tie-breaking.
        let long = [-10.0, -5.0, -2.0, -1.0, -1e-6, 0.0, 1.0, 2.0, 5.0, 10.0, 10.0];
        let s3 = span(&long, 0.0);
        assert_eq!((s3.lo, s3.hi, s3.t), (4, 4, 0.0));
        let s4 = span(&long, 10.0);
        assert_eq!((s4.lo, s4.hi, s4.t), (9, 9, 0.0));
    }

    #[test]
    fn out_of_range_part_keyforms_hide_subtree_and_restore_incrementally() {
        let p_gate = Parameter { id: "Gate".into(), name: "Gate".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: false };
        let tri = Geometry {
            positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0],
            uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0],
            indices: vec![0, 1, 2],
        };
        let mesh_a = Mesh {
            id: "DirectMesh".into(), name: "DirectMesh".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(tri.clone()), offsets: None, channels: vec![],
            draw_order: 400.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let mesh_b = Mesh { id: "NestedMesh".into(), name: "NestedMesh".into(), ..mesh_a.clone() };
        let part_channels = vec![(
            Channel::DrawOrder,
            Grid::new(vec![Axis { parameter: 0, keys: vec![1.0] }], vec![(vec![0], ChannelValue::Scalar(500.0))]).unwrap(),
        )];
        let comp = Composite {
            blend: 0, alpha_blend: 0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
        };
        let parent_part = Part {
            id: "GatedPart".into(), name: "GatedPart".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500, channels: part_channels, shapes: vec![],
            composite: comp.clone(),
            children: vec![Child::Mesh(0), Child::Part(1)],
        };
        let child_part = Part {
            id: "ChildPart".into(), name: "ChildPart".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500, channels: vec![], shapes: vec![],
            composite: comp,
            children: vec![Child::Mesh(1)],
        };
        let mut rig = minimal_rig(vec![p_gate], vec![], vec![], vec![mesh_a, mesh_b]);
        rig.parts = vec![parent_part, child_part];

        let mut ev = Evaluator::new();
        // Gate = 0.0 -> GatedPart's [1.0] keyform is out of range: both direct and nested meshes hidden.
        let pose0 = ev.evaluate(&rig, &[0.0]);
        assert_eq!(pose0.opacity[0], 0.0);
        assert_eq!(pose0.opacity[1], 0.0);
        assert!(render_order(&rig, pose0).is_empty());

        // Incrementally move Gate = 1.0 -> both meshes become active and enter render_order.
        let pose1 = ev.evaluate(&rig, &[1.0]);
        assert_eq!(pose1.opacity[0], 1.0);
        assert_eq!(pose1.opacity[1], 1.0);
        assert_eq!(render_order(&rig, pose1), vec![0, 1]);

        // Incrementally return to Gate = 0.0 -> hidden again.
        let pose2 = ev.evaluate(&rig, &[0.0]);
        assert_eq!(pose2.opacity[0], 0.0);
        assert_eq!(pose2.opacity[1], 0.0);
        assert!(render_order(&rig, pose2).is_empty());
    }

    #[test]
    fn over_unity_mesh_opacity_multiplies_parent_opacity_before_final_clamp() {
        let p = Parameter { id: "Fade".into(), name: "Fade".into(), min: 0.0, max: 1.0, default: 0.5, repeat: false, blend: false };
        let parent = Deformer {
            id: "D0".into(), parent: None, part: None, visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![(
                Channel::Opacity,
                Grid::new(vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }], vec![
                    (vec![0], ChannelValue::Scalar(0.0)),
                    (vec![1], ChannelValue::Scalar(1.0)),
                ]).unwrap(),
            )],
            opacity: 1.0, multiply: WHITE, screen: BLACK,
        };
        let mesh = Mesh {
            id: "M0".into(), name: "M0".into(), parent: Some(0), blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.5, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p], vec![parent], vec![], vec![mesh]);
        let mut ev = Evaluator::new();
        // At Fade=0.5, raw 1.5 * 0.5 = 0.75 (not 1.0.clamp * 0.5 = 0.5).
        assert!((ev.evaluate(&rig, &[0.5]).opacity[0] - 0.75).abs() < 1e-6);
        // At Fade=1.0, raw 1.5 * 1.0 clamps to 1.0 at final output.
        assert!((ev.evaluate(&rig, &[1.0]).opacity[0] - 1.0).abs() < 1e-6);

        // Over-unity plain deformer opacity multiplies child deformers/meshes before final clamp (1.5 * 0.5 = 0.75).
        let d_over = Deformer {
            id: "Over".into(), parent: None, part: None, visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![], opacity: 1.5, multiply: WHITE, screen: BLACK,
        };
        let d_half = Deformer {
            id: "Half".into(), parent: Some(0), part: None, visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![], opacity: 0.5, multiply: WHITE, screen: BLACK,
        };
        let m_under = Mesh {
            id: "Under".into(), name: "Under".into(), parent: Some(1), blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let rig2 = minimal_rig(vec![], vec![d_over, d_half], vec![], vec![m_under]);
        let mut ev2 = Evaluator::new();
        assert!((ev2.evaluate(&rig2, &[]).opacity[0] - 0.75).abs() < 1e-6);
    }

    #[test]
    fn deformer_owning_part_out_of_range_cascades_to_cross_part_child_mesh() {
        let p_layer = Parameter { id: "Layer".into(), name: "Layer".into(), min: -2.0, max: 1.0, default: 0.0, repeat: false, blend: false };
        let comp = Composite {
            blend: 0, alpha_blend: 0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
        };
        // Part 0 has keyform span [-1.0, 1.0]; Part 1 has full span [-2.0, 1.0].
        let part_gated = Part {
            id: "GatedOwner".into(), name: "GatedOwner".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500,
            channels: vec![(
                Channel::DrawOrder,
                Grid::new(vec![Axis { parameter: 0, keys: vec![-1.0, 1.0] }], vec![
                    (vec![0], ChannelValue::Scalar(400.0)),
                    (vec![1], ChannelValue::Scalar(500.0)),
                ]).unwrap(),
            )],
            shapes: vec![], composite: comp.clone(), children: vec![],
        };
        let part_other = Part {
            id: "MeshPart".into(), name: "MeshPart".into(), visible: true, sketch: false,
            group_mode: 0, draw_order: 500, channels: vec![], shapes: vec![], composite: comp,
            children: vec![Child::Mesh(0)],
        };
        // Deformer belongs to GatedOwner (part = Some(0)), while Mesh belongs to MeshPart (part 1)
        // and is parented to that deformer.
        let def = Deformer {
            id: "ArmDef".into(), parent: None, part: Some(0), visible: true, enabled: true,
            kind: DeformerKind::Rotation { base_angle: 0.0, pivot: None, flip_x: false, flip_y: false, shapes: vec![] },
            channels: vec![], opacity: 1.0, multiply: WHITE, screen: BLACK,
        };
        let mesh = Mesh {
            id: "CrossPartMesh".into(), name: "CrossPartMesh".into(), parent: Some(0), blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![], influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let mut rig = minimal_rig(vec![p_layer], vec![def], vec![], vec![mesh]);
        rig.parts = vec![part_gated, part_other];

        let mut ev = Evaluator::new();
        // Layer = 0.0 (in [-1, 1]): active and rendered.
        let pose_in = ev.evaluate(&rig, &[0.0]);
        assert_eq!(pose_in.opacity[0], 1.0);
        assert_eq!(render_order(&rig, pose_in), vec![0]);

        // Incrementally move Layer = -1.5 (out of GatedOwner's [-1, 1]): deformer deactivates -> mesh hides.
        let pose_out = ev.evaluate(&rig, &[-1.5]);
        assert_eq!(pose_out.opacity[0], 0.0);
        assert!(render_order(&rig, pose_out).is_empty());

        // Incrementally return to Layer = 0.5: mesh becomes visible again.
        let pose_back = ev.evaluate(&rig, &[0.5]);
        assert_eq!(pose_back.opacity[0], 1.0);
        assert_eq!(render_order(&rig, pose_back), vec![0]);
    }

    #[test]
    fn blend_shape_draw_order_floors_base_and_delta_separately() {
        let p_base = Parameter { id: "Base".into(), name: "Base".into(), min: -1.0, max: 0.0, default: 0.0, repeat: false, blend: false };
        let p_bs = Parameter { id: "Morph".into(), name: "Morph".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: true };
        let mesh = Mesh {
            id: "OrderMesh".into(), name: "OrderMesh".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None,
            channels: vec![(
                Channel::DrawOrder,
                Grid::new(vec![Axis { parameter: 0, keys: vec![-0.5, 0.0] }], vec![
                    (vec![0], ChannelValue::Scalar(470.0)),
                    (vec![1], ChannelValue::Scalar(500.0)),
                ]).unwrap(),
            )],
            draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![Binding {
                parameter: 1,
                keys: vec![0.0, 1.0],
                neutral: 0,
                shapes: vec![
                    None,
                    Some(MeshShape { deltas: vec![0.0; 6], draw_order: 460.0, opacity: 1.0, multiply: WHITE, screen: BLACK }),
                ],
                limits: vec![],
            }],
            influences: vec![], slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p_base, p_bs], vec![], vec![], vec![mesh]);
        let mut ev = Evaluator::new();
        // Base=-0.105 -> 493.7 (floor=493), Morph=0.505 -> delta=-20.2 (floor=-21) => 493 - 21 = 472 (not floor(473.5)=473).
        assert_eq!(ev.evaluate(&rig, &[-0.105, 0.505]).draw_order[0], 472.0);
        // Morph=0.0 -> base 493.7 alone floors to 493.
        assert_eq!(ev.evaluate(&rig, &[-0.105, 0.0]).draw_order[0], 493.0);
        // Exact integer sum: Base=-0.1 -> 494.0, Morph=0.5 -> delta=-20.0 => 474.
        assert_eq!(ev.evaluate(&rig, &[-0.1, 0.5]).draw_order[0], 474.0);
    }

    #[test]
    fn intensity_modulator_blends_and_clamps_incrementally() {
        let p_morph = Parameter { id: "Morph".into(), name: "Morph".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: true };
        let p_boost = Parameter { id: "Boost".into(), name: "Boost".into(), min: 0.0, max: 1.0, default: 0.0, repeat: false, blend: true };
        let modulator = IntensityModulator {
            base: 0.5,
            track: None,
            shapes: vec![
                Binding { parameter: 0, keys: vec![0.0, 1.0], neutral: 0, shapes: vec![None, Some(-0.5)], limits: vec![] },
                Binding { parameter: 1, keys: vec![0.0, 1.0], neutral: 0, shapes: vec![None, Some(1.5)], limits: vec![] },
            ],
        };
        let mesh = Mesh {
            id: "ModMesh".into(), name: "ModMesh".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![],
            influences: vec![DeformInfluence {
                source: InfluenceSource::DeformerChain(None),
                blend_mode: InfluenceBlendMode::WeightedSum,
                intensity: 1.0,
                weights: vec![0.5, 0.5, 0.5],
                vertex_indices: vec![0, 1, 2],
                intensity_channels: vec![],
                intensity_modulators: vec![modulator],
                source_rest_positions: Some(vec![100.0, 0.0, 110.0, 0.0, 100.0, 10.0]),
                local_offsets: None,
                local_shapes: vec![],
            }],
            slice_of: None, slice_shapes: vec![],
        };
        let rig = minimal_rig(vec![p_morph, p_boost], vec![], vec![], vec![mesh]);
        let mut ev = Evaluator::new();
        // Neutral (0, 0): base=0.5 -> v0.x = 0 + 0.5 * 0.5 * 100 = 25.0.
        assert!((ev.evaluate(&rig, &[0.0, 0.0]).vertices[0][0] - 25.0).abs() < 1e-4);
        // Morph=0.5 -> raw=0.0 -> v0.x = 0.0 (incremental dirty tracking on Morph).
        assert!((ev.evaluate(&rig, &[0.5, 0.0]).vertices[0][0] - 0.0).abs() < 1e-4);
        // Morph=1.0 -> raw=-0.5 clamped to 0.0 -> v0.x = 0.0.
        assert!((ev.evaluate(&rig, &[1.0, 0.0]).vertices[0][0] - 0.0).abs() < 1e-4);
        // Boost=0.5 -> raw=1.0 -> v0.x = 50.0.
        assert!((ev.evaluate(&rig, &[0.0, 0.5]).vertices[0][0] - 50.0).abs() < 1e-4);
        // Boost=1.0 -> raw=1.5 clamped to 1.0 -> v0.x = 50.0.
        assert!((ev.evaluate(&rig, &[0.0, 1.0]).vertices[0][0] - 50.0).abs() < 1e-4);
    }

    #[test]
    fn intensity_modulator_out_of_range_track_falls_back_to_mod_base_and_bone_part_gates_active() {
        let p_track = Parameter { id: "PTrack".into(), name: "Track".into(), min: -1.0, max: 2.0, default: 0.0, blend: false, repeat: false };
        let p_part = Parameter { id: "PPart".into(), name: "Part".into(), min: 0.0, max: 2.0, default: 0.0, blend: false, repeat: false };
        let track_grid = Grid::new(
            vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
            vec![(vec![0], 0.9), (vec![1], 0.9)],
        ).unwrap();
        let modulator = crate::rig::IntensityModulator {
            base: 0.2,
            track: Some(track_grid),
            shapes: vec![],
        };
        let bone = Bone {
            id: "Bone0".into(), name: "Bone0".into(), parent: None, part: Some(0),
            rest_x: 0.0, rest_y: 0.0, rest_angle: 0.0, length: 20.0,
            pivot: Some(Grid::new(
                vec![Axis { parameter: 0, keys: vec![-1.0, 0.0, 2.0] }],
                vec![
                    (vec![0], Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                    (vec![1], Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                    (vec![2], Pivot { x: 0.0, y: 0.0, angle: 90.0, scale: 1.0 }),
                ],
            ).unwrap()),
            shapes: vec![], flip_x: false, flip_y: false, visible: true, enabled: true,
        };
        let mesh = Mesh {
            id: "M0".into(), name: "M0".into(), parent: None, blend: 0, alpha_blend: 0,
            masked_by: vec![], invert_mask: false, culling: false, visible: true, page: -1,
            geometry: Some(Geometry { positions: vec![10.0, 0.0, 20.0, 0.0, 10.0, 10.0], uvs: vec![0.0; 6], indices: vec![0, 1, 2] }),
            offsets: None, channels: vec![], draw_order: 500.0, opacity: 1.0, multiply: WHITE, screen: BLACK,
            shapes: vec![],
            influences: vec![
                DeformInfluence {
                    source: InfluenceSource::Bone(0),
                    blend_mode: InfluenceBlendMode::SkinLbs,
                    intensity: 1.0,
                    weights: vec![1.0, 1.0, 1.0],
                    vertex_indices: vec![],
                    intensity_channels: vec![],
                    intensity_modulators: vec![],
                    source_rest_positions: None,
                    local_offsets: None,
                    local_shapes: vec![],
                },
                DeformInfluence {
                    source: InfluenceSource::DeformerChain(None),
                    blend_mode: InfluenceBlendMode::WeightedSum,
                    intensity: 1.0,
                    weights: vec![1.0],
                    vertex_indices: vec![0],
                    intensity_channels: vec![],
                    intensity_modulators: vec![modulator],
                    source_rest_positions: Some(vec![110.0, 0.0]),
                    local_offsets: None,
                    local_shapes: vec![],
                },
            ],
            slice_of: None, slice_shapes: vec![],
        };
        let part = Part {
            id: "Part0".into(), name: "Part0".into(),
            children: vec![],
            visible: true,
            sketch: false,
            channels: vec![(
                Channel::Opacity,
                Grid::new(
                    vec![Axis { parameter: 1, keys: vec![0.0, 1.0] }],
                    vec![(vec![0], ChannelValue::Scalar(1.0)), (vec![1], ChannelValue::Scalar(1.0))],
                ).unwrap(),
            )],
            draw_order: 500,
            group_mode: 0,
            composite: Composite {
                blend: 0, alpha_blend: 0, opacity: 1.0, multiply: WHITE, screen: BLACK,
                masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
            },
            shapes: vec![],
        };
        let mut rig = minimal_rig(vec![p_track, p_part], vec![], vec![bone], vec![mesh]);
        rig.parts = vec![part];
        let mut ev = Evaluator::new();
        // Track out of range (-0.5) -> fallback must be mod.base=0.2 (not 1.0): x = 10 + 0.2*(110-10) = 30.0.
        let pose_oor = ev.evaluate(&rig, &[-0.5, 0.0]);
        assert!((pose_oor.vertices[0][0] - 30.0).abs() < 1e-4, "expected 30.0, got {}", pose_oor.vertices[0][0]);
        // Part0 out of range (PPart=2.0) -> Bone0 deactivates even when PTrack=2.0 (90 deg), so bone does not rotate vertex 0!
        let pose_part_oor = ev.evaluate(&rig, &[2.0, 2.0]);
        assert!((pose_part_oor.vertices[0][0] - 30.0).abs() < 1e-4, "expected bone inactive at PPart=2.0, got {}", pose_part_oor.vertices[0][0]);
    }
}

mod collapsed_warp_rotation_tests {
    use super::*;

    #[test]
    fn collapsed_parent_warp_inherits_zero_angle_not_ninety() {
        let collapsed = Transform::Warp {
            columns: 1,
            rows: 1,
            bilinear: true,
            points: vec![120.0, 80.0, 120.0, 80.0, 120.0, 80.0, 120.0, 80.0],
            scale: 1.0,
        };
        let pivot = Pivot { x: 0.5, y: 0.5, angle: 30.0, scale: 1.0 };
        match rotation_frame(Some(&collapsed), pivot, 15.0, false, false) {
            Transform::Rotation { origin, angle, scale, .. } => {
                assert!((origin[0] - 120.0).abs() < 1e-4 && (origin[1] - 80.0).abs() < 1e-4, "origin={origin:?}");
                assert!((angle - 45.0).abs() < 1e-4, "expected 45 deg (0 inherited), got {angle}");
                assert!((scale - 1.0).abs() < 1e-4, "scale={scale}");
            }
            other => panic!("expected Rotation transform, got {other:?}"),
        }
    }

    #[test]
    fn rotated_non_degenerate_parent_warp_still_inherits_angle() {
        // 1x1 warp rotated +90 deg in canvas space: +u -> (0, +100), +v -> (-100, 0).
        let rotated = Transform::Warp {
            columns: 1,
            rows: 1,
            bilinear: true,
            points: vec![100.0, 0.0, 100.0, 100.0, 0.0, 0.0, 0.0, 100.0],
            scale: 1.0,
        };
        let pivot = Pivot { x: 0.5, y: 0.5, angle: 0.0, scale: 1.0 };
        match rotation_frame(Some(&rotated), pivot, 0.0, false, false) {
            Transform::Rotation { angle, .. } => {
                assert!((angle - 90.0).abs() < 1e-3, "expected 90 deg inherited angle, got {angle}");
            }
            other => panic!("expected Rotation transform, got {other:?}"),
        }
    }
}
