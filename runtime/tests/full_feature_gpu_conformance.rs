//! End-to-end Rust runtime full-feature-matrix GPU-vs-CPU conformance test.
//!
//! Exercises every rendering and evaluation primitive supported by `.p2lrt` / `p2l_runtime` in one
//! spatially partitioned, error-amplifying showcase rig across multiple poses, viewports (`fit`,
//! `zoom_tl`, `zoom_mid`, `mask_corner`), and AA scales (`scale = 1`, `scale = 2`):
//! - All 18 `ColorBlend` x 5 `AlphaBlend` modes (90 combinations) over semi-transparent backdrops.
//! - Premultiplied additive / glow / screen blends directly over `alpha = 0` transparent canvas.
//! - Multi-mask reuse across disjoint masks, overlapping masks, back-facing culled masks, normal
//!   and inverted clipping, and clipped viewports.
//! - Complete `SurfaceSlice` x `Isolated` group matrix: standalone culled slice with `slice_shapes`,
//!   slice-only isolated group, slice + distant plain mesh isolated group, and nested 2-level
//!   isolated groups with mesh masks, part masks (`masked_by_parts`), mask inversion, and animated
//!   opacity / multiply / screen color channels.
//! - Error-amplifying draw-order flip zone (blendshape + `Limit`) and `Bone` / `SKIN_LBS` /
//!   `SKIN_DQS` / `WEIGHTED_SUM` deformation influences with `IntensityModulator`.

#![cfg(feature = "gpu-software")]

use std::sync::Arc;

use p2l_runtime::ffi::{
    p2l_evaluate, p2l_gpu_create_software, p2l_gpu_destroy, p2l_gpu_draw_rig,
    p2l_gpu_target_create, p2l_gpu_target_destroy, p2l_gpu_target_ensure,
    p2l_gpu_target_read_pixels, p2l_gpu_upload_texture, p2l_physics_reset, p2l_render,
    p2l_render_texture, p2l_set_parameter, p2l_update, Handle, Model,
};
use p2l_runtime::gpu::{FILTER_BILINEAR, PIXEL_RGBA8_STRAIGHT};
use p2l_runtime::rig::*;

const CANVAS_W: u32 = 240;
const CANVAS_H: u32 = 160;

fn make_gradient_page() -> Vec<u8> {
    let mut rgba = vec![0u8; 32 * 32 * 4];
    for y in 0..32usize {
        for x in 0..32usize {
            let o = (y * 32 + x) * 4;
            let a = if x < 2 && y < 2 {
                0u8
            } else {
                (64 + (x + y) * 3).min(255) as u8
            };
            rgba[o] = (20 + x * 7).min(255) as u8;
            rgba[o + 1] = (30 + y * 7).min(255) as u8;
            rgba[o + 2] = (240usize.saturating_sub(x * 6)) as u8;
            rgba[o + 3] = a;
        }
    }
    rgba
}

fn make_solid_page(r: u8, g: u8, b: u8, a: u8) -> Vec<u8> {
    [r, g, b, a].repeat(16 * 16)
}

fn quad_geom(x: f32, y: f32, w: f32, h: f32, u0: f32, v0: f32, u1: f32, v1: f32, back_facing: bool) -> Geometry {
    // In p2l_runtime's GPU CCW convention (y down), (0, 2, 1) is front-facing, (0, 1, 2) is back-facing.
    let indices = if back_facing {
        vec![0, 1, 2, 1, 3, 2]
    } else {
        vec![0, 2, 1, 1, 2, 3]
    };
    Geometry {
        positions: vec![x, y, x + w, y, x, y + h, x + w, y + h],
        uvs: vec![u0, v0, u1, v0, u0, v1, u1, v1],
        indices,
    }
}

fn base_mesh(id: &str, geom: Geometry, page: i32, draw_order: f32) -> Mesh {
    Mesh {
        id: id.into(),
        name: id.into(),
        parent: None,
        blend: 0,
        alpha_blend: 0,
        masked_by: vec![],
        invert_mask: false,
        geometry: Some(geom),
        offsets: None,
        channels: vec![],
        draw_order,
        opacity: 1.0,
        multiply: [1.0; 3],
        screen: [0.0; 3],
        culling: false,
        visible: true,
        page,
        shapes: vec![],
        influences: vec![],
        slice_of: None,
        slice_shapes: vec![],
    }
}

fn scalar_channel(kind: Channel, param: usize, v0: f32, v1: f32) -> (Channel, Grid<ChannelValue>) {
    (
        kind,
        Grid::new(
            vec![Axis { parameter: param, keys: vec![0.0, 1.0] }],
            vec![(vec![0], ChannelValue::Scalar(v0)), (vec![1], ChannelValue::Scalar(v1))],
        )
        .unwrap(),
    )
}

fn color_channel(kind: Channel, param: usize, c0: [f32; 3], c1: [f32; 3]) -> (Channel, Grid<ChannelValue>) {
    (
        kind,
        Grid::new(
            vec![Axis { parameter: param, keys: vec![0.0, 1.0] }],
            vec![(vec![0], ChannelValue::Color(c0)), (vec![1], ChannelValue::Color(c1))],
        )
        .unwrap(),
    )
}

struct ShowcaseRig {
    rig: Rig,
    pages: Vec<(u32, u32, Vec<u8>)>,
    glow_pixel: (u32, u32),
    slice_only_rect: (u32, u32, u32, u32),
    slice_mixed_slice_rect: (u32, u32, u32, u32),
    slice_mixed_plain_rect: (u32, u32, u32, u32),
    flip_pixel: (u32, u32),
}

fn build_full_feature_showcase() -> ShowcaseRig {
    // Parameters:
    //  0: ParamAnim  [0..1] normal (drives warp, rotation, bone, part opacity/colors, intensity track)
    //  1: ParamBlend [0..1] blend  (drives Mesh/Part/Slice BlendShapes incl. drawOrder flip)
    //  2: ParamLimit [0..1] normal (drives Limit on ParamBlend)
    let parameters = vec![
        Parameter { id: "ParamAnim".into(), name: "Anim".into(), min: 0.0, max: 1.0, default: 0.0, blend: false, repeat: false },
        Parameter { id: "ParamBlend".into(), name: "Blend".into(), min: 0.0, max: 1.0, default: 0.0, blend: true, repeat: false },
        Parameter { id: "ParamLimit".into(), name: "Limit".into(), min: 0.0, max: 1.0, default: 1.0, blend: false, repeat: false },
    ];

    let pages = vec![
        (32u32, 32u32, make_gradient_page()),
        (16u32, 16u32, make_solid_page(230, 50, 40, 255)),
        (16u32, 16u32, make_solid_page(40, 90, 235, 255)),
        (16u32, 16u32, make_solid_page(50, 200, 90, 255)),
        (16u32, 16u32, make_solid_page(255, 160, 40, 255)),
    ];
    let textures = pages
        .iter()
        .enumerate()
        .map(|(i, &(w, h, _))| Texture {
            width: w,
            height: h,
            kind: TextureKind::External,
            data: vec![],
            uri: format!("page_{i}.png"),
        })
        .collect();

    let deformers = vec![
        Deformer {
            id: "WarpHost".into(),
            parent: None,
            part: None,
            visible: true,
            enabled: true,
            opacity: 1.0,
            multiply: [1.0; 3],
            screen: [0.0; 3],
            channels: vec![],
            kind: DeformerKind::Warp {
                columns: 1,
                rows: 1,
                bilinear: true,
                lattice: Some(
                    Grid::new(
                        vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
                        vec![
                            (vec![0], vec![0.0, 80.0, 120.0, 80.0, 0.0, 160.0, 120.0, 160.0]),
                            (vec![1], vec![2.0, 81.0, 122.0, 81.0, 2.0, 159.0, 122.0, 159.0]),
                        ],
                    )
                    .unwrap(),
                ),
                shapes: vec![],
            },
        },
        Deformer {
            id: "RotInfluencer".into(),
            parent: None,
            part: None,
            visible: true,
            enabled: true,
            opacity: 1.0,
            multiply: [1.0; 3],
            screen: [0.0; 3],
            channels: vec![],
            kind: DeformerKind::Rotation {
                base_angle: 0.0,
                pivot: Some(
                    Grid::new(
                        vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
                        vec![
                            (vec![0], Pivot { x: 180.0, y: 130.0, angle: 0.0, scale: 1.0 }),
                            (vec![1], Pivot { x: 184.0, y: 132.0, angle: 12.0, scale: 1.05 }),
                        ],
                    )
                    .unwrap(),
                ),
                flip_x: false,
                flip_y: false,
                shapes: vec![],
            },
        },
    ];

    // Unified transform indices: deformers are 0..2, bones are 2..4 (BoneRoot=2, BoneTip=3).
    let bones = vec![
        Bone {
            id: "BoneRoot".into(),
            name: "BoneRoot".into(),
            parent: None,
            part: None,
            visible: true,
            enabled: true,
            flip_x: false,
            flip_y: false,
            rest_x: 150.0,
            rest_y: 125.0,
            rest_angle: 0.0,
            length: 24.0,
            pivot: Some(
                Grid::new(
                    vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
                    vec![
                        (vec![0], Pivot { x: 150.0, y: 125.0, angle: 0.0, scale: 1.0 }),
                        (vec![1], Pivot { x: 152.0, y: 123.0, angle: 18.0, scale: 1.0 }),
                    ],
                )
                .unwrap(),
            ),
            shapes: vec![],
        },
        Bone {
            id: "BoneTip".into(),
            name: "BoneTip".into(),
            parent: Some(deformers.len()), // BoneRoot
            part: None,
            visible: true,
            enabled: true,
            flip_x: false,
            flip_y: false,
            rest_x: 24.0,
            rest_y: 0.0,
            rest_angle: 0.0,
            length: 20.0,
            pivot: Some(
                Grid::new(
                    vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
                    vec![
                        (vec![0], Pivot { x: 24.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                        (vec![1], Pivot { x: 24.0, y: 0.0, angle: -25.0, scale: 1.05 }),
                    ],
                )
                .unwrap(),
            ),
            shapes: vec![],
        },
    ];

    let mut meshes: Vec<Mesh> = Vec::new();
    let mut parts: Vec<Part> = Vec::new();
    let mut root_children: Vec<RenderNode> = Vec::new();

    // =========================================================================
    // ZONE 1: All 18 ColorBlend x 5 AlphaBlend modes (90 combinations)
    // =========================================================================
    for b in 0..18u8 {
        for a in 0..5u8 {
            let x = 2.0 + (b as f32) * 12.0;
            let y = 2.0 + (a as f32) * 9.0;
            let bg_idx = meshes.len();
            meshes.push(base_mesh(&format!("z1_bg_{b}_{a}"), quad_geom(x, y, 10.0, 7.0, 0.1, 0.4, 0.5, 0.9, false), 0, 100.0));
            root_children.push(RenderNode::Mesh(bg_idx));

            let top_idx = meshes.len();
            let mut top = base_mesh(&format!("z1_top_{b}_{a}"), quad_geom(x + 1.5, y + 1.0, 8.0, 5.5, 0.5, 0.1, 0.95, 0.65, false), 0, 110.0);
            top.blend = b;
            top.alpha_blend = a;
            meshes.push(top);
            root_children.push(RenderNode::Mesh(top_idx));
        }
    }

    // =========================================================================
    // ZONE 2: Additive / Glow / Screen directly over alpha=0 transparent canvas
    // =========================================================================
    let glow_modes: [u8; 6] = [1, 3, 4, 10, 11, 15];
    for (i, &mode) in glow_modes.iter().enumerate() {
        let x = 4.0 + (i as f32) * 18.0;
        let y = 54.0;
        let idx = meshes.len();
        let mut m = base_mesh(&format!("z2_glow_{mode}"), quad_geom(x, y, 14.0, 18.0, 0.0, 0.0, 1.0, 1.0, false), 4, 200.0);
        m.blend = mode;
        m.opacity = 0.85;
        meshes.push(m);
        root_children.push(RenderNode::Mesh(idx));
    }
    // AddPremultiplied (mode 1, Cubism Additive) is at i = 0 -> x in [4, 18], y in [54, 72]
    let glow_pixel = (11, 63);

    // =========================================================================
    // ZONE 3: Disjoint masks, overlapping mask, culled back-facing mask, invertMask, culling
    // =========================================================================
    let mask_left_idx = meshes.len();
    let mut mask_left = base_mesh("z3_mask_left", quad_geom(128.0, 54.0, 24.0, 38.0, 0.3, 0.3, 0.9, 0.9, false), 0, 250.0);
    mask_left.visible = false;
    meshes.push(mask_left);

    let mask_right_idx = meshes.len();
    let mut mask_right = base_mesh("z3_mask_right", quad_geom(174.0, 54.0, 24.0, 38.0, 0.3, 0.3, 0.9, 0.9, false), 0, 250.0);
    mask_right.visible = false;
    meshes.push(mask_right);

    let mask_culled_idx = meshes.len();
    let mut mask_culled = base_mesh("z3_mask_culled", quad_geom(126.0, 52.0, 74.0, 42.0, 0.5, 0.5, 1.0, 1.0, true), 1, 250.0);
    mask_culled.visible = false;
    mask_culled.culling = true;
    meshes.push(mask_culled);

    let z3_m1 = meshes.len();
    let mut m1 = base_mesh("z3_masked_left", quad_geom(126.0, 52.0, 32.0, 42.0, 0.0, 0.0, 1.0, 1.0, false), 1, 260.0);
    m1.masked_by = vec![mask_left_idx, mask_culled_idx];
    meshes.push(m1);
    root_children.push(RenderNode::Mesh(z3_m1));

    let z3_m2 = meshes.len();
    let mut m2 = base_mesh("z3_masked_left_reuse", quad_geom(134.0, 62.0, 24.0, 28.0, 0.0, 0.0, 1.0, 1.0, false), 3, 265.0);
    m2.masked_by = vec![mask_left_idx, mask_culled_idx];
    m2.opacity = 0.7;
    meshes.push(m2);
    root_children.push(RenderNode::Mesh(z3_m2));

    let z3_m3 = meshes.len();
    let mut m3 = base_mesh("z3_masked_right_inv", quad_geom(166.0, 52.0, 36.0, 42.0, 0.0, 0.0, 1.0, 1.0, false), 2, 270.0);
    m3.masked_by = vec![mask_right_idx, mask_culled_idx];
    m3.invert_mask = true;
    meshes.push(m3);
    root_children.push(RenderNode::Mesh(z3_m3));

    let z3_front = meshes.len();
    let mut mf = base_mesh("z3_cull_front", quad_geom(208.0, 54.0, 12.0, 16.0, 0.0, 0.0, 1.0, 1.0, false), 3, 275.0);
    mf.culling = true;
    meshes.push(mf);
    root_children.push(RenderNode::Mesh(z3_front));

    let z3_back = meshes.len();
    let mut mb = base_mesh("z3_cull_back", quad_geom(222.0, 54.0, 12.0, 16.0, 0.0, 0.0, 1.0, 1.0, true), 1, 275.0);
    mb.culling = true;
    meshes.push(mb);
    root_children.push(RenderNode::Mesh(z3_back));

    // =========================================================================
    // ZONE 4: SurfaceSlice x Isolated Group x Mask x Nested Group Matrix
    // =========================================================================
    let host_idx = meshes.len();
    let to_norm = |cx: f32, cy: f32| -> (f32, f32) { (cx / 120.0, (cy - 80.0) / 80.0) };
    let quads = [
        (4.0, 84.0, 22.0, 24.0),
        (32.0, 84.0, 24.0, 24.0),
        (62.0, 84.0, 24.0, 24.0),
        (10.0, 118.0, 34.0, 32.0),
    ];
    let mut host_pos = Vec::new();
    let mut host_uv = Vec::new();
    let mut host_idx_buf = Vec::new();
    for (qi, &(qx, qy, qw, qh)) in quads.iter().enumerate() {
        let base = (qi * 4) as u32;
        for &(px, py) in &[(qx, qy), (qx + qw, qy), (qx, qy + qh), (qx + qw, qy + qh)] {
            let (nx, ny) = to_norm(px, py);
            host_pos.push(nx);
            host_pos.push(ny);
        }
        host_uv.extend_from_slice(&[0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0]);
        host_idx_buf.extend_from_slice(&[base, base + 2, base + 1, base + 1, base + 2, base + 3]);
    }
    let host_uv_for_slices = host_uv.clone();
    let mut host = base_mesh(
        "z4_slice_host",
        Geometry { positions: host_pos, uvs: host_uv, indices: host_idx_buf },
        0,
        300.0,
    );
    host.parent = Some(0); // WarpHost
    host.opacity = 0.0;
    meshes.push(host);
    root_children.push(RenderNode::Mesh(host_idx));

    let make_slice = |id: &str, quad_i: usize, page: i32, draw_order: f32| -> Mesh {
        let base = (quad_i * 4) as u32;
        let mut s = base_mesh(
            id,
            Geometry {
                positions: vec![],
                uvs: host_uv_for_slices.clone(),
                indices: vec![base, base + 2, base + 1, base + 1, base + 2, base + 3],
            },
            page,
            draw_order,
        );
        s.slice_of = Some(host_idx);
        s
    };

    // 4a: Standalone culled SurfaceSlice with slice_shapes
    let slice_standalone_idx = meshes.len();
    let mut slice_standalone = make_slice("z4_slice_standalone", 0, 1, 310.0);
    slice_standalone.culling = true;
    slice_standalone.slice_shapes = vec![Binding {
        parameter: 1,
        keys: vec![0.0, 1.0],
        neutral: 0,
        shapes: vec![
            None,
            Some(PartShape { draw_order: 315.0, opacity: 0.65, multiply: [0.6, 1.0, 0.8], screen: [0.1, 0.0, 0.2] }),
        ],
        limits: vec![],
    }];
    meshes.push(slice_standalone);
    root_children.push(RenderNode::Mesh(slice_standalone_idx));

    // 4b: SurfaceSlice ALONE inside an Isolated offscreen group (PR #122 case 1)
    let slice_only_idx = meshes.len();
    meshes.push(make_slice("z4_slice_only_iso", 1, 2, 320.0));
    let part_slice_only = parts.len();
    let comp_half = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
        opacity: 0.5, multiply: [1.0; 3], screen: [0.0; 3],
    };
    parts.push(Part {
        id: "PartSliceOnly".into(),
        name: "PartSliceOnly".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 320,
        children: vec![Child::Mesh(slice_only_idx)],
        channels: vec![],
        composite: comp_half.clone(),
        shapes: vec![],
    });
    root_children.push(RenderNode::Group(RenderGroup {
        part: Some(part_slice_only),
        draw_order: 320,
        channels: vec![],
        composite: Some(comp_half.clone()),
        children: vec![RenderNode::Mesh(slice_only_idx)],
    }));

    // 4c: SurfaceSlice + distant plain mesh inside an Isolated offscreen group (PR #122 case 2)
    let slice_mixed_idx = meshes.len();
    meshes.push(make_slice("z4_slice_mixed_iso", 2, 3, 330.0));
    let plain_distant_idx = meshes.len();
    meshes.push(base_mesh("z4_plain_distant", quad_geom(94.0, 124.0, 20.0, 20.0, 0.0, 0.0, 1.0, 1.0, false), 1, 331.0));
    let part_slice_mixed = parts.len();
    parts.push(Part {
        id: "PartSliceMixed".into(),
        name: "PartSliceMixed".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 330,
        children: vec![Child::Mesh(slice_mixed_idx), Child::Mesh(plain_distant_idx)],
        channels: vec![],
        composite: comp_half.clone(),
        shapes: vec![],
    });
    root_children.push(RenderNode::Group(RenderGroup {
        part: Some(part_slice_mixed),
        draw_order: 330,
        channels: vec![],
        composite: Some(comp_half),
        children: vec![RenderNode::Mesh(slice_mixed_idx), RenderNode::Mesh(plain_distant_idx)],
    }));

    // 4d: Nested 2-level Isolated offscreen group containing a masked SurfaceSlice + masked_by_parts + animated channels
    let z4_bg_idx = meshes.len();
    meshes.push(base_mesh("z4_nested_bg", quad_geom(4.0, 114.0, 82.0, 42.0, 0.1, 0.1, 0.9, 0.9, false), 0, 340.0));
    root_children.push(RenderNode::Mesh(z4_bg_idx));

    let z4_mask_idx = meshes.len();
    let mut z4_mask = base_mesh("z4_nested_mask", quad_geom(8.0, 116.0, 42.0, 36.0, 0.2, 0.2, 0.9, 0.9, false), 0, 345.0);
    z4_mask.visible = false;
    meshes.push(z4_mask);

    let z4_part_mask_mesh = meshes.len();
    meshes.push(base_mesh("z4_part_mask_mesh", quad_geom(26.0, 126.0, 18.0, 22.0, 0.0, 0.0, 1.0, 1.0, false), 4, 346.0));
    let part_mask_src = parts.len();
    let comp_mask_src = Composite {
        blend: 10, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false,
        opacity: 0.7, multiply: [1.0; 3], screen: [0.0; 3],
    };
    parts.push(Part {
        id: "PartMaskSrc".into(),
        name: "PartMaskSrc".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 346,
        children: vec![Child::Mesh(z4_part_mask_mesh)],
        channels: vec![],
        composite: comp_mask_src.clone(),
        shapes: vec![],
    });

    let slice_nested_idx = meshes.len();
    meshes.push(make_slice("z4_slice_nested", 3, 1, 350.0));
    let nested_leaf_idx = meshes.len();
    let mut nested_leaf = base_mesh("z4_nested_leaf", quad_geom(48.0, 120.0, 32.0, 28.0, 0.0, 0.0, 1.0, 1.0, false), 2, 351.0);
    nested_leaf.blend = 12; // Overlay
    meshes.push(nested_leaf);

    let comp_inner = Composite {
        blend: 6, // Multiply
        alpha_blend: 0,
        masked_by: vec![],
        masked_by_parts: vec![part_mask_src],
        invert_mask: true,
        opacity: 0.85,
        multiply: [0.9, 0.85, 1.0],
        screen: [0.05, 0.0, 0.1],
    };
    let part_inner = parts.len();
    parts.push(Part {
        id: "PartInnerIso".into(),
        name: "PartInnerIso".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 350,
        children: vec![Child::Mesh(slice_nested_idx)],
        channels: vec![],
        composite: comp_inner.clone(),
        shapes: vec![],
    });

    let comp_outer = Composite {
        blend: 12, // Overlay
        alpha_blend: 1, // Atop
        masked_by: vec![z4_mask_idx],
        masked_by_parts: vec![],
        invert_mask: false,
        opacity: 0.8,
        multiply: [1.0, 0.9, 0.8],
        screen: [0.0, 0.05, 0.1],
    };
    let outer_channels = vec![
        scalar_channel(Channel::Opacity, 0, 0.45, 0.95),
        color_channel(Channel::MultiplyColor, 0, [1.0, 0.9, 0.8], [0.6, 1.0, 0.9]),
        color_channel(Channel::ScreenColor, 0, [0.0, 0.0, 0.0], [0.1, 0.05, 0.15]),
    ];
    let part_outer = parts.len();
    parts.push(Part {
        id: "PartOuterIso".into(),
        name: "PartOuterIso".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 355,
        children: vec![Child::Mesh(nested_leaf_idx), Child::Part(part_inner)],
        channels: outer_channels.clone(),
        composite: comp_outer.clone(),
        shapes: vec![],
    });

    root_children.push(RenderNode::Group(RenderGroup {
        part: Some(part_mask_src),
        draw_order: 346,
        channels: vec![],
        composite: Some(comp_mask_src),
        children: vec![RenderNode::Mesh(z4_part_mask_mesh)],
    }));
    root_children.push(RenderNode::Group(RenderGroup {
        part: Some(part_outer),
        draw_order: 355,
        channels: outer_channels,
        composite: Some(comp_outer),
        children: vec![
            RenderNode::Mesh(nested_leaf_idx),
            RenderNode::Group(RenderGroup {
                part: Some(part_inner),
                draw_order: 350,
                channels: vec![],
                composite: Some(comp_inner),
                children: vec![RenderNode::Mesh(slice_nested_idx)],
            }),
        ],
    }));

    // =========================================================================
    // ZONE 5: Error-amplifying DrawOrder Flip + Bone LBS/DQS + WEIGHTED_SUM Influence
    // =========================================================================
    let flip_red_idx = meshes.len();
    meshes.push(base_mesh("z5_flip_red", quad_geom(130.0, 108.0, 26.0, 26.0, 0.0, 0.0, 1.0, 1.0, false), 1, 400.0));
    root_children.push(RenderNode::Mesh(flip_red_idx));

    let flip_blue_idx = meshes.len();
    let mut flip_blue = base_mesh("z5_flip_blue", quad_geom(130.0, 108.0, 26.0, 26.0, 0.0, 0.0, 1.0, 1.0, false), 2, 390.0);
    flip_blue.shapes = vec![Binding {
        parameter: 1,
        keys: vec![0.0, 1.0],
        neutral: 0,
        shapes: vec![
            None,
            Some(MeshShape {
                deltas: vec![0.0; 8],
                draw_order: 490.0,
                opacity: 1.0,
                multiply: [1.0; 3],
                screen: [0.0; 3],
            }),
        ],
        limits: vec![Limit {
            parameter: 2,
            points: vec![(0.0, 0.0), (1.0, 1.0)],
        }],
    }];
    meshes.push(flip_blue);
    root_children.push(RenderNode::Mesh(flip_blue_idx));
    let flip_pixel = (143, 121);

    let skinned_idx = meshes.len();
    let mut skinned = base_mesh("z5_skinned_dqs", quad_geom(168.0, 114.0, 32.0, 28.0, 0.0, 0.0, 1.0, 1.0, false), 3, 410.0);
    skinned.influences = vec![
        DeformInfluence {
            source: InfluenceSource::Bone(0),
            weights: vec![0.7, 0.3, 0.7, 0.3],
            blend_mode: InfluenceBlendMode::SkinDqs,
            vertex_indices: vec![],
            intensity: 1.0,
            intensity_channels: vec![],
            intensity_modulators: vec![],
            source_rest_positions: None,
            local_offsets: None,
            local_shapes: vec![],
        },
        DeformInfluence {
            source: InfluenceSource::Bone(1),
            weights: vec![0.3, 0.7, 0.3, 0.7],
            blend_mode: InfluenceBlendMode::SkinDqs,
            vertex_indices: vec![],
            intensity: 1.0,
            intensity_channels: vec![],
            intensity_modulators: vec![],
            source_rest_positions: None,
            local_offsets: None,
            local_shapes: vec![],
        },
    ];
    meshes.push(skinned);
    root_children.push(RenderNode::Mesh(skinned_idx));

    let weighted_idx = meshes.len();
    let mut weighted = base_mesh("z5_weighted_mod", quad_geom(206.0, 114.0, 24.0, 28.0, 0.0, 0.0, 1.0, 1.0, false), 4, 415.0);
    weighted.influences = vec![DeformInfluence {
        source: InfluenceSource::DeformerChain(Some(1)),
        weights: vec![1.0, 1.0, 0.5, 0.5],
        blend_mode: InfluenceBlendMode::WeightedSum,
        vertex_indices: vec![],
        intensity: 1.0,
        intensity_channels: vec![],
        intensity_modulators: vec![IntensityModulator {
            base: 0.4,
            track: Some(
                Grid::new(
                    vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
                    vec![(vec![0], 0.25), (vec![1], 0.9)],
                )
                .unwrap(),
            ),
            shapes: vec![Binding {
                parameter: 1,
                keys: vec![0.0, 1.0],
                neutral: 0,
                shapes: vec![None, Some(0.2)],
                limits: vec![],
            }],
        }],
        source_rest_positions: None,
        local_offsets: None,
        local_shapes: vec![],
    }];
    meshes.push(weighted);
    root_children.push(RenderNode::Mesh(weighted_idx));

    let transform_order = Rig::compute_transform_order(&deformers, &bones).unwrap();
    let rig = Rig {
        canvas: Canvas { width: CANVAS_W as f32, height: CANVAS_H as f32, origin_x: 0.0, origin_y: 0.0, pixels_per_unit: None },
        parameters,
        deformers,
        bones,
        parts,
        meshes,
        surface_slices: vec![],
        glues: vec![],
        render: RenderGroup { part: None, draw_order: 500, channels: vec![], composite: None, children: root_children },
        textures,
        physics_fps: 30.0,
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
        pose_fade_in: 0.5,
        transform_order,
    };

    ShowcaseRig {
        rig,
        pages,
        glow_pixel,
        slice_only_rect: (36, 87, 54, 105),
        slice_mixed_slice_rect: (66, 87, 84, 105),
        slice_mixed_plain_rect: (96, 126, 112, 142),
        flip_pixel,
    }
}

fn rect_non_zero_pixels(pixels: &[u8], w: u32, rect: (u32, u32, u32, u32)) -> usize {
    let mut n = 0usize;
    for y in rect.1..rect.3 {
        for x in rect.0..rect.2 {
            let o = ((y * w + x) * 4) as usize;
            if pixels[o + 3] > 0 {
                n += 1;
            }
        }
    }
    n
}

#[test]
fn full_feature_matrix_gpu_matches_cpu_across_poses_viewports_and_scales() {
    let sc = build_full_feature_showcase();
    let mut handle = Handle::new(Arc::new(Model::new(sc.rig)));
    for (p, &(pw, ph, ref rgba)) in sc.pages.iter().enumerate() {
        assert!(unsafe { p2l_render_texture(&mut handle, p as u32, rgba.as_ptr(), pw, ph) });
    }

    let gpu = unsafe { p2l_gpu_create_software() };
    assert!(!gpu.is_null(), "p2l_gpu_create_software failed");
    let page_tex_ids: Vec<u32> = sc
        .pages
        .iter()
        .map(|&(pw, ph, ref rgba)| {
            let id = unsafe {
                p2l_gpu_upload_texture(gpu, rgba.as_ptr(), pw, ph, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
            };
            assert!(id != 0, "p2l_gpu_upload_texture failed");
            id
        })
        .collect();
    let target = unsafe { p2l_gpu_target_create(gpu) };
    assert!(!target.is_null(), "p2l_gpu_target_create failed");

    let viewports: [(&str, u32, u32, f32, f32, f32); 4] = [
        ("fit", CANVAS_W, CANVAS_H, 1.0, 0.0, 0.0),
        ("zoom_tl", 160, 120, 1.5, -4.0, -4.0),
        ("zoom_mid", 160, 120, 1.6, -90.0, -65.0),
        ("mask_corner", 120, 96, 1.8, -238.0, -96.0),
    ];

    let poses: [(&str, [f32; 3]); 3] = [
        ("rest", [0.0, 0.0, 1.0]),
        ("mid", [0.45, 0.6, 0.7]),
        ("extreme", [1.0, 1.0, 1.0]),
    ];

    for &(pose_name, vals) in &poses {
        for (pi, &v) in vals.iter().enumerate() {
            unsafe { p2l_set_parameter(&mut handle, pi as u32, v) };
        }
        unsafe { p2l_evaluate(&mut handle) };

        for &(vp_name, w, h, scale, ox, oy) in &viewports {
            let mut cpu = vec![0u8; (w * h * 4) as usize];
            let xf = [scale, 0.0, 0.0, scale, ox, oy];
            assert!(unsafe { p2l_render(&mut handle, cpu.as_mut_ptr(), w, h, xf.as_ptr(), 0) });

            for aa_scale in [1u32, 2u32] {
                if aa_scale == 2 && vp_name != "fit" && vp_name != "mask_corner" {
                    continue;
                }
                let cpu_ref: Vec<u8> = if aa_scale == 1 {
                    cpu.clone()
                } else {
                    let (sw, sh) = (w * aa_scale, h * aa_scale);
                    let mut hi = vec![0u8; (sw * sh * 4) as usize];
                    let sxf = [scale * aa_scale as f32, 0.0, 0.0, scale * aa_scale as f32, ox * aa_scale as f32, oy * aa_scale as f32];
                    assert!(unsafe { p2l_render(&mut handle, hi.as_mut_ptr(), sw, sh, sxf.as_ptr(), 0) });
                    let mut down = vec![0u8; (w * h * 4) as usize];
                    let area = (aa_scale * aa_scale) as u32;
                    for y in 0..h {
                        for x in 0..w {
                            let mut sum = [0u32; 4];
                            for sy in 0..aa_scale {
                                for sx in 0..aa_scale {
                                    let ho = (((y * aa_scale + sy) * sw + (x * aa_scale + sx)) * 4) as usize;
                                    for c in 0..4 {
                                        sum[c] += hi[ho + c] as u32;
                                    }
                                }
                            }
                            let lo = ((y * w + x) * 4) as usize;
                            for c in 0..4 {
                                down[lo + c] = ((sum[c] + area / 2) / area) as u8;
                            }
                        }
                    }
                    down
                };
                let mut native_tex = 0u64;
                let mut cap_w = 0u32;
                let mut cap_h = 0u32;
                let mut fmt = 0i32;
                assert!(unsafe {
                    p2l_gpu_target_ensure(gpu, target, w, h, 0, aa_scale, &mut native_tex, &mut cap_w, &mut cap_h, &mut fmt)
                });
                assert!(
                    unsafe {
                        p2l_gpu_draw_rig(
                            gpu,
                            target,
                            &handle,
                            page_tex_ids.as_ptr(),
                            page_tex_ids.len() as u32,
                            w,
                            h,
                            scale,
                            ox,
                            oy,
                        )
                    },
                    "p2l_gpu_draw_rig failed on pose={pose_name} vp={vp_name} aa={aa_scale}"
                );
                let mut got = vec![0u8; (w * h * 4) as usize];
                assert!(unsafe { p2l_gpu_target_read_pixels(gpu, target, w, h, got.as_mut_ptr()) });

                let mut max_diff = 0u8;
                let mut worst = (0u32, 0u32, [0u8; 4], [0u8; 4]);
                for y in 0..h {
                    for x in 0..w {
                        let o = ((y * w + x) * 4) as usize;
                        let c = [cpu_ref[o], cpu_ref[o + 1], cpu_ref[o + 2], cpu_ref[o + 3]];
                        let g = [got[o], got[o + 1], got[o + 2], got[o + 3]];
                        let d = c[0].abs_diff(g[0])
                            .max(c[1].abs_diff(g[1]))
                            .max(c[2].abs_diff(g[2]))
                            .max(c[3].abs_diff(g[3]));
                        if d > max_diff {
                            max_diff = d;
                            worst = (x, y, c, g);
                        }
                    }
                }
                assert!(
                    max_diff <= 2,
                    "GPU vs CPU mismatch on pose={pose_name} vp={vp_name} aa={aa_scale}: max_diff={max_diff} at ({},{}) cpu={:?} gpu={:?}",
                    worst.0, worst.1, worst.2, worst.3
                );

                if vp_name == "fit" && aa_scale == 1 {
                    // 1. Zone 2: Cubism AddPremultiplied (mode 1) over alpha=0 must emit premultiplied RGB > 0 with alpha == 0.
                    let go = ((sc.glow_pixel.1 * w + sc.glow_pixel.0) * 4) as usize;
                    assert_eq!(got[go + 3], 0, "AddPremultiplied over transparent canvas must keep alpha=0");
                    assert!(got[go] > 80, "AddPremultiplied over alpha=0 must preserve premultiplied RGB glow, got {:?}", &got[go..go + 4]);

                    // 2. Zone 4b: Slice-only isolated group must draw full interior (PR #122).
                    let c_only = rect_non_zero_pixels(&got, w, sc.slice_only_rect);
                    let expected_only = ((sc.slice_only_rect.2 - sc.slice_only_rect.0) * (sc.slice_only_rect.3 - sc.slice_only_rect.1)) as usize;
                    assert_eq!(c_only, expected_only, "Slice-only isolated group lost pixels (got {c_only}/{expected_only}) on pose={pose_name}");

                    // 3. Zone 4c: Slice + distant plain mesh isolated group must draw BOTH regions (PR #122).
                    let c_ms = rect_non_zero_pixels(&got, w, sc.slice_mixed_slice_rect);
                    let c_mp = rect_non_zero_pixels(&got, w, sc.slice_mixed_plain_rect);
                    let exp_ms = ((sc.slice_mixed_slice_rect.2 - sc.slice_mixed_slice_rect.0) * (sc.slice_mixed_slice_rect.3 - sc.slice_mixed_slice_rect.1)) as usize;
                    let exp_mp = ((sc.slice_mixed_plain_rect.2 - sc.slice_mixed_plain_rect.0) * (sc.slice_mixed_plain_rect.3 - sc.slice_mixed_plain_rect.1)) as usize;
                    assert_eq!(c_ms, exp_ms, "Mixed isolated group clipped its SurfaceSlice (got {c_ms}/{exp_ms}) on pose={pose_name}");
                    assert_eq!(c_mp, exp_mp, "Mixed isolated group lost its plain mesh (got {c_mp}/{exp_mp}) on pose={pose_name}");

                    // 4. Zone 5: DrawOrder flip must swap Red -> Blue between rest and extreme.
                    let fo = ((sc.flip_pixel.1 * w + sc.flip_pixel.0) * 4) as usize;
                    if pose_name == "rest" {
                        assert!(got[fo] > 200 && got[fo + 2] < 80, "Rest pose must show RED on top, got {:?}", &got[fo..fo + 4]);
                    } else if pose_name == "extreme" {
                        assert!(got[fo + 2] > 200 && got[fo] < 80, "Extreme pose must flip BLUE on top via BlendShape drawOrder, got {:?}", &got[fo..fo + 4]);
                    }
                }
            }
        }
    }

    unsafe {
        p2l_gpu_target_destroy(gpu, target);
        p2l_gpu_destroy(gpu);
    }
}

/// Coupled Standard-mode (Cubism 3.0–5.3 compatible) GPU-vs-CPU conformance test.
///
/// Packs repeat-wrapping parameters, 0.001 step-switch keyforms, collapsed zero-area Warp ->
/// child Rotation, multi-writer X/Y/Angle physics driving deformers & glues, chained static +
/// dynamic + 100%-replacement glues attached to masked & blended meshes, shared-mask corner reuse
/// (PR #121), premultiplied Cubism additive glow over alpha=0, fractional BlendShape drawOrder
/// flip with duplicate limit knots, and nested Isolated offscreen groups with zero-opacity culling
/// into ONE interacting model verified at scale=1 and scale=2 across 4 adversarial viewports.
#[test]
fn standard_cubism_coupled_gpu_conformance() {
    // Parameters:
    //  0: ParamMove     [-1..1]   (0.001 step-switch at 0.499/0.500, drives warp, physics, iso opacity)
    //  1: ParamRepeat   [0..10]   (repeat=true, wrapped at -3.5 and 12.5, drives rotation & physics)
    //  2: ParamBlend    [0..1]    (blend=true, drives BlendShape drawOrder flip + rotation/warp blend)
    //  3: ParamLimit    [0..1]    (drives duplicate-knot Limit + part gating)
    //  4: ParamCollapse [0..1]    (collapses parent warp to zero area at 1.0)
    //  5: ParamPhysOutX [-30..30] (physics X output -> drives deformer)
    //  6: ParamPhysOutY [-30..30] (physics Y output -> drives seam rotation)
    //  7: ParamPhysOutA [-30..30] (multi-writer physics Angle output -> drives hero rotation)
    let parameters = vec![
        Parameter { id: "ParamMove".into(), name: "Move".into(), min: -1.0, max: 1.0, default: 0.0, blend: false, repeat: false },
        Parameter { id: "ParamRepeat".into(), name: "Repeat".into(), min: 0.0, max: 10.0, default: 0.0, blend: false, repeat: true },
        Parameter { id: "ParamBlend".into(), name: "Blend".into(), min: 0.0, max: 1.0, default: 0.0, blend: true, repeat: false },
        Parameter { id: "ParamLimit".into(), name: "Limit".into(), min: 0.0, max: 1.0, default: 1.0, blend: false, repeat: false },
        Parameter { id: "ParamCollapse".into(), name: "Collapse".into(), min: 0.0, max: 1.0, default: 0.0, blend: false, repeat: false },
        Parameter { id: "ParamPhysOutX".into(), name: "PhysOutX".into(), min: -30.0, max: 30.0, default: 0.0, blend: false, repeat: false },
        Parameter { id: "ParamPhysOutY".into(), name: "PhysOutY".into(), min: -30.0, max: 30.0, default: 0.0, blend: false, repeat: false },
        Parameter { id: "ParamPhysOutA".into(), name: "PhysOutA".into(), min: -30.0, max: 30.0, default: 0.0, blend: false, repeat: false },
    ];

    let pages = vec![
        (32u32, 32u32, make_gradient_page()),
        (16u32, 16u32, make_solid_page(230, 56, 44, 255)),
        (16u32, 16u32, make_solid_page(42, 92, 236, 255)),
        (16u32, 16u32, make_solid_page(48, 198, 92, 255)),
        (16u32, 16u32, make_solid_page(255, 165, 42, 255)),
    ];
    let textures = pages
        .iter()
        .enumerate()
        .map(|(i, &(w, h, _))| Texture { width: w, height: h, kind: TextureKind::External, data: vec![], uri: format!("std_{i}.png") })
        .collect();

    // Deformers:
    //  0: WarpOuter (0.001 step-switch, unclamped plain opacity 1.4)
    //  1: RotHero (child of WarpOuter, driven by ParamRepeat + ParamPhysOutA)
    //  2: WarpCollapse (collapses to zero area at ParamCollapse=1.0)
    //  3: RotUnderCollapsed (child of WarpCollapse)
    //  4: RotSeamA (driven by ParamMove)
    //  5: RotSeamB (driven by ParamPhysOutY)
    let deformers = vec![
        Deformer {
            id: "WarpOuter".into(), parent: None, part: None, visible: true, enabled: true,
            opacity: 1.4, multiply: [0.95, 0.9, 0.92], screen: [0.02, 0.04, 0.03], channels: vec![],
            kind: DeformerKind::Warp {
                columns: 1, rows: 1, bilinear: false,
                lattice: Some(Grid::new(
                    vec![Axis { parameter: 0, keys: vec![-1.0, 0.499, 0.500, 1.0] }],
                    vec![
                        (vec![0], vec![4.0, 4.0, 92.0, 4.0, 4.0, 88.0, 92.0, 88.0]),
                        (vec![1], vec![8.0, 8.0, 96.0, 8.0, 8.0, 92.0, 96.0, 92.0]),
                        (vec![2], vec![14.0, 12.0, 102.0, 12.0, 14.0, 96.0, 102.0, 96.0]),
                        (vec![3], vec![18.0, 14.0, 106.0, 14.0, 18.0, 98.0, 106.0, 98.0]),
                    ],
                ).unwrap()),
                shapes: vec![],
            },
        },
        Deformer {
            id: "RotHero".into(), parent: Some(0), part: None, visible: true, enabled: true,
            opacity: 0.65, multiply: [0.92, 0.96, 0.88], screen: [0.0; 3], channels: vec![],
            kind: DeformerKind::Rotation {
                base_angle: 10.0,
                pivot: Some(Grid::new(
                    vec![Axis { parameter: 1, keys: vec![0.0, 5.0, 10.0] }, Axis { parameter: 7, keys: vec![-30.0, 0.0, 30.0] }],
                    vec![
                        (vec![0, 0], Pivot { x: 0.45, y: 0.45, angle: -16.0, scale: 0.96 }),
                        (vec![0, 1], Pivot { x: 0.50, y: 0.50, angle: 0.0, scale: 1.0 }),
                        (vec![0, 2], Pivot { x: 0.55, y: 0.50, angle: 16.0, scale: 1.04 }),
                        (vec![1, 0], Pivot { x: 0.48, y: 0.48, angle: 10.0, scale: 1.02 }),
                        (vec![1, 1], Pivot { x: 0.52, y: 0.52, angle: 22.0, scale: 1.05 }),
                        (vec![1, 2], Pivot { x: 0.56, y: 0.54, angle: 34.0, scale: 1.08 }),
                        (vec![2, 0], Pivot { x: 0.45, y: 0.45, angle: -16.0, scale: 0.96 }),
                        (vec![2, 1], Pivot { x: 0.50, y: 0.50, angle: 0.0, scale: 1.0 }),
                        (vec![2, 2], Pivot { x: 0.55, y: 0.50, angle: 16.0, scale: 1.04 }),
                    ],
                ).unwrap()),
                flip_x: false, flip_y: false, shapes: vec![],
            },
        },
        Deformer {
            id: "WarpCollapse".into(), parent: None, part: None, visible: true, enabled: true,
            opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3], channels: vec![],
            kind: DeformerKind::Warp {
                columns: 1, rows: 1, bilinear: true,
                lattice: Some(Grid::new(
                    vec![Axis { parameter: 4, keys: vec![0.0, 1.0] }],
                    vec![
                        (vec![0], vec![104.0, 8.0, 144.0, 8.0, 104.0, 48.0, 144.0, 48.0]),
                        (vec![1], vec![124.0, 28.0, 124.0, 28.0, 124.0, 28.0, 124.0, 28.0]),
                    ],
                ).unwrap()),
                shapes: vec![],
            },
        },
        Deformer {
            id: "RotUnderCollapsed".into(), parent: Some(2), part: None, visible: true, enabled: true,
            opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3], channels: vec![],
            kind: DeformerKind::Rotation {
                base_angle: 0.0,
                pivot: Some(Grid::new(
                    vec![Axis { parameter: 0, keys: vec![-1.0, 1.0] }],
                    vec![
                        (vec![0], Pivot { x: 0.5, y: 0.5, angle: -10.0, scale: 1.0 }),
                        (vec![1], Pivot { x: 0.5, y: 0.5, angle: 10.0, scale: 1.0 }),
                    ],
                ).unwrap()),
                flip_x: false, flip_y: false, shapes: vec![],
            },
        },
        Deformer {
            id: "RotSeamA".into(), parent: None, part: None, visible: true, enabled: true,
            opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3], channels: vec![],
            kind: DeformerKind::Rotation {
                base_angle: 0.0,
                pivot: Some(Grid::new(
                    vec![Axis { parameter: 0, keys: vec![-1.0, 1.0] }],
                    vec![
                        (vec![0], Pivot { x: 112.0, y: 80.0, angle: -14.0, scale: 1.0 }),
                        (vec![1], Pivot { x: 116.0, y: 78.0, angle: 14.0, scale: 1.04 }),
                    ],
                ).unwrap()),
                flip_x: false, flip_y: false, shapes: vec![],
            },
        },
        Deformer {
            id: "RotSeamB".into(), parent: None, part: None, visible: true, enabled: true,
            opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3], channels: vec![],
            kind: DeformerKind::Rotation {
                base_angle: 0.0,
                pivot: Some(Grid::new(
                    vec![Axis { parameter: 6, keys: vec![-30.0, 30.0] }],
                    vec![
                        (vec![0], Pivot { x: 138.0, y: 80.0, angle: 18.0, scale: 1.0 }),
                        (vec![1], Pivot { x: 134.0, y: 82.0, angle: -18.0, scale: 1.04 }),
                    ],
                ).unwrap()),
                flip_x: false, flip_y: false, shapes: vec![],
            },
        },
    ];

    let mut meshes = Vec::new();
    let mut parts = Vec::new();
    let mut root_children = Vec::new();

    // Shared mask + culled back-facing mask (PR #121 corner reuse)
    let mask_idx = meshes.len();
    let mut mask = base_mesh("std_mask", quad_geom(22.0, 22.0, 126.0, 108.0, 0.2, 0.2, 0.9, 0.9, false), 0, 100.0);
    mask.visible = false;
    meshes.push(mask);

    let mask_cull_idx = meshes.len();
    let mut mask_cull = base_mesh("std_mask_cull", quad_geom(18.0, 18.0, 134.0, 114.0, 0.2, 0.2, 0.9, 0.9, true), 1, 100.0);
    mask_cull.visible = false;
    mask_cull.culling = true;
    meshes.push(mask_cull);

    // First shared-mask mesh straddling corner of mask_corner viewport
    let corner_idx = meshes.len();
    let mut corner = base_mesh("std_masked_corner", quad_geom(14.0, 16.0, 28.0, 26.0, 0.0, 0.0, 1.0, 1.0, false), 1, 200.0);
    corner.masked_by = vec![mask_idx, mask_cull_idx];
    meshes.push(corner);
    root_children.push(RenderNode::Mesh(corner_idx));

    // Hero mesh inside WarpOuter -> RotHero, sharing the same mask set + 0.001 step-switch opacity
    let hero_idx = meshes.len();
    let mut hero = base_mesh("std_hero", quad_geom(-16.0, -16.0, 32.0, 32.0, 0.1, 0.1, 0.9, 0.9, false), 0, 210.0);
    hero.parent = Some(1);
    hero.masked_by = vec![mask_idx, mask_cull_idx];
    hero.channels = vec![(
        Channel::Opacity,
        Grid::new(
            vec![Axis { parameter: 0, keys: vec![-1.0, 0.499, 0.500, 1.0] }],
            vec![
                (vec![0], ChannelValue::Scalar(0.9)),
                (vec![1], ChannelValue::Scalar(0.35)),
                (vec![2], ChannelValue::Scalar(1.0)),
                (vec![3], ChannelValue::Scalar(1.0)),
            ],
        ).unwrap(),
    )];
    meshes.push(hero);
    root_children.push(RenderNode::Mesh(hero_idx));

    // Collapsed warp child
    let coll_idx = meshes.len();
    let mut coll = base_mesh("std_collapsed", quad_geom(-10.0, -10.0, 20.0, 20.0, 0.0, 0.0, 1.0, 1.0, false), 3, 220.0);
    coll.parent = Some(3);
    meshes.push(coll);
    root_children.push(RenderNode::Mesh(coll_idx));

    // Glued & masked seam pair driven by opposing deformers (one driven by Physics Y!)
    let seam_a_idx = meshes.len();
    let mut seam_a = base_mesh("std_seam_a", quad_geom(-12.0, -12.0, 24.0, 24.0, 0.0, 0.0, 1.0, 1.0, false), 1, 230.0);
    seam_a.parent = Some(4);
    seam_a.masked_by = vec![mask_idx];
    meshes.push(seam_a);
    root_children.push(RenderNode::Mesh(seam_a_idx));

    let seam_b_idx = meshes.len();
    let mut seam_b = base_mesh("std_seam_b", quad_geom(-12.0, -12.0, 24.0, 24.0, 0.0, 0.0, 1.0, 1.0, false), 2, 232.0);
    seam_b.parent = Some(5);
    seam_b.blend = 2; // MultiplyPremultiplied
    meshes.push(seam_b);
    root_children.push(RenderNode::Mesh(seam_b_idx));

    let glues = vec![Glue {
        id: "SeamAB".into(),
        mesh_a: seam_a_idx,
        mesh_b: seam_b_idx,
        pairs: vec![GluePair { a: 0, b: 0, weight_a: 0.5, weight_b: 0.5 }, GluePair { a: 1, b: 1, weight_a: 0.0, weight_b: 1.0 }],
        intensity: 1.0,
        channels: vec![(
            Channel::GlueIntensity,
            Grid::new(vec![Axis { parameter: 0, keys: vec![-1.0, 1.0] }], vec![(vec![0], ChannelValue::Scalar(0.3)), (vec![1], ChannelValue::Scalar(1.0))]).unwrap(),
        )],
    }];

    // Premultiplied Cubism additive glow over alpha=0 transparent canvas
    let glow_idx = meshes.len();
    let mut glow = base_mesh("std_glow", quad_geom(196.0, 18.0, 28.0, 28.0, 0.0, 0.0, 1.0, 1.0, false), 4, 240.0);
    glow.blend = 1; // AddPremultiplied
    glow.opacity = 0.85;
    meshes.push(glow);
    root_children.push(RenderNode::Mesh(glow_idx));

    // Fractional BlendShape drawOrder flip with duplicate Limit knots
    let flip_red_idx = meshes.len();
    meshes.push(base_mesh("std_flip_red", quad_geom(156.0, 56.0, 32.0, 32.0, 0.0, 0.0, 1.0, 1.0, false), 1, 400.0));
    root_children.push(RenderNode::Mesh(flip_red_idx));

    let flip_blue_idx = meshes.len();
    let mut flip_blue = base_mesh("std_flip_blue", quad_geom(156.0, 56.0, 32.0, 32.0, 0.0, 0.0, 1.0, 1.0, false), 2, 390.6);
    flip_blue.shapes = vec![Binding {
        parameter: 2,
        keys: vec![0.0, 1.0],
        neutral: 0,
        shapes: vec![None, Some(MeshShape { deltas: vec![0.0; 8], draw_order: 490.6, opacity: 1.0, multiply: [1.0; 3], screen: [0.0; 3] })],
        limits: vec![Limit { parameter: 3, points: vec![(0.0, 0.0), (0.5, 0.5), (0.5, 0.5), (1.0, 1.0)] }],
    }];
    meshes.push(flip_blue);
    root_children.push(RenderNode::Mesh(flip_blue_idx));

    // Nested Cubism 5.3 Isolated offscreen group with zero-opacity culling at ParamMove = -1.0
    let iso_child_idx = meshes.len();
    meshes.push(base_mesh("std_iso_child", quad_geom(164.0, 104.0, 44.0, 40.0, 0.0, 0.0, 1.0, 1.0, false), 3, 500.0));
    let iso_inner_idx = meshes.len();
    let mut iso_inner = base_mesh("std_iso_inner", quad_geom(174.0, 114.0, 24.0, 24.0, 0.0, 0.0, 1.0, 1.0, false), 4, 505.0);
    iso_inner.blend = 1;
    meshes.push(iso_inner);

    let comp_inner = Composite { blend: 1, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 0.8, multiply: [1.0; 3], screen: [0.0; 3] };
    let part_inner = parts.len();
    parts.push(Part { id: "StdIsoInner".into(), name: "StdIsoInner".into(), visible: true, sketch: false, group_mode: 2, draw_order: 508, children: vec![Child::Mesh(iso_inner_idx)], channels: vec![], composite: comp_inner.clone(), shapes: vec![] });

    let iso_channels = vec![
        (Channel::Opacity, Grid::new(vec![Axis { parameter: 0, keys: vec![-1.0, 0.0, 1.0] }], vec![(vec![0], ChannelValue::Scalar(0.0)), (vec![1], ChannelValue::Scalar(0.75)), (vec![2], ChannelValue::Scalar(1.0))]).unwrap()),
        (Channel::DrawOrder, Grid::new(vec![Axis { parameter: 0, keys: vec![-1.0, 1.0] }], vec![(vec![0], ChannelValue::Scalar(460.0)), (vec![1], ChannelValue::Scalar(580.0))]).unwrap()),
    ];
    let comp_outer = Composite { blend: 2, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 0.85, multiply: [0.95, 0.86, 0.82], screen: [0.02, 0.04, 0.05] };
    let part_outer = parts.len();
    parts.push(Part { id: "StdIsoOuter".into(), name: "StdIsoOuter".into(), visible: true, sketch: false, group_mode: 2, draw_order: 515, children: vec![Child::Mesh(iso_child_idx), Child::Part(part_inner)], channels: iso_channels.clone(), composite: comp_outer.clone(), shapes: vec![] });

    root_children.push(RenderNode::Group(RenderGroup {
        part: Some(part_outer),
        draw_order: 515,
        channels: iso_channels,
        composite: Some(comp_outer),
        children: vec![
            RenderNode::Mesh(iso_child_idx),
            RenderNode::Group(RenderGroup { part: Some(part_inner), draw_order: 508, channels: vec![], composite: Some(comp_inner), children: vec![RenderNode::Mesh(iso_inner_idx)] }),
        ],
    }));

    // Multi-writer X/Y/Angle physics directly driving deformers & glues
    let norm = Normalization { position_min: -10.0, position_default: 0.0, position_max: 10.0, angle_min: -10.0, angle_default: 0.0, angle_max: 10.0 };
    let physics = vec![
        PhysicsGroup {
            id: "PhysMain".into(), name: "PhysMain".into(),
            inputs: vec![
                PhysicsInput { parameter: 0, weight: 50.0, source: PhysicsSource::X, reflect: false },
                PhysicsInput { parameter: 0, weight: 75.0, source: PhysicsSource::Y, reflect: true },
                PhysicsInput { parameter: 1, weight: 100.0, source: PhysicsSource::Angle, reflect: false },
            ],
            outputs: vec![
                PhysicsOutput { parameter: 5, vertex: 1, scale: 2.25, weight: 80.0, source: PhysicsSource::X, reflect: false },
                PhysicsOutput { parameter: 6, vertex: 1, scale: 3.5, weight: 90.0, source: PhysicsSource::Y, reflect: true },
                PhysicsOutput { parameter: 7, vertex: 1, scale: 4.5, weight: 100.0, source: PhysicsSource::Angle, reflect: false },
            ],
            segments: vec![PhysicsSegment { length: 10.0, mobility: 0.9, delay: 0.9, acceleration: 1.2 }],
            normalization: norm,
        },
        PhysicsGroup {
            id: "PhysSecondary".into(), name: "PhysSecondary".into(),
            inputs: vec![PhysicsInput { parameter: 0, weight: 100.0, source: PhysicsSource::Angle, reflect: false }],
            outputs: vec![PhysicsOutput { parameter: 7, vertex: 1, scale: 2.0, weight: 50.0, source: PhysicsSource::Angle, reflect: false }],
            segments: vec![PhysicsSegment { length: 12.0, mobility: 0.85, delay: 0.9, acceleration: 1.1 }],
            normalization: norm,
        },
    ];

    let transform_order = Rig::compute_transform_order(&deformers, &[]).unwrap();
    let rig = Rig {
        canvas: Canvas { width: CANVAS_W as f32, height: CANVAS_H as f32, origin_x: 0.0, origin_y: 0.0, pixels_per_unit: Some(120.0) },
        parameters, deformers, bones: vec![], parts, meshes, surface_slices: vec![], glues,
        render: RenderGroup { part: None, draw_order: 500, channels: vec![], composite: None, children: root_children },
        textures, physics_fps: 60.0, physics_gravity: [0.0, -1.0], physics_wind: [0.0, 0.0], physics,
        clips: vec![], roles: vec![], gui: None, meta: vec![], extensions: Extensions::default(),
        expressions: vec![], hit_areas: vec![], user_data: vec![], poses: vec![], pose_fade_in: 0.5, transform_order,
    };

    let mut handle = Handle::new(Arc::new(Model::new(rig)));
    for (p, &(pw, ph, ref rgba)) in pages.iter().enumerate() {
        assert!(unsafe { p2l_render_texture(&mut handle, p as u32, rgba.as_ptr(), pw, ph) });
    }
    let gpu = unsafe { p2l_gpu_create_software() };
    assert!(!gpu.is_null());
    let page_tex_ids: Vec<u32> = pages
        .iter()
        .map(|&(pw, ph, ref rgba)| unsafe { p2l_gpu_upload_texture(gpu, rgba.as_ptr(), pw, ph, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR) })
        .collect();
    let target = unsafe { p2l_gpu_target_create(gpu) };
    assert!(!target.is_null());

    // Step 60 physics ticks with sinusoidal input so physics actively drives deformers & glues
    unsafe { p2l_physics_reset(&mut handle) };
    for step in 0..60u32 {
        let t = (step as f32) / 60.0;
        unsafe {
            p2l_set_parameter(&mut handle, 0, (t * 7.5).sin());
            p2l_set_parameter(&mut handle, 1, (t * 9.0) % 10.0);
            p2l_update(&mut handle, 1.0 / 60.0);
        }
    }

    let viewports: [(&str, u32, u32, f32, f32, f32); 4] = [
        ("fit", CANVAS_W, CANVAS_H, 1.0, 0.0, 0.0),
        ("zoom_tl", 140, 108, 1.5, -4.0, -4.0),
        ("zoom_mid", 140, 108, 1.5, -60.0, -48.0),
        ("mask_corner", 120, 96, 1.6, -42.0, -44.0),
    ];
    let poses: [(&str, [f32; 5]); 6] = [
        ("rest", [0.0, 0.0, 0.0, 1.0, 0.0]),
        ("zero_iso", [-1.0, 0.0, 0.0, 0.0, 0.0]),
        ("repeat_wrap_pos", [0.499, 12.5, 0.6, 0.8, 0.0]),
        ("step_switch_hi", [0.500, -3.5, 0.6, 0.8, 0.0]),
        ("collapsed_warp", [0.25, 4.0, 0.5, 1.0, 1.0]),
        ("extreme", [1.0, 8.5, 1.0, 1.0, 0.0]),
    ];

    for &(pose_name, vals) in &poses {
        for (pi, &v) in vals.iter().enumerate() {
            unsafe { p2l_set_parameter(&mut handle, pi as u32, v) };
        }
        unsafe { p2l_evaluate(&mut handle) };
        for &(vp_name, w, h, scale, ox, oy) in &viewports {
            let mut cpu = vec![0u8; (w * h * 4) as usize];
            let xf = [scale, 0.0, 0.0, scale, ox, oy];
            assert!(unsafe { p2l_render(&mut handle, cpu.as_mut_ptr(), w, h, xf.as_ptr(), 0) });
            for aa_scale in [1u32, 2u32] {
                if aa_scale == 2 && vp_name != "fit" && vp_name != "mask_corner" {
                    continue;
                }
                let cpu_ref: Vec<u8> = if aa_scale == 1 {
                    cpu.clone()
                } else {
                    let (sw, sh) = (w * aa_scale, h * aa_scale);
                    let mut hi = vec![0u8; (sw * sh * 4) as usize];
                    let sxf = [scale * aa_scale as f32, 0.0, 0.0, scale * aa_scale as f32, ox * aa_scale as f32, oy * aa_scale as f32];
                    assert!(unsafe { p2l_render(&mut handle, hi.as_mut_ptr(), sw, sh, sxf.as_ptr(), 0) });
                    let mut down = vec![0u8; (w * h * 4) as usize];
                    let area = aa_scale * aa_scale;
                    for y in 0..h {
                        for x in 0..w {
                            let mut sum = [0u32; 4];
                            for sy in 0..aa_scale {
                                for sx in 0..aa_scale {
                                    let ho = (((y * aa_scale + sy) * sw + (x * aa_scale + sx)) * 4) as usize;
                                    for c in 0..4 {
                                        sum[c] += hi[ho + c] as u32;
                                    }
                                }
                            }
                            let lo = ((y * w + x) * 4) as usize;
                            for c in 0..4 {
                                down[lo + c] = ((sum[c] + area / 2) / area) as u8;
                            }
                        }
                    }
                    down
                };
                let (mut nt, mut cw, mut ch, mut fmt) = (0u64, 0u32, 0u32, 0i32);
                assert!(unsafe { p2l_gpu_target_ensure(gpu, target, w, h, 0, aa_scale, &mut nt, &mut cw, &mut ch, &mut fmt) });
                assert!(unsafe { p2l_gpu_draw_rig(gpu, target, &handle, page_tex_ids.as_ptr(), page_tex_ids.len() as u32, w, h, scale, ox, oy) });
                let mut got = vec![0u8; (w * h * 4) as usize];
                assert!(unsafe { p2l_gpu_target_read_pixels(gpu, target, w, h, got.as_mut_ptr()) });
                let mut max_diff = 0u8;
                let mut worst = (0u32, 0u32, [0u8; 4], [0u8; 4]);
                for y in 0..h {
                    for x in 0..w {
                        let o = ((y * w + x) * 4) as usize;
                        let c = [cpu_ref[o], cpu_ref[o + 1], cpu_ref[o + 2], cpu_ref[o + 3]];
                        let g = [got[o], got[o + 1], got[o + 2], got[o + 3]];
                        let d = c[0].abs_diff(g[0]).max(c[1].abs_diff(g[1])).max(c[2].abs_diff(g[2])).max(c[3].abs_diff(g[3]));
                        if d > max_diff {
                            max_diff = d;
                            worst = (x, y, c, g);
                        }
                    }
                }
                assert!(
                    max_diff <= 2,
                    "Standard coupled GPU vs CPU mismatch pose={pose_name} vp={vp_name} aa={aa_scale}: max_diff={max_diff} at ({},{}) cpu={:?} gpu={:?}",
                    worst.0, worst.1, worst.2, worst.3
                );
                if vp_name == "fit" && aa_scale == 1 {
                    let go = ((32 * w + 210) * 4) as usize;
                    assert_eq!(got[go + 3], 0, "AddPremultiplied over alpha=0 must keep alpha=0");
                    assert!(got[go] > 80, "AddPremultiplied over alpha=0 must preserve premultiplied RGB glow");
                    let fo = ((72 * w + 172) * 4) as usize;
                    if pose_name == "rest" {
                        assert!(got[fo] > 200 && got[fo + 2] < 80, "Rest must show RED on top");
                    } else if pose_name == "extreme" {
                        assert!(got[fo + 2] > 200 && got[fo] < 80, "Extreme must flip BLUE on top");
                    }
                }
            }
        }
    }

    unsafe {
        p2l_gpu_target_destroy(gpu, target);
        p2l_gpu_destroy(gpu);
    }
}
