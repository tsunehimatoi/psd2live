//! Hardware/software parity and stress tests for the native Vulkan backend.

use super::*;
use crate::gpu::driver_turn::DriverTurn;
use crate::gpu::{
    software::SoftwareBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP,
    CMD_TEXTURE_QUAD, FILTER_BILINEAR, GROUP_FLAG_INVERT_MASK, LEAF_FLAG_HAS_TINT,
    LEAF_FLAG_INVERT_MASK, PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT, QUAD_FLAG_NEAREST_MAG,
};

fn push_leaf(
    words: &mut Vec<u32>,
    mesh_id: u32,
    texture_id: u32,
    blend_mode: u32,
    alpha_mode: u32,
    opacity: f32,
    masks: &[(u32, u32)],
) {
    words.push(CMD_DRAW_LEAF);
    words.push(mesh_id);
    words.push(texture_id);
    words.push(blend_mode);
    words.push(alpha_mode);
    words.push(0);
    words.push(opacity.to_bits());
    words.extend_from_slice(&[1.0f32.to_bits(); 3]);
    words.extend_from_slice(&[0.0f32.to_bits(); 3]);
    words.push(masks.len() as u32);
    for &(mm, mt) in masks {
        words.push(mm);
        words.push(mt);
    }
}

#[test]
fn vulkan_hardware_masks_groups_blends_lines_points_msaa_ssaa_and_software_parity() {
    let _turn = DriverTurn::take();
    let Ok(backend) = VulkanBackend::new(None) else {
        // Gracefully skip only if no Vulkan ICD is installed on the host.
        return;
    };
    assert_eq!(backend.backend_kind(), BACKEND_VULKAN);
    assert!(!backend.adapter_name_cstr().to_bytes().is_empty());

    let mut vk = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    // 16x16 opaque red, mipmapped blue, and asymmetric top-left half-mask.
    let mut red = vec![0u8; 16 * 16 * 4];
    let mut blue = vec![0u8; 16 * 16 * 4];
    let mut mask = vec![0u8; 16 * 16 * 4];
    for y in 0..16usize {
        for x in 0..16usize {
            let i = (y * 16 + x) * 4;
            red[i..i + 4].copy_from_slice(&[220, 40, 60, 255]);
            blue[i..i + 4].copy_from_slice(&[40, 120, 240, 255]);
            // Left half opaque, right half transparent (verifies horizontal & vertical orientation too)
            let a = if x < 8 && y < 12 { 255 } else { 0 };
            mask[i..i + 4].copy_from_slice(&[255, 255, 255, a]);
        }
    }

    let vk_red = vk
        .upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
        .unwrap();
    let vk_blue = vk
        .upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
        .unwrap();
    let vk_mask = vk
        .upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();

    let sw_red = sw
        .upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
        .unwrap();
    let sw_blue = sw
        .upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
        .unwrap();
    let sw_mask = sw
        .upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();

    // Exercise incremental sub-rect update_texture
    let patch = [220u8, 40, 60, 255].repeat(16);
    assert!(vk.update_texture(vk_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
    assert!(sw.update_texture(sw_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
    assert!(vk.backend.set_texture_filtering(vk_blue, FILTER_ANISO_4X));

    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx = [0u32, 2, 1, 1, 2, 3];
    let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
    assert!(vk.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(vk.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

    let mut vk_tgt = vk.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();

    // Test 1x, 4x MSAA, 2x SSAA, and dynamic resize across multiple frames
    let configs = [
        (64u32, 64u32, 0u32, 1u32),
        (64, 64, 4, 1),
        (64, 64, 0, 2),
        (96, 80, 0, 1),
    ];

    for (ci, &(w, h, samples, scale)) in configs.iter().enumerate() {
        let moving_pos = [8.0f32, 8.0, 48.0, 8.0, 8.0, 48.0, 48.0, 48.0];
        assert!(vk.sync_mesh(2, Some(&moving_pos), None, None));
        assert!(sw.sync_mesh(2, Some(&moving_pos), None, None));

        let info = vk
            .backend
            .ensure_target(&mut vk_tgt, w, h, samples, scale)
            .expect("ensure_target failed");
        assert_ne!(info.native_texture, 0);
        let _ = sw
            .backend
            .ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

        let build_cmds = |t_red: u32, t_blue: u32, t_mask: u32| -> Vec<u32> {
            let mut cmds = Vec::new();
            push_leaf(&mut cmds, 1, t_red, 0, 0, 1.0, &[]);
            // Isolated group with Screen blend (10) & Over (0), masked by t_mask
            cmds.push(CMD_BEGIN_GROUP);
            cmds.push(10); // Screen
            cmds.push(0);
            cmds.push(0);
            cmds.push(0.85f32.to_bits());
            cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
            cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
            cmds.push(1);
            cmds.push(1);
            cmds.push(t_mask);
            push_leaf(&mut cmds, 2, t_blue, 0, 0, 1.0, &[]);
            cmds.push(CMD_END_GROUP);
            cmds
        };

        let vk_cmds = build_cmds(vk_red, vk_blue, vk_mask);
        let sw_cmds = build_cmds(sw_red, sw_blue, sw_mask);

        assert!(vk.draw_canvas_scene(
            &mut vk_tgt,
            info.effective_scale,
            w,
            h,
            [1.0, 0.0, 1.0, 0.0],
            &vk_cmds,
        ));
        assert!(sw.draw_canvas_scene(
            &mut sw_tgt,
            info.effective_scale,
            w,
            h,
            [1.0, 0.0, 1.0, 0.0],
            &sw_cmds,
        ));

        let mut vk_px = vec![0u8; (w * h * 4) as usize];
        let mut sw_px = vec![0u8; (w * h * 4) as usize];
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, w, h, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, w, h, &mut sw_px));

        // Sample points:
        // (20, 20): inside masked Screen-blended group
        // (44, 20): outside mask horizontally -> pure red backdrop
        // (2, 2): pure red backdrop corner
        for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2)] {
            let off = (py * (w as usize) + px) * 4;
            for c in 0..4 {
                let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                assert!(
                    diff <= 3,
                    "config {ci} ({w}x{h} s={samples} sc={scale}) pixel ({px},{py}) ch {c} mismatch: vk={:?} sw={:?}",
                    &vk_px[off..off + 4],
                    &sw_px[off..off + 4],
                );
            }
        }
    }

    // Test clipped TextureQuad (stencil write/test)
    let green_patch = [0u8, 255, 0, 255].repeat(4);
    let paint_vk = vk
        .upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_BILINEAR)
        .unwrap();
    assert!(vk.update_texture(paint_vk, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));

    let info = vk.backend.ensure_target(&mut vk_tgt, 32, 32, 0, 1).unwrap();
    let mut quad_cmds = Vec::new();
    quad_cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, paint_vk, QUAD_FLAG_NEAREST_MAG]);
    quad_cmds.push(1.0f32.to_bits());
    for &v in &[0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0] {
        quad_cmds.push(v.to_bits());
    }
    for &v in &[0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0] {
        quad_cmds.push(v.to_bits());
    }
    quad_cmds.push(1);
    for &v in &[12.0f32, 12.0, 15.0, 15.0] {
        quad_cmds.push(v.to_bits());
    }
    assert!(vk.draw_canvas_scene(
        &mut vk_tgt,
        info.effective_scale,
        32,
        32,
        [1.0, 0.0, 1.0, 0.0],
        &quad_cmds,
    ));
    let mut px = vec![0u8; 32 * 32 * 4];
    assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut px));
    let outside = (19 * 32 + 19) * 4;
    assert_eq!(&px[outside..outside + 4], &[0, 0, 0, 0]);
    let clip = (13 * 32 + 13) * 4;
    assert_eq!(&px[clip..clip + 4], &[0, 255, 0, 255]);

    // Test borrowing host-owned VkInstance/VkPhysicalDevice/VkDevice/VkQueue via VulkanInit
    let init = VulkanInit {
        struct_size: std::mem::size_of::<VulkanInit>() as u32,
        graphics_queue_family: vk.backend.queue_family,
        instance: vk.backend.instance as usize as u64,
        physical_device: vk.backend.physical_device as usize as u64,
        device: vk.backend.device as usize as u64,
        graphics_queue: vk.backend.queue as usize as u64,
        get_instance_proc_addr: vk.backend.inst_fns.get_instance_proc_addr as *const c_void,
    };
    {
        let mut borrowed = VulkanBackend::new(Some(&init))
            .expect("VulkanBackend::new(Some(&init)) borrow mode must succeed");
        assert!(!borrowed.owns_device);
        assert!(!borrowed.owns_instance);
        let mut bt = borrowed.create_target().unwrap();
        let binfo = borrowed.ensure_target(&mut bt, 16, 16, 0, 1).unwrap();
        assert_ne!(binfo.native_texture, 0);
        borrowed.destroy_target(bt);
        // Dropping `borrowed` must NOT destroy the host's VkDevice/VkInstance.
    }

    // Host backend must still work cleanly after borrowed backend dropped!
    assert!(vk.draw_canvas_scene(
        &mut vk_tgt,
        info.effective_scale,
        32,
        32,
        [1.0, 0.0, 1.0, 0.0],
        &quad_cmds,
    ));

    vk.backend.destroy_target(vk_tgt);
    sw.backend.destroy_target(sw_tgt);
}

#[test]
fn vulkan_hardware_blends_culling_dynamic_surface_and_multiframe_msaa_composite_parity() {
    let _turn = DriverTurn::take();
    let Ok(backend) = VulkanBackend::new(None) else {
        return;
    };
    let mut vk = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    // 8x8 base/source/gradient textures
    let mut base_px = vec![0u8; 8 * 8 * 4];
    let mut src_px = vec![0u8; 8 * 8 * 4];
    let mut grad_px = vec![0u8; 8 * 8 * 4];
    for y in 0..8usize {
        for x in 0..8usize {
            let i = (y * 8 + x) * 4;
            base_px[i..i + 4].copy_from_slice(&[180, 90, 60, 220]);
            src_px[i..i + 4].copy_from_slice(&[70, 170, 210, 200]);
            grad_px[i..i + 4].copy_from_slice(&[
                (x * 32) as u8,
                (y * 32) as u8,
                200,
                255,
            ]);
        }
    }
    let vk_base = vk
        .upload_texture(Some(&base_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let vk_src = vk
        .upload_texture(Some(&src_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let vk_grad = vk
        .upload_texture(Some(&grad_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
        .unwrap();
    let sw_base = sw
        .upload_texture(Some(&base_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let sw_src = sw
        .upload_texture(Some(&src_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let sw_grad = sw
        .upload_texture(Some(&grad_px), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_BILINEAR)
        .unwrap();

    // CCW quad in screen space (0,0)-(0,32)-(32,0) & (32,0)-(0,32)-(32,32)
    let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx_ccw = [0u32, 2, 1, 1, 2, 3];
    let idx_cw = [0u32, 1, 2, 1, 3, 2];
    assert!(vk.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
    assert!(vk.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));
    assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
    assert!(sw.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));

    let mut vk_tgt = vk.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();
    let _ = vk.backend.ensure_target(&mut vk_tgt, 32, 32, 0, 1).unwrap();
    let _ = sw.backend.ensure_target(&mut sw_tgt, 32, 32, 0, 1).unwrap();

    // 1. Test representative W3C/Cubism color modes + Porter-Duff/conjoint/disjoint alpha modes.
    let blend_cases: &[(u32, u32)] = &[
        (0, 0),
        (1, 0), // CubismAdd
        (2, 0), // CubismMultiply
        (3, 0), // Add
        (5, 0), // Darken
        (6, 0), // Multiply
        (7, 0), // ColorBurn
        (9, 0), // Lighten
        (10, 0), // Screen
        (11, 0), // ColorDodge
        (12, 0), // Overlay
        (13, 0), // SoftLight
        (14, 0), // HardLight
        (15, 0), // LinearLight
        (16, 0), // Color
        (17, 0), // Luminosity
        (0, 1), // SourceIn
        (0, 2), // SourceOut
        (10, 3), // Screen + Conjoint
        (6, 4), // Multiply + Disjoint
    ];
    for &(cm, am) in blend_cases {
        let mut vk_cmds = Vec::new();
        let mut sw_cmds = Vec::new();
        push_leaf(&mut vk_cmds, 1, vk_base, 0, 0, 1.0, &[]);
        push_leaf(&mut vk_cmds, 1, vk_src, cm, am, 0.8, &[]);
        push_leaf(&mut sw_cmds, 1, sw_base, 0, 0, 1.0, &[]);
        push_leaf(&mut sw_cmds, 1, sw_src, cm, am, 0.8, &[]);
        assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &vk_cmds));
        assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &sw_cmds));

        let mut vk_px = vec![0u8; 32 * 32 * 4];
        let mut sw_px = vec![0u8; 32 * 32 * 4];
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
        let off = (16 * 32 + 16) * 4;
        for c in 0..4 {
            let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
            assert!(
                diff <= 3,
                "blend ({cm},{am}) ch {c} mismatch: vk={:?} sw={:?}",
                &vk_px[off..off + 4],
                &sw_px[off..off + 4],
            );
        }
    }

    // 2. Test backface culling parity (both normal sy=+1 and flipped sy=-1).
    for &(tr, mesh_id) in &[
        ([1.0f32, 0.0, 1.0, 0.0], 1u32),
        ([1.0, 0.0, 1.0, 0.0], 2),
        ([1.0, 0.0, -1.0, 32.0], 1),
        ([1.0, 0.0, -1.0, 32.0], 2),
    ] {
        let build_cull = |tid: u32| -> Vec<u32> {
            let mut w = Vec::new();
            w.extend_from_slice(&[CMD_DRAW_LEAF, mesh_id, tid, 0, 0, crate::gpu::LEAF_FLAG_CULL_BACKFACES]);
            w.push(1.0f32.to_bits());
            w.extend_from_slice(&[1.0f32.to_bits(); 3]);
            w.extend_from_slice(&[0.0f32.to_bits(); 3]);
            w.push(0);
            w
        };
        assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 32, 32, tr, &build_cull(vk_base)));
        assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, tr, &build_cull(sw_base)));
        let mut vk_px = vec![0u8; 32 * 32 * 4];
        let mut sw_px = vec![0u8; 32 * 32 * 4];
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
        let off = (16 * 32 + 16) * 4;
        assert_eq!(
            &vk_px[off..off + 4],
            &sw_px[off..off + 4],
            "cull parity mismatch for mesh {mesh_id} tr={tr:?}"
        );
    }

    // 3. Test DynamicSurface homography + flip_y directly via LowOp.
    for flip_y in [false, true] {
        let scratch = FrameScratch::default();
        let inv_h = [1.0 / 32.0, 0.0, 0.0, 0.0, 1.0 / 32.0, 0.0, 0.0, 0.0, 1.0];
        let build_ops = |base_tid: u32, surf_tid: u32| -> Vec<LowOp> {
            vec![
                LowOp::BeginPass {
                    pass: PassTarget::Root,
                    clear_color: Some([0, 0, 32, 32]),
                    clear_stencil: true,
                },
                LowOp::DrawTriangles {
                    source: TriSource::CachedMesh(1),
                    transform: [1.0, 0.0, 1.0, 0.0],
                    texture_id: base_tid,
                    shader: MeshShaderMode::DynamicSurface {
                        surface_tex: surf_tid as u64,
                        homography_inv: inv_h,
                        flip_y,
                    },
                    blend: HwBlend::SourceOver,
                    multiply: [1.0; 3],
                    screen: [0.0; 3],
                    opacity: 1.0,
                    mask: MaskSampling::None,
                    cull: CullMode::None,
                    nearest_mag: false,
                    stencil: StencilMode::Disabled,
                    color_write: true,
                    scissor: [0, 0, 32, 32],
                },
            ]
        };
        assert!(vk.backend.execute_frame(&mut vk_tgt, 32, 32, &scratch, &build_ops(vk_base, vk_grad)));
        assert!(sw.backend.execute_frame(&mut sw_tgt, 32, 32, &scratch, &build_ops(sw_base, sw_grad)));
        let mut vk_px = vec![0u8; 32 * 32 * 4];
        let mut sw_px = vec![0u8; 32 * 32 * 4];
        assert!(vk.backend.read_target_pixels(&mut vk_tgt, 32, 32, &mut vk_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
        for &(px, py) in &[(4usize, 4usize), (26, 26), (4, 26)] {
            let off = (py * 32 + px) * 4;
            for c in 0..4 {
                let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                assert!(
                    diff <= 4,
                    "DynamicSurface flip_y={flip_y} ({px},{py}) ch {c} mismatch: vk={:?} sw={:?}",
                    &vk_px[off..off + 4],
                    &sw_px[off..off + 4],
                );
            }
        }
    }

    // 4. Multi-frame non-64-aligned MSAA CompositeLayer stress (190x150 -> 113x97, 36 frames).
    let big_pos = [-10.0f32, -10.0, 220.0, -10.0, -10.0, 220.0, 220.0, 220.0];
    assert!(vk.sync_mesh(3, Some(&big_pos), Some(&uvs), Some(&idx_ccw)));
    assert!(sw.sync_mesh(3, Some(&big_pos), Some(&uvs), Some(&idx_ccw)));
    let mut vk_large = vk.backend.create_target().unwrap();
    let mut vk_small = vk.backend.create_target().unwrap();
    let mut sw_small = sw.backend.create_target().unwrap();
    let _ = vk.backend.ensure_target(&mut vk_large, 190, 150, 4, 1).unwrap();
    let info_s = vk.backend.ensure_target(&mut vk_small, 113, 97, 4, 1).unwrap();
    let _ = sw.backend.ensure_target(&mut sw_small, 113, 97, 0, info_s.effective_scale).unwrap();

    let build_msaa_cmds = |t_base: u32, t_src: u32| -> Vec<u32> {
        let mut c = Vec::new();
        push_leaf(&mut c, 3, t_base, 0, 0, 1.0, &[]);
        c.push(CMD_BEGIN_GROUP);
        c.push(10); // Screen
        c.push(0);
        c.push(0);
        c.push(0.75f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.push(0);
        push_leaf(&mut c, 3, t_src, 0, 0, 1.0, &[]);
        c.push(CMD_END_GROUP);
        c
    };
    let vk_mcmds = build_msaa_cmds(vk_base, vk_src);
    let sw_mcmds = build_msaa_cmds(sw_base, sw_src);
    assert!(vk.draw_canvas_scene(&mut vk_large, 1, 190, 150, [1.0, 0.0, 1.0, 0.0], &vk_mcmds));
    for _ in 0..36 {
        assert!(vk.draw_canvas_scene(&mut vk_small, 1, 113, 97, [1.0, 0.0, 1.0, 0.0], &vk_mcmds));
    }
    assert!(sw.draw_canvas_scene(&mut sw_small, 1, 113, 97, [1.0, 0.0, 1.0, 0.0], &sw_mcmds));
    let mut vk_px = vec![0u8; 113 * 97 * 4];
    let mut sw_px = vec![0u8; 113 * 97 * 4];
    assert!(vk.backend.read_target_pixels(&mut vk_small, 113, 97, &mut vk_px));
    assert!(sw.backend.read_target_pixels(&mut sw_small, 113, 97, &mut sw_px));
    let off = (48 * 113 + 56) * 4;
    for c in 0..4 {
        let diff = (vk_px[off + c] as i32 - sw_px[off + c] as i32).abs();
        assert!(
            diff <= 3,
            "MSAA CompositeLayer 113x97 ch {c} mismatch: vk={:?} sw={:?}",
            &vk_px[off..off + 4],
            &sw_px[off..off + 4],
        );
    }

    vk.backend.destroy_target(vk_large);
    vk.backend.destroy_target(vk_small);
    sw.backend.destroy_target(sw_small);
    vk.backend.destroy_target(vk_tgt);
    sw.backend.destroy_target(sw_tgt);
}

#[test]
fn vulkan_init_validation_rejects_bad_struct_size_and_partial_handles() {
    let too_small = VulkanInit {
        struct_size: 4,
        graphics_queue_family: 0,
        instance: 0,
        physical_device: 0,
        device: 0,
        graphics_queue: 0,
        get_instance_proc_addr: ptr::null(),
    };
    assert!(VulkanBackend::new(Some(&too_small)).is_err());

    // Partial borrow handles must return Err instead of silently falling back to standalone.
    let partials = [
        VulkanInit {
            struct_size: std::mem::size_of::<VulkanInit>() as u32,
            graphics_queue_family: 0,
            instance: 1,
            physical_device: 0,
            device: 0,
            graphics_queue: 0,
            get_instance_proc_addr: ptr::null(),
        },
        VulkanInit {
            struct_size: std::mem::size_of::<VulkanInit>() as u32,
            graphics_queue_family: 0,
            instance: 0,
            physical_device: 1,
            device: 2,
            graphics_queue: 3,
            get_instance_proc_addr: ptr::null(),
        },
        VulkanInit {
            struct_size: std::mem::size_of::<VulkanInit>() as u32,
            graphics_queue_family: 0,
            instance: 1,
            physical_device: 2,
            device: 3,
            graphics_queue: 0,
            get_instance_proc_addr: ptr::null(),
        },
    ];
    for init in &partials {
        assert!(
            VulkanBackend::new(Some(init)).is_err(),
            "Partial VulkanInit handles must fail: {init:?}"
        );
    }
}

#[test]
fn vulkan_hardware_inverted_masks_polyline_nested_groups_and_tint_parity() {
    let _turn = DriverTurn::take();
    let Ok(backend) = VulkanBackend::new(None) else {
        return;
    };
    let mut vk = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    // Solid red, green, blue, and left-half mask (x < 8 opaque, x >= 8 transparent).
    let mut red = vec![0u8; 16 * 16 * 4];
    let mut green = vec![0u8; 16 * 16 * 4];
    let mut blue = vec![0u8; 16 * 16 * 4];
    let mut mask = vec![0u8; 16 * 16 * 4];
    for y in 0..16usize {
        for x in 0..16usize {
            let i = (y * 16 + x) * 4;
            red[i..i + 4].copy_from_slice(&[200, 40, 40, 255]);
            green[i..i + 4].copy_from_slice(&[40, 200, 60, 220]);
            blue[i..i + 4].copy_from_slice(&[40, 80, 220, 200]);
            let a = if x < 8 { 255 } else { 0 };
            mask[i..i + 4].copy_from_slice(&[255, 255, 255, a]);
        }
    }
    let vk_red = vk.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let vk_green = vk.upload_texture(Some(&green), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let vk_blue = vk.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let vk_mask = vk.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

    let sw_red = sw.upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let sw_green = sw.upload_texture(Some(&green), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let sw_blue = sw.upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let sw_mask = sw.upload_texture(Some(&mask), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

    let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
    let inner_pos = [8.0f32, 8.0, 56.0, 8.0, 8.0, 56.0, 56.0, 56.0];
    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx = [0u32, 2, 1, 1, 2, 3];
    assert!(vk.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(vk.sync_mesh(2, Some(&inner_pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(2, Some(&inner_pos), Some(&uvs), Some(&idx)));

    let mut vk_tgt = vk.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();
    let _ = vk.backend.ensure_target(&mut vk_tgt, 64, 64, 0, 1).unwrap();
    let _ = sw.backend.ensure_target(&mut sw_tgt, 64, 64, 0, 1).unwrap();

    // 1. Inverted masks (LEAF_FLAG_INVERT_MASK & GROUP_FLAG_INVERT_MASK) + LEAF_FLAG_HAS_TINT
    let build_inv_and_tint = |t_r: u32, t_g: u32, t_b: u32, t_m: u32| -> Vec<u32> {
        let mut c = Vec::new();
        // Base red quad with tint wash (LEAF_FLAG_HAS_TINT)
        c.extend_from_slice(&[CMD_DRAW_LEAF, 1, t_r, 0, 0, LEAF_FLAG_HAS_TINT]);
        c.push(1.0f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        // Premultiplied tint wash RGBA
        for f in [0.1f32, 0.2, 0.3, 0.35] {
            c.push(f.to_bits());
        }
        c.push(0); // no masks

        // Leaf with LEAF_FLAG_INVERT_MASK: drawn ONLY on right half (x >= 32)
        c.extend_from_slice(&[CMD_DRAW_LEAF, 1, t_g, 0, 0, LEAF_FLAG_INVERT_MASK]);
        c.push(0.8f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.push(1);
        c.push(1);
        c.push(t_m);

        // Isolated group with GROUP_FLAG_INVERT_MASK + Screen blend (10): drawn ONLY on right half
        c.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, GROUP_FLAG_INVERT_MASK]);
        c.push(0.75f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.push(1);
        c.push(1);
        c.push(t_m);
        push_leaf(&mut c, 2, t_b, 0, 0, 1.0, &[]);
        c.push(CMD_END_GROUP);
        c
    };
    assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_inv_and_tint(vk_red, vk_green, vk_blue, vk_mask)));
    assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_inv_and_tint(sw_red, sw_green, sw_blue, sw_mask)));

    let mut vk_px = vec![0u8; 64 * 64 * 4];
    let mut sw_px = vec![0u8; 64 * 64 * 4];
    assert!(vk.backend.read_target_pixels(&mut vk_tgt, 64, 64, &mut vk_px));
    assert!(sw.backend.read_target_pixels(&mut sw_tgt, 64, 64, &mut sw_px));

    // Left half (16, 32): masked out -> tinted red only; Right half (48, 32): green + blue screen group
    let left_off = (32 * 64 + 16) * 4;
    let right_off = (32 * 64 + 48) * 4;
    assert_ne!(&vk_px[left_off..left_off + 4], &vk_px[right_off..right_off + 4]);
    for &(px, py) in &[(16usize, 32usize), (48, 32), (4, 4), (60, 4)] {
        let off = (py * 64 + px) * 4;
        for ch in 0..4 {
            let diff = (vk_px[off + ch] as i32 - sw_px[off + ch] as i32).abs();
            assert!(
                diff <= 3,
                "inv-mask/tint pixel ({px},{py}) ch {ch} mismatch: vk={:?} sw={:?}",
                &vk_px[off..off + 4],
                &sw_px[off..off + 4],
            );
        }
    }

    // 2. Nested isolated groups: PassTarget::Layer(1) -> PassTarget::Layer(0) -> Root
    let build_nested = |t_r: u32, t_g: u32, t_b: u32| -> Vec<u32> {
        let mut c = Vec::new();
        push_leaf(&mut c, 1, t_r, 0, 0, 1.0, &[]);
        // Outer group -> Layer(0), Screen blend (10)
        c.extend_from_slice(&[CMD_BEGIN_GROUP, 10, 0, 0]);
        c.push(0.9f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.push(0);
        push_leaf(&mut c, 1, t_g, 0, 0, 0.7, &[]);
        // Inner group -> Layer(1), Multiply blend (6) composited into Layer(0)
        c.extend_from_slice(&[CMD_BEGIN_GROUP, 6, 0, 0]);
        c.push(0.8f32.to_bits());
        c.extend_from_slice(&[1.0f32.to_bits(); 3]);
        c.extend_from_slice(&[0.0f32.to_bits(); 3]);
        c.push(0);
        push_leaf(&mut c, 2, t_b, 0, 0, 1.0, &[]);
        c.push(CMD_END_GROUP);
        c.push(CMD_END_GROUP);
        c
    };
    assert!(vk.draw_canvas_scene(&mut vk_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_nested(vk_red, vk_green, vk_blue)));
    assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &build_nested(sw_red, sw_green, sw_blue)));
    assert!(vk.backend.read_target_pixels(&mut vk_tgt, 64, 64, &mut vk_px));
    assert!(sw.backend.read_target_pixels(&mut sw_tgt, 64, 64, &mut sw_px));
    assert!(vk.backend.layers.len() >= 2, "Nested isolated groups must allocate Layer(0) and Layer(1)");
    for &(px, py) in &[(4usize, 4usize), (32, 32), (50, 50)] {
        let off = (py * 64 + px) * 4;
        for ch in 0..4 {
            let diff = (vk_px[off + ch] as i32 - sw_px[off + ch] as i32).abs();
            assert!(
                diff <= 3,
                "nested group pixel ({px},{py}) ch {ch} mismatch: vk={:?} sw={:?}",
                &vk_px[off..off + 4],
                &sw_px[off..off + 4],
            );
        }
    }

    vk.backend.destroy_target(vk_tgt);
    sw.backend.destroy_target(sw_tgt);
}

#[test]
fn vulkan_hardware_notify_target_state_partial_clear_empty_ops_and_bounds() {
    let _turn = DriverTurn::take();
    let Ok(mut backend) = VulkanBackend::new(None) else {
        return;
    };
    let mut tgt = backend.create_target().unwrap();
    let _ = backend.ensure_target(&mut tgt, 32, 32, 0, 1).unwrap();

    // Overflow checks in ensure_target and update_texture
    assert!(backend.ensure_target(&mut tgt, u32::MAX, 32, 0, 1).is_none());
    let white = [255u8; 4 * 4 * 4];
    let tex = backend
        .upload_texture(&[MipLevel { width: 4, height: 4, bgra_premul: &white }], FILTER_NEAREST)
        .unwrap();
    assert!(!backend.update_texture(tex, u32::MAX, 0, 2, 2, &white));
    assert!(!backend.update_texture(tex, 0, u32::MAX, 2, 2, &white));

    // 1. notify_target_state validation: reject illegal layouts (PREINITIALIZED=8, depth/stencil=3,4, bogus)
    backend.notify_target_state(&mut tgt, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    for illegal in [3u32, 4, 8, 9, 123456] {
        backend.notify_target_state(&mut tgt, illegal);
        assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    }

    // Valid PRESENT_SRC_KHR handoff
    backend.notify_target_state(&mut tgt, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
    assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
    assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);

    // UNDEFINED must set resolve_img.layout=UNDEFINED while keeping external_layout valid
    backend.notify_target_state(&mut tgt, VK_IMAGE_LAYOUT_UNDEFINED);
    assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_UNDEFINED);
    assert_eq!(tgt.external_layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);

    // Execute empty ops on fresh/UNDEFINED target: must clear to transparent black and transition to external_layout
    let scratch = FrameScratch::default();
    assert!(backend.execute_frame(&mut tgt, 32, 32, &scratch, &[]));
    assert_eq!(tgt.resolve_img.layout, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
    let mut px = vec![0xAAu8; 32 * 32 * 4];
    assert!(backend.read_target_pixels(&mut tgt, 32, 32, &mut px));
    assert!(px.iter().all(|&b| b == 0), "empty ops on UNDEFINED target must read transparent black");

    // Partial sub-rect clear on fresh 4x MSAA target must initialize outside pixels to transparent black
    let mut msaa_tgt = backend.create_target().unwrap();
    let _ = backend.ensure_target(&mut msaa_tgt, 32, 32, 4, 1).unwrap();
    let ops = [LowOp::BeginPass {
        pass: PassTarget::Root,
        clear_color: Some([8, 8, 16, 16]),
        clear_stencil: true,
    }];
    assert!(backend.execute_frame(&mut msaa_tgt, 32, 32, &scratch, &ops));
    px.fill(0xAA);
    assert!(backend.read_target_pixels(&mut msaa_tgt, 32, 32, &mut px));
    assert!(px.iter().all(|&b| b == 0), "partial clear on fresh MSAA target must not expose uninitialized VRAM");

    // Empty ops on fresh 4x MSAA and 2x SSAA targets must not resolve/downsample garbage
    let mut msaa_empty = backend.create_target().unwrap();
    let _ = backend.ensure_target(&mut msaa_empty, 32, 32, 4, 1).unwrap();
    assert!(backend.execute_frame(&mut msaa_empty, 32, 32, &scratch, &[]));
    px.fill(0xAA);
    assert!(backend.read_target_pixels(&mut msaa_empty, 32, 32, &mut px));
    assert!(px.iter().all(|&b| b == 0), "empty ops on fresh MSAA target must read transparent black");

    let mut ssaa_empty = backend.create_target().unwrap();
    let _ = backend.ensure_target(&mut ssaa_empty, 32, 32, 0, 2).unwrap();
    assert!(backend.execute_frame(&mut ssaa_empty, 32, 32, &scratch, &[]));
    px.fill(0xAA);
    assert!(backend.read_target_pixels(&mut ssaa_empty, 32, 32, &mut px));
    assert!(px.iter().all(|&b| b == 0), "empty ops on fresh SSAA target must read transparent black");

    // device_lost latching fails fast
    backend.device_lost = true;
    assert!(!backend.execute_frame(&mut tgt, 32, 32, &scratch, &[]));
    assert!(!backend.read_target_pixels(&mut tgt, 32, 32, &mut px));
    backend.device_lost = false;

    backend.free_texture(tex);
    backend.destroy_target(tgt);
    backend.destroy_target(msaa_tgt);
    backend.destroy_target(msaa_empty);
    backend.destroy_target(ssaa_empty);
}

#[test]
fn vulkan_hardware_inflight_free_and_host_slab_allocator_stress() {
    let _turn = DriverTurn::take();
    let Ok(backend) = VulkanBackend::new(None) else {
        return;
    };
    let mut vk = GpuEngine::new(backend);
    let mut tgt = vk.backend.create_target().unwrap();
    let _ = vk.backend.ensure_target(&mut tgt, 64, 64, 0, 1).unwrap();

    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx = [0u32, 2, 1, 1, 2, 3];
    let tex_pixels = [200u8, 100, 50, 255].repeat(16 * 16);

    // 1. Free textures and meshes immediately while uploads & frames are in flight across 8 frames.
    for frame in 0..8u32 {
        let tid = vk
            .upload_texture(Some(&tex_pixels), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        // Also upload a texture and immediately free it while upload is still pending!
        let orphan_tid = vk
            .upload_texture(Some(&tex_pixels), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        vk.backend.free_texture(orphan_tid);

        let mid = 100 + frame;
        let shift = (frame as f32) * 2.0;
        let pos = [shift, 0.0, 32.0 + shift, 0.0, shift, 32.0, 32.0 + shift, 32.0];
        assert!(vk.sync_mesh(mid, Some(&pos), Some(&uvs), Some(&idx)));

        let mut cmds = Vec::new();
        push_leaf(&mut cmds, mid, tid, 0, 0, 1.0, &[]);
        assert!(vk.draw_canvas_scene(&mut tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &cmds));

        // Immediately free both texture and mesh while frame is still in flight on GPU!
        vk.backend.free_texture(tid);
        vk.free_mesh(mid);
    }

    // 2. Stress test 500 deformed meshes across 6 frames in flight: host slab allocator must keep
    //    VkDeviceMemory allocations tiny (well below Vulkan's 4096 maxMemoryAllocationCount limit).
    let mesh_count = 500u32;
    let base_tex = vk
        .upload_texture(Some(&tex_pixels), 16, 16, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let init_pos = [0.0f32, 0.0, 8.0, 0.0, 0.0, 8.0, 8.0, 8.0];
    for id in 1..=mesh_count {
        assert!(vk.sync_mesh(id, Some(&init_pos), Some(&uvs), Some(&idx)));
    }
    let mut cmds = Vec::with_capacity(mesh_count as usize * 16);
    for id in 1..=mesh_count {
        push_leaf(&mut cmds, id, base_tex, 0, 0, 1.0, &[]);
    }
    for frame in 0..6u32 {
        let dx = (frame as f32) * 0.5;
        for id in 1..=mesh_count {
            let p = [dx, 0.0, 8.0 + dx, 0.0, dx, 8.0, 8.0 + dx, 8.0];
            assert!(vk.sync_mesh(id, Some(&p), None, None));
        }
        assert!(vk.draw_canvas_scene(&mut tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &cmds));
    }

    let slab_count = vk.backend.host_slabs.active_slab_count();
    assert!(
        slab_count <= 4,
        "HostSlabPool used {slab_count} VkDeviceMemory slabs for 500 deformed meshes across 6 frames (expected <= 4)"
    );

    let mut px = vec![0u8; 64 * 64 * 4];
    assert!(vk.backend.read_target_pixels(&mut tgt, 64, 64, &mut px));
    let off = (4 * 64 + 4) * 4;
    assert_eq!(&px[off..off + 4], &[200, 100, 50, 255]);

    for id in 1..=mesh_count {
        vk.free_mesh(id);
    }
    vk.backend.free_texture(base_tex);
    vk.backend.destroy_target(tgt);
}
