//! Unit and software-parity tests for the native Direct3D 11 GPU backend.

use super::sys::*;
use super::*;
use crate::gpu::{
    software::SoftwareBackend, CullMode, FrameScratch, GpuBackend, GpuEngine, HwBlend, LowOp,
    MaskSampling, MeshShaderMode, PassTarget, StencilMode, TriSource, BACKEND_D3D11,
    CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP, CMD_TEXTURE_QUAD, FILTER_ANISO_4X,
    FILTER_NEAREST, FILTER_TRILINEAR, LEAF_FLAG_CULL_BACKFACES, LEAF_FLAG_INVERT_MASK,
    PIXEL_RGBA8_PREMUL, PIXEL_RGBA8_STRAIGHT, QUAD_FLAG_NEAREST_MAG,
};
use std::ffi::{c_void, CStr};
use std::ptr;

fn push_leaf(
    words: &mut Vec<u32>,
    mesh_id: u32,
    texture_id: u32,
    blend_mode: u32,
    flags: u32,
    opacity: f32,
    masks: &[(u32, u32)],
) {
    words.push(CMD_DRAW_LEAF);
    words.push(mesh_id);
    words.push(texture_id);
    words.push(blend_mode);
    words.push(0); // alpha_mode = Over
    words.push(flags);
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
fn d3d11_standalone_masks_groups_lines_points_msaa_ssaa_and_software_parity() {
    let backend = D3d11Backend::new(0, 0).expect("standalone D3d11Backend::new(0, 0) must work");
    assert_eq!(backend.backend_kind(), BACKEND_D3D11);
    assert!(
        !backend.adapter_name_cstr().to_bytes().is_empty(),
        "adapter name must be non-empty"
    );
    assert_eq!(unsafe { backend.device_removed_reason() }, 0);

    let mut d3d = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    let mut red = vec![0u8; 16 * 16 * 4];
    let mut blue = vec![0u8; 16 * 16 * 4];
    let mut mask = vec![0u8; 16 * 16 * 4];
    for i in 0..(16 * 16) {
        red[i * 4..i * 4 + 4].copy_from_slice(&[220, 40, 60, 255]);
        blue[i * 4..i * 4 + 4].copy_from_slice(&[40, 120, 240, 255]);
        let x = i % 16;
        let a = if x < 8 { 255 } else { 0 };
        mask[i * 4..i * 4 + 4].copy_from_slice(&[255, 255, 255, a]);
    }

    let d3d_red = d3d
        .upload_texture(Some(&red), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
        .unwrap();
    let d3d_blue = d3d
        .upload_texture(Some(&blue), 16, 16, PIXEL_RGBA8_STRAIGHT, true, FILTER_TRILINEAR)
        .unwrap();
    let d3d_mask = d3d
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

    // Sub-rect texture update
    let patch = [220u8, 40, 60, 255].repeat(16);
    assert!(d3d.update_texture(d3d_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
    assert!(sw.update_texture(sw_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
    assert!(d3d.backend.set_texture_filtering(d3d_red, FILTER_ANISO_4X));

    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx = [0u32, 2, 1, 1, 2, 3];
    let full_pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
    assert!(d3d.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(d3d.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(1, Some(&full_pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(2, Some(&full_pos), Some(&uvs), Some(&idx)));

    let mut d3d_tgt = d3d.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();

    let configs = [(64u32, 64u32, 0u32, 1u32), (64, 64, 4, 1), (64, 64, 0, 2), (96, 80, 0, 1)];
    for (step, &(w, h, samples, scale)) in configs.iter().enumerate() {
        let dx = (step * 2) as f32;
        let moving_pos = [
            8.0 + dx,
            8.0,
            48.0 + dx,
            8.0,
            8.0 + dx,
            48.0,
            48.0 + dx,
            48.0,
        ];
        assert!(d3d.sync_mesh(2, Some(&moving_pos), None, None));
        assert!(sw.sync_mesh(2, Some(&moving_pos), None, None));

        let info = d3d
            .backend
            .ensure_target(&mut d3d_tgt, w, h, samples, scale)
            .expect("ensure_target failed");
        assert_ne!(info.native_texture, 0);
        assert_eq!(info.native_format, DXGI_FORMAT_B8G8R8A8_UNORM as i32);
        let _ = sw
            .backend
            .ensure_target(&mut sw_tgt, w, h, 0, info.effective_scale);

        let build_cmds = |t_red: u32, t_blue: u32, t_mask: u32| {
            let mut cmds = Vec::new();
            push_leaf(&mut cmds, 1, t_red, 0, 0, 1.0, &[]);
            cmds.push(CMD_BEGIN_GROUP);
            cmds.push(10); // Screen blend (isolated offscreen composite pass)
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

        let d3d_cmds = build_cmds(d3d_red, d3d_blue, d3d_mask);
        let sw_cmds = build_cmds(sw_red, sw_blue, sw_mask);
        assert!(d3d.draw_canvas_scene(
            &mut d3d_tgt,
            info.effective_scale,
            w,
            h,
            [1.0, 0.0, 1.0, 0.0],
            &d3d_cmds,
        ));
        assert!(sw.draw_canvas_scene(
            &mut sw_tgt,
            info.effective_scale,
            w,
            h,
            [1.0, 0.0, 1.0, 0.0],
            &sw_cmds,
        ));

        let mut d3d_px = vec![0u8; (w * h * 4) as usize];
        let mut sw_px = vec![0u8; (w * h * 4) as usize];
        assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, w, h, &mut d3d_px));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, w, h, &mut sw_px));

        // Check masked inside-left (20, 20), masked-out right (44, 20), backdrop (2, 2).
        for &(px, py) in &[(20usize, 20usize), (44, 20), (2, 2)] {
            let off = (py * (w as usize) + px) * 4;
            for c in 0..4 {
                let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
                assert!(
                    diff <= 3,
                    "step {step} ({w}x{h} s={samples} sc={scale}) pixel ({px},{py}) ch {c} mismatch: d3d11={} sw={}",
                    d3d_px[off + c],
                    sw_px[off + c]
                );
            }
        }
    }

    // Exercise clipped TextureQuad (stencil write/test)
    let green_patch = [0u8, 255, 0, 255].repeat(4);
    let d3d_paint = d3d
        .upload_texture(None, 4, 4, PIXEL_RGBA8_PREMUL, false, FILTER_NEAREST)
        .unwrap();
    assert!(d3d.update_texture(d3d_paint, 0, 0, 2, 2, &green_patch, PIXEL_RGBA8_PREMUL));
    let info = d3d.backend.ensure_target(&mut d3d_tgt, 32, 32, 0, 1).unwrap();
    let mut quad_cmds = Vec::new();
    quad_cmds.extend_from_slice(&[CMD_TEXTURE_QUAD, d3d_paint, QUAD_FLAG_NEAREST_MAG]);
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
    assert!(d3d.draw_canvas_scene(
        &mut d3d_tgt,
        info.effective_scale,
        32,
        32,
        [1.0, 0.0, 1.0, 0.0],
        &quad_cmds,
    ));
    let mut ov_px = vec![0u8; 32 * 32 * 4];
    assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut ov_px));
    let outside_px = (19 * 32 + 19) * 4;
    assert_eq!(&ov_px[outside_px..outside_px + 4], &[0, 0, 0, 0]);
    let clip_px = (13 * 32 + 13) * 4;
    assert_eq!(&ov_px[clip_px..clip_px + 4], &[0, 255, 0, 255]);

    d3d.free_mesh(1);
    d3d.free_mesh(2);
    d3d.backend.free_texture(d3d_red);
    d3d.backend.free_texture(d3d_blue);
    d3d.backend.free_texture(d3d_mask);
    d3d.backend.free_texture(d3d_paint);
    d3d.backend.destroy_target(d3d_tgt);
    sw.backend.destroy_target(sw_tgt);
    assert_eq!(unsafe { d3d.backend.device_removed_reason() }, 0);
}

#[test]
fn d3d11_shared_host_device_zero_copy_srv_and_msaa_composite() {
    unsafe {
        let (device, context) =
            create_standalone_d3d11_device().expect("create host D3D11 device");

        // Also verify device-only path (`context == 0`) succeeds cleanly.
        let dev_only = D3d11Backend::new(device as u64, 0)
            .expect("D3d11Backend::new(device, 0) must acquire immediate context");
        drop(dev_only);

        let backend = D3d11Backend::new(device as u64, context as u64)
            .expect("D3d11Backend::new(device, context) must share host COM pointers");
        let mut d3d = GpuEngine::new(backend);
        let mut sw = GpuEngine::new(SoftwareBackend::new());

        let red = [200u8, 50, 70, 255].repeat(64);
        let blue = [50u8, 140, 230, 255].repeat(64);
        let d3d_red = d3d
            .upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
            .unwrap();
        let d3d_blue = d3d
            .upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
            .unwrap();
        let sw_red = sw
            .upload_texture(Some(&red), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
            .unwrap();
        let sw_blue = sw
            .upload_texture(Some(&blue), 8, 8, PIXEL_RGBA8_STRAIGHT, false, FILTER_TRILINEAR)
            .unwrap();

        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        let pos = [-10.0f32, -10.0, 220.0, -10.0, -10.0, 220.0, 220.0, 220.0];
        assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
        assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

        let mut d3d_large = d3d.backend.create_target().unwrap();
        let mut d3d_small = d3d.backend.create_target().unwrap();
        let mut sw_small = sw.backend.create_target().unwrap();

        let _ = d3d.backend.ensure_target(&mut d3d_large, 190, 150, 4, 1).unwrap();
        let build_cmds = |t_red: u32, t_blue: u32| {
            let mut cmds = Vec::new();
            push_leaf(&mut cmds, 1, t_red, 0, 0, 1.0, &[]);
            cmds.push(CMD_BEGIN_GROUP);
            cmds.push(10); // Screen
            cmds.push(0);
            cmds.push(0);
            cmds.push(0.75f32.to_bits());
            cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
            cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
            cmds.push(0);
            push_leaf(&mut cmds, 1, t_blue, 0, 0, 1.0, &[]);
            cmds.push(CMD_END_GROUP);
            cmds
        };
        let cmds = build_cmds(d3d_red, d3d_blue);
        assert!(d3d.draw_canvas_scene(
            &mut d3d_large,
            1,
            190,
            150,
            [1.0, 0.0, 1.0, 0.0],
            &cmds,
        ));

        let info = d3d.backend.ensure_target(&mut d3d_small, 113, 97, 4, 1).unwrap();
        assert_ne!(info.native_texture, 0);
        assert_eq!(info.native_format, DXGI_FORMAT_B8G8R8A8_UNORM as i32);

        // Verify zero-copy host compositing: the host `device` can directly create an SRV
        // on the returned `ID3D11Texture2D*` without any copy!
        let create_srv: unsafe extern "system" fn(
            *mut c_void,
            *mut c_void,
            *const c_void,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 7));
        let mut host_srv: *mut c_void = ptr::null_mut();
        let hr = create_srv(device, info.native_texture as *mut c_void, ptr::null(), &mut host_srv);
        assert!(hr >= 0 && !host_srv.is_null(), "host CreateShaderResourceView failed: 0x{:08x}", hr as u32);
        com_release(host_srv);

        let _ = sw.backend.ensure_target(&mut sw_small, 113, 97, 0, info.effective_scale);
        assert!(d3d.draw_canvas_scene(
            &mut d3d_small,
            info.effective_scale,
            113,
            97,
            [1.0, 0.0, 1.0, 0.0],
            &cmds,
        ));
        let sw_cmds = build_cmds(sw_red, sw_blue);
        assert!(sw.draw_canvas_scene(
            &mut sw_small,
            1,
            113,
            97,
            [1.0, 0.0, 1.0, 0.0],
            &sw_cmds,
        ));

        let mut d3d_px = vec![0u8; 113 * 97 * 4];
        let mut sw_px = vec![0u8; 113 * 97 * 4];
        assert!(d3d.backend.read_target_pixels(&mut d3d_small, 113, 97, &mut d3d_px));
        assert!(sw.backend.read_target_pixels(&mut sw_small, 113, 97, &mut sw_px));
        let off = (48 * 113 + 56) * 4;
        for c in 0..4 {
            let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
            assert!(
                diff <= 3,
                "shared MSAA CompositeLayer mismatch ch {c}: d3d11={} sw={}",
                d3d_px[off + c],
                sw_px[off + c]
            );
        }

        d3d.backend.destroy_target(d3d_large);
        d3d.backend.destroy_target(d3d_small);
        sw.backend.destroy_target(sw_small);
        drop(d3d);
        com_release(context);
        com_release(device);
    }
}

#[test]
fn d3d11_w3c_blends_and_inverted_mask_match_software() {
    let backend = D3d11Backend::new(0, 0).expect("D3d11Backend::new(0, 0)");
    let mut d3d = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    let dst_px = [180u8, 110, 60, 210].repeat(16);
    let src_px = [70u8, 190, 230, 180].repeat(16);
    let mask_px = [255u8, 255, 255, 160].repeat(16);

    let d3d_dst = d3d
        .upload_texture(Some(&dst_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let d3d_src = d3d
        .upload_texture(Some(&src_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let d3d_mask = d3d
        .upload_texture(Some(&mask_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let sw_dst = sw
        .upload_texture(Some(&dst_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let sw_src = sw
        .upload_texture(Some(&src_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let sw_mask = sw
        .upload_texture(Some(&mask_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();

    let pos = [0.0f32, 0.0, 16.0, 0.0, 0.0, 16.0, 16.0, 16.0];
    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx = [0u32, 2, 1, 1, 2, 3];
    assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

    let mut d3d_tgt = d3d.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();
    let _ = d3d.backend.ensure_target(&mut d3d_tgt, 16, 16, 0, 1).unwrap();
    let _ = sw.backend.ensure_target(&mut sw_tgt, 16, 16, 0, 1).unwrap();

    let mut d3d_out = vec![0u8; 16 * 16 * 4];
    let mut sw_out = vec![0u8; 16 * 16 * 4];

    for &(color_mode, alpha_mode) in &[
        (0u32, 0u32),
        (1, 0),
        (2, 0),
        (5, 0),
        (6, 0),
        (7, 0),
        (10, 0),
        (12, 0),
        (13, 0),
        (14, 0),
        (16, 0),
        (17, 0),
        (6, 1),
        (10, 2),
        (12, 3),
        (14, 4),
    ] {
        let build = |td: u32, ts: u32, tm: u32| {
            let mut cmds = Vec::new();
            push_leaf(&mut cmds, 1, td, 0, 0, 1.0, &[]);
            cmds.push(CMD_BEGIN_GROUP);
            cmds.push(color_mode);
            cmds.push(alpha_mode);
            cmds.push(0);
            cmds.push(0.9f32.to_bits());
            cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
            cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
            cmds.push(0);
            push_leaf(&mut cmds, 1, ts, 0, LEAF_FLAG_INVERT_MASK, 1.0, &[(1, tm)]);
            cmds.push(CMD_END_GROUP);
            cmds
        };
        let d_cmds = build(d3d_dst, d3d_src, d3d_mask);
        let s_cmds = build(sw_dst, sw_src, sw_mask);
        assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 16, 16, [1.0, 0.0, 1.0, 0.0], &d_cmds));
        assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 16, 16, [1.0, 0.0, 1.0, 0.0], &s_cmds));
        assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 16, 16, &mut d3d_out));
        assert!(sw.backend.read_target_pixels(&mut sw_tgt, 16, 16, &mut sw_out));
        let off = (8 * 16 + 8) * 4;
        for c in 0..4 {
            let diff = (d3d_out[off + c] as i32 - sw_out[off + c] as i32).abs();
            assert!(
                diff <= 3,
                "blend ({color_mode},{alpha_mode}) ch {c} mismatch: d3d11={} sw={}",
                d3d_out[off + c],
                sw_out[off + c]
            );
        }
    }

    d3d.backend.destroy_target(d3d_tgt);
    sw.backend.destroy_target(sw_tgt);
}

#[test]
fn d3d11_direct_hw_blends_culling_dynamic_surface_and_partial_clear_match_software() {
    use crate::gpu::{FILTER_BILINEAR, LEAF_FLAG_CULL_BACKFACES, PIXEL_BGRA8_PREMUL};

    let backend = D3d11Backend::new(0, 0).expect("D3d11Backend::new(0, 0)");
    let mut d3d = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    let base_rgba = [120u8, 80, 160, 255].repeat(16);
    let top_rgba = [80u8, 120, 40, 200].repeat(16);
    // 4x4 checkerboard in BGRA8 premul for DynamicSurface sampling
    let mut surf_bgra = vec![0u8; 4 * 4 * 4];
    for y in 0..4usize {
        for x in 0..4usize {
            let off = (y * 4 + x) * 4;
            if (x + y) % 2 == 0 {
                surf_bgra[off..off + 4].copy_from_slice(&[20, 200, 240, 255]); // B,G,R,A
            } else {
                surf_bgra[off..off + 4].copy_from_slice(&[240, 60, 30, 255]);
            }
        }
    }

    let d3d_base = d3d
        .upload_texture(Some(&base_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let d3d_top = d3d
        .upload_texture(Some(&top_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let d3d_surf = d3d
        .upload_texture(Some(&surf_bgra), 4, 4, PIXEL_BGRA8_PREMUL, false, FILTER_BILINEAR)
        .unwrap();

    let sw_base = sw
        .upload_texture(Some(&base_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let sw_top = sw
        .upload_texture(Some(&top_rgba), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
        .unwrap();
    let sw_surf = sw
        .upload_texture(Some(&surf_bgra), 4, 4, PIXEL_BGRA8_PREMUL, false, FILTER_BILINEAR)
        .unwrap();

    let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx_ccw = [0u32, 2, 1, 1, 2, 3];
    let idx_cw = [0u32, 1, 2, 1, 3, 2];
    assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
    assert!(d3d.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));
    assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
    assert!(sw.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));

    let mut d3d_tgt = d3d.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();
    let _ = d3d.backend.ensure_target(&mut d3d_tgt, 32, 32, 0, 1).unwrap();
    let _ = sw.backend.ensure_target(&mut sw_tgt, 32, 32, 0, 1).unwrap();

    // Direct hardware CubismAdd (1), CubismMultiply (2), and backface culling on CW mesh
    let build = |tb: u32, tt: u32| {
        let mut cmds = Vec::new();
        push_leaf(&mut cmds, 1, tb, 0, 0, 1.0, &[]);
        push_leaf(&mut cmds, 1, tt, 1, 0, 0.8, &[]); // CubismAdd
        push_leaf(&mut cmds, 1, tt, 2, 0, 0.7, &[]); // CubismMultiply
        push_leaf(&mut cmds, 2, tt, 0, LEAF_FLAG_CULL_BACKFACES, 1.0, &[]); // culled
        cmds
    };
    let d_cmds = build(d3d_base, d3d_top);
    let s_cmds = build(sw_base, sw_top);
    assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &d_cmds));
    assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &s_cmds));

    let mut d3d_px = vec![0u8; 32 * 32 * 4];
    let mut sw_px = vec![0u8; 32 * 32 * 4];
    assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut d3d_px));
    assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
    let off = (16 * 32 + 16) * 4;
    for c in 0..4 {
        let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
        assert!(diff <= 3, "hw blend/cull ch {c} mismatch: d3d11={} sw={}", d3d_px[off + c], sw_px[off + c]);
    }

    // Direct LowOp test: DynamicSurface with homography + flip_y + partial scissor BeginPass clear
    let scratch = FrameScratch::default();
    let make_ops = |t_base: u32, t_surf: u32| {
        vec![
            LowOp::BeginPass {
                pass: PassTarget::Root,
                clear_color: Some([0, 0, 32, 32]),
                clear_stencil: true,
            },
            LowOp::DrawTriangles {
                source: TriSource::CachedMesh(1),
                transform: [1.0, 0.0, 1.0, 0.0],
                texture_id: t_base,
                shader: MeshShaderMode::DynamicSurface {
                    surface_tex: t_surf as u64,
                    homography_inv: [1.0 / 32.0, 0.0, 0.0, 0.0, 1.0 / 32.0, 0.0, 0.0, 0.0, 1.0],
                    flip_y: true,
                },
                blend: HwBlend::SourceOver,
                multiply: [1.0, 1.0, 1.0],
                screen: [0.0, 0.0, 0.0],
                opacity: 1.0,
                mask: MaskSampling::None,
                cull: CullMode::None,
                nearest_mag: false,
                stencil: StencilMode::Disabled,
                color_write: true,
                scissor: [0, 0, 32, 32],
            },
            // Scissored partial clear in the center [8..24, 8..24] must leave borders intact!
            LowOp::BeginPass {
                pass: PassTarget::Root,
                clear_color: Some([8, 8, 16, 16]),
                clear_stencil: false,
            },
        ]
    };
    let d_ops = make_ops(d3d_base, d3d_surf);
    let s_ops = make_ops(sw_base, sw_surf);
    assert!(d3d.backend.execute_frame(&mut d3d_tgt, 32, 32, &scratch, &d_ops));
    assert!(sw.backend.execute_frame(&mut sw_tgt, 32, 32, &scratch, &s_ops));
    assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut d3d_px));
    assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));

    // Center (16, 16) was cleared by partial scissor clear -> [0, 0, 0, 0]
    let center_off = (16 * 32 + 16) * 4;
    assert_eq!(&d3d_px[center_off..center_off + 4], &[0, 0, 0, 0]);
    assert_eq!(&sw_px[center_off..center_off + 4], &[0, 0, 0, 0]);
    // Border (4, 4) and (28, 4) must still have DynamicSurface pixels matching software!
    for &(px, py) in &[(4usize, 4usize), (28, 4), (4, 28)] {
        let p_off = (py * 32 + px) * 4;
        assert!(d3d_px[p_off + 3] > 200, "border ({px},{py}) should not be cleared");
        for c in 0..4 {
            let diff = (d3d_px[p_off + c] as i32 - sw_px[p_off + c] as i32).abs();
            assert!(
                diff <= 4,
                "DynamicSurface border ({px},{py}) ch {c} mismatch: d3d11={} sw={}",
                d3d_px[p_off + c],
                sw_px[p_off + c]
            );
        }
    }

    d3d.backend.destroy_target(d3d_tgt);
    sw.backend.destroy_target(sw_tgt);
}

#[test]
fn d3d11_host_context_state_preserved_and_active_stages_cleared() {
    #[repr(C)]
    struct D3D11_QUERY_DESC {
        Query: u32,
        MiscFlags: u32,
    }

    unsafe {
        let (device, context) =
            create_standalone_d3d11_device().expect("create host D3D11 device");

        // Verify deferred context is rejected by `D3d11Backend::new`.
        let create_deferred: unsafe extern "system" fn(
            *mut c_void,
            u32,
            *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 27));
        let mut deferred_ctx: *mut c_void = ptr::null_mut();
        let hr = create_deferred(device, 0, &mut deferred_ctx);
        assert!(hr >= 0 && !deferred_ctx.is_null(), "CreateDeferredContext failed");
        assert!(
            D3d11Backend::new(device as u64, deferred_ctx as u64).is_err(),
            "D3d11Backend::new must reject deferred contexts"
        );
        com_release(deferred_ctx);

        // Compile a sentinel GS that drops all primitives, plus minimal VS/PS for host state.
        let d3d_compile = get_d3d_compile().expect("d3dcompiler_47.dll must be available");
        let sentinel_hlsl = b"
            struct V { float4 p : SV_Position; };
            V vs_sentinel(float2 pos : POSITION) { V o; o.p = float4(pos, 0.0, 1.0); return o; }
            float4 ps_sentinel(V i) : SV_Target0 { return float4(1.0, 0.0, 1.0, 1.0); }
            [maxvertexcount(1)]
            void gs_drop(triangle V input[3], inout TriangleStream<V> stream) {}
        ";
        let compile_stage = |entry: &CStr, profile: &CStr| -> Vec<u8> {
            let mut code: *mut c_void = ptr::null_mut();
            let mut err: *mut c_void = ptr::null_mut();
            let hr = d3d_compile(
                sentinel_hlsl.as_ptr() as *const c_void,
                sentinel_hlsl.len(),
                c"sentinel.hlsl".as_ptr(),
                ptr::null(),
                ptr::null(),
                entry.as_ptr(),
                profile.as_ptr(),
                0,
                0,
                &mut code,
                &mut err,
            );
            com_release(err);
            assert!(hr >= 0 && !code.is_null(), "compile sentinel {entry:?} failed: 0x{:08x}", hr as u32);
            let (p, n) = blob_bytes(code);
            assert!(!p.is_null() && n > 0);
            let out = std::slice::from_raw_parts(p as *const u8, n).to_vec();
            com_release(code);
            out
        };
        let vs_bc = compile_stage(c"vs_sentinel", c"vs_5_0");
        let ps_bc = compile_stage(c"ps_sentinel", c"ps_5_0");
        let gs_bc = compile_stage(c"gs_drop", c"gs_5_0");

        let create_vs: unsafe extern "system" fn(
            *mut c_void, *const c_void, usize, *mut c_void, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 12));
        let create_gs: unsafe extern "system" fn(
            *mut c_void, *const c_void, usize, *mut c_void, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 13));
        let create_ps: unsafe extern "system" fn(
            *mut c_void, *const c_void, usize, *mut c_void, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 15));
        let create_il: unsafe extern "system" fn(
            *mut c_void, *const D3D11_INPUT_ELEMENT_DESC, u32, *const c_void, usize, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 11));
        let create_buf: unsafe extern "system" fn(
            *mut c_void, *const D3D11_BUFFER_DESC, *const D3D11_SUBRESOURCE_DATA, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 3));
        let create_tex: unsafe extern "system" fn(
            *mut c_void, *const D3D11_TEXTURE2D_DESC, *const D3D11_SUBRESOURCE_DATA, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 5));
        let create_srv: unsafe extern "system" fn(
            *mut c_void, *mut c_void, *const c_void, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 7));
        let create_rtv: unsafe extern "system" fn(
            *mut c_void, *mut c_void, *const c_void, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 9));
        let create_dsv: unsafe extern "system" fn(
            *mut c_void, *mut c_void, *const c_void, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 10));
        let create_bs: unsafe extern "system" fn(
            *mut c_void, *const D3D11_BLEND_DESC, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 20));
        let create_ds: unsafe extern "system" fn(
            *mut c_void, *const D3D11_DEPTH_STENCIL_DESC, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 21));
        let create_rs: unsafe extern "system" fn(
            *mut c_void, *const D3D11_RASTERIZER_DESC, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 22));
        let create_samp: unsafe extern "system" fn(
            *mut c_void, *const D3D11_SAMPLER_DESC, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 23));
        let create_pred: unsafe extern "system" fn(
            *mut c_void, *const D3D11_QUERY_DESC, *mut *mut c_void,
        ) -> HRESULT = std::mem::transmute(vtable_slot(device, 25));

        let mut sentinel_vs = ptr::null_mut();
        let mut sentinel_ps = ptr::null_mut();
        let mut sentinel_gs = ptr::null_mut();
        assert!(create_vs(device, vs_bc.as_ptr() as _, vs_bc.len(), ptr::null_mut(), &mut sentinel_vs) >= 0);
        assert!(create_ps(device, ps_bc.as_ptr() as _, ps_bc.len(), ptr::null_mut(), &mut sentinel_ps) >= 0);
        assert!(create_gs(device, gs_bc.as_ptr() as _, gs_bc.len(), ptr::null_mut(), &mut sentinel_gs) >= 0);

        let il_elem = D3D11_INPUT_ELEMENT_DESC {
            SemanticName: c"POSITION".as_ptr(),
            SemanticIndex: 0,
            Format: DXGI_FORMAT_R32G32_FLOAT,
            InputSlot: 0,
            AlignedByteOffset: 0,
            InputSlotClass: 0,
            InstanceDataStepRate: 0,
        };
        let mut sentinel_il = ptr::null_mut();
        assert!(create_il(device, &il_elem, 1, vs_bc.as_ptr() as _, vs_bc.len(), &mut sentinel_il) >= 0);

        let mut sentinel_rt_tex = ptr::null_mut();
        let mut sentinel_rtv = ptr::null_mut();
        let rt_desc = D3D11_TEXTURE2D_DESC {
            Width: 16, Height: 16, MipLevels: 1, ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_RENDER_TARGET,
            CPUAccessFlags: 0, MiscFlags: 0,
        };
        assert!(create_tex(device, &rt_desc, ptr::null(), &mut sentinel_rt_tex) >= 0);
        assert!(create_rtv(device, sentinel_rt_tex, ptr::null(), &mut sentinel_rtv) >= 0);

        let mut sentinel_ds_tex = ptr::null_mut();
        let mut sentinel_dsv = ptr::null_mut();
        let ds_tex_desc = D3D11_TEXTURE2D_DESC {
            Width: 16, Height: 16, MipLevels: 1, ArraySize: 1,
            Format: DXGI_FORMAT_D24_UNORM_S8_UINT,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_DEPTH_STENCIL,
            CPUAccessFlags: 0, MiscFlags: 0,
        };
        assert!(create_tex(device, &ds_tex_desc, ptr::null(), &mut sentinel_ds_tex) >= 0);
        assert!(create_dsv(device, sentinel_ds_tex, ptr::null(), &mut sentinel_dsv) >= 0);

        let mut sentinel_srv_tex = ptr::null_mut();
        let mut sentinel_srv = ptr::null_mut();
        let srv_tex_desc = D3D11_TEXTURE2D_DESC {
            Width: 8, Height: 8, MipLevels: 1, ArraySize: 1,
            Format: DXGI_FORMAT_B8G8R8A8_UNORM,
            SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_SHADER_RESOURCE,
            CPUAccessFlags: 0, MiscFlags: 0,
        };
        assert!(create_tex(device, &srv_tex_desc, ptr::null(), &mut sentinel_srv_tex) >= 0);
        assert!(create_srv(device, sentinel_srv_tex, ptr::null(), &mut sentinel_srv) >= 0);

        let mut sentinel_vb0 = ptr::null_mut();
        let mut sentinel_vb1 = ptr::null_mut();
        let mut sentinel_ib = ptr::null_mut();
        let mut sentinel_cb = ptr::null_mut();
        let vb_desc = D3D11_BUFFER_DESC {
            ByteWidth: 64, Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_VERTEX_BUFFER, CPUAccessFlags: 0, MiscFlags: 0, StructureByteStride: 0,
        };
        let ib_desc = D3D11_BUFFER_DESC {
            ByteWidth: 64, Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_INDEX_BUFFER, CPUAccessFlags: 0, MiscFlags: 0, StructureByteStride: 0,
        };
        let cb_desc = D3D11_BUFFER_DESC {
            ByteWidth: 64, Usage: D3D11_USAGE_DEFAULT,
            BindFlags: D3D11_BIND_CONSTANT_BUFFER, CPUAccessFlags: 0, MiscFlags: 0, StructureByteStride: 0,
        };
        assert!(create_buf(device, &vb_desc, ptr::null(), &mut sentinel_vb0) >= 0);
        assert!(create_buf(device, &vb_desc, ptr::null(), &mut sentinel_vb1) >= 0);
        assert!(create_buf(device, &ib_desc, ptr::null(), &mut sentinel_ib) >= 0);
        assert!(create_buf(device, &cb_desc, ptr::null(), &mut sentinel_cb) >= 0);

        let rt_blend = D3D11_RENDER_TARGET_BLEND_DESC {
            BlendEnable: 1, SrcBlend: 2, DestBlend: 6, BlendOp: 1,
            SrcBlendAlpha: 2, DestBlendAlpha: 6, BlendOpAlpha: 1, RenderTargetWriteMask: 0x0f,
        };
        let bd = D3D11_BLEND_DESC {
            AlphaToCoverageEnable: 0, IndependentBlendEnable: 0, RenderTarget: [rt_blend; 8],
        };
        let mut sentinel_bs = ptr::null_mut();
        assert!(create_bs(device, &bd, &mut sentinel_bs) >= 0);

        let op = D3D11_DEPTH_STENCILOP_DESC {
            StencilFailOp: 1, StencilDepthFailOp: 1, StencilPassOp: 1, StencilFunc: 8,
        };
        let dsd = D3D11_DEPTH_STENCIL_DESC {
            DepthEnable: 0, DepthWriteMask: 0, DepthFunc: 8,
            StencilEnable: 1, StencilReadMask: 0xff, StencilWriteMask: 0xff,
            FrontFace: op, BackFace: op,
        };
        let mut sentinel_ds = ptr::null_mut();
        assert!(create_ds(device, &dsd, &mut sentinel_ds) >= 0);

        let rd = D3D11_RASTERIZER_DESC {
            FillMode: 3, CullMode: 1, FrontCounterClockwise: 0,
            DepthBias: 0, DepthBiasClamp: 0.0, SlopeScaledDepthBias: 0.0,
            DepthClipEnable: 1, ScissorEnable: 0, MultisampleEnable: 0, AntialiasedLineEnable: 0,
        };
        let mut sentinel_rs = ptr::null_mut();
        assert!(create_rs(device, &rd, &mut sentinel_rs) >= 0);

        let sd = D3D11_SAMPLER_DESC {
            Filter: 0x15, AddressU: 1, AddressV: 1, AddressW: 1,
            MipLODBias: 0.0, MaxAnisotropy: 1, ComparisonFunc: 1,
            BorderColor: [0.0; 4], MinLOD: 0.0, MaxLOD: 3.402823e38,
        };
        let mut sentinel_samp = ptr::null_mut();
        assert!(create_samp(device, &sd, &mut sentinel_samp) >= 0);

        let qd = D3D11_QUERY_DESC { Query: 5 /* D3D11_QUERY_OCCLUSION_PREDICATE */, MiscFlags: 0 };
        let mut sentinel_pred = ptr::null_mut();
        assert!(create_pred(device, &qd, &mut sentinel_pred) >= 0);

        // Bind all sentinel state on the host context.
        let sentinel_vp = D3D11_VIEWPORT {
            TopLeftX: 1.0, TopLeftY: 2.0, Width: 13.0, Height: 14.0, MinDepth: 0.25, MaxDepth: 0.75,
        };
        let sentinel_sc = D3D11_RECT { left: 3, top: 4, right: 11, bottom: 12 };
        let sentinel_bf = [0.25f32, 0.5, 0.75, 1.0];
        let sentinel_mask = 0x5555_5555u32;
        let sentinel_sref = 42u32;
        let sentinel_topo = 2u32; // D3D_PRIMITIVE_TOPOLOGY_LINELIST
        let sentinel_strides = [12u32, 16u32];
        let sentinel_offsets = [4u32, 8u32];
        let sentinel_vbs = [sentinel_vb0, sentinel_vb1];
        let sentinel_srvs = [sentinel_srv, sentinel_srv, sentinel_srv];
        let sentinel_samps = [sentinel_samp, sentinel_samp];

        let vs_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
            std::mem::transmute(vtable_slot(context, 7));
        let ps_set_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
            std::mem::transmute(vtable_slot(context, 8));
        let ps_set_shader: unsafe extern "system" fn(*mut c_void, *mut c_void, *const *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 9));
        let ps_set_samps: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
            std::mem::transmute(vtable_slot(context, 10));
        let vs_set_shader: unsafe extern "system" fn(*mut c_void, *mut c_void, *const *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 11));
        let ps_set_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void) =
            std::mem::transmute(vtable_slot(context, 16));
        let ia_set_il: unsafe extern "system" fn(*mut c_void, *mut c_void) =
            std::mem::transmute(vtable_slot(context, 17));
        let ia_set_vb: unsafe extern "system" fn(*mut c_void, u32, u32, *const *mut c_void, *const u32, *const u32) =
            std::mem::transmute(vtable_slot(context, 18));
        let ia_set_ib: unsafe extern "system" fn(*mut c_void, *mut c_void, u32, u32) =
            std::mem::transmute(vtable_slot(context, 19));
        let gs_set_shader: unsafe extern "system" fn(*mut c_void, *mut c_void, *const *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 23));
        let ia_set_topo: unsafe extern "system" fn(*mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 24));
        let set_pred: unsafe extern "system" fn(*mut c_void, *mut c_void, BOOL) =
            std::mem::transmute(vtable_slot(context, 30));
        let om_set_rt: unsafe extern "system" fn(*mut c_void, u32, *const *mut c_void, *mut c_void) =
            std::mem::transmute(vtable_slot(context, 33));
        let om_set_bs: unsafe extern "system" fn(*mut c_void, *mut c_void, *const [f32; 4], u32) =
            std::mem::transmute(vtable_slot(context, 35));
        let om_set_ds: unsafe extern "system" fn(*mut c_void, *mut c_void, u32) =
            std::mem::transmute(vtable_slot(context, 36));
        let rs_set_state: unsafe extern "system" fn(*mut c_void, *mut c_void) =
            std::mem::transmute(vtable_slot(context, 43));
        let rs_set_vp: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_VIEWPORT) =
            std::mem::transmute(vtable_slot(context, 44));
        let rs_set_sc: unsafe extern "system" fn(*mut c_void, u32, *const D3D11_RECT) =
            std::mem::transmute(vtable_slot(context, 45));

        om_set_rt(context, 1, &sentinel_rtv, sentinel_dsv);
        om_set_bs(context, sentinel_bs, &sentinel_bf, sentinel_mask);
        om_set_ds(context, sentinel_ds, sentinel_sref);
        rs_set_state(context, sentinel_rs);
        rs_set_vp(context, 1, &sentinel_vp);
        rs_set_sc(context, 1, &sentinel_sc);
        ia_set_il(context, sentinel_il);
        ia_set_topo(context, sentinel_topo);
        ia_set_vb(context, 0, 2, sentinel_vbs.as_ptr(), sentinel_strides.as_ptr(), sentinel_offsets.as_ptr());
        ia_set_ib(context, sentinel_ib, DXGI_FORMAT_R32_UINT, 4);
        vs_set_shader(context, sentinel_vs, ptr::null(), 0);
        ps_set_shader(context, sentinel_ps, ptr::null(), 0);
        gs_set_shader(context, sentinel_gs, ptr::null(), 0);
        vs_set_cb(context, 0, 1, &sentinel_cb);
        ps_set_cb(context, 0, 1, &sentinel_cb);
        ps_set_srvs(context, 0, 3, sentinel_srvs.as_ptr());
        ps_set_samps(context, 0, 2, sentinel_samps.as_ptr());
        set_pred(context, sentinel_pred, 1);

        // Create backend & render a full frame while host GS (`gs_drop`) and predication are active.
        let backend = D3d11Backend::new(device as u64, context as u64)
            .expect("shared D3d11Backend::new");
        let mut d3d = GpuEngine::new(backend);
        let red = [230u8, 30, 50, 255].repeat(16);
        let tex = d3d
            .upload_texture(Some(&red), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST)
            .unwrap();
        let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
        let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
        let idx = [0u32, 2, 1, 1, 2, 3];
        assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
        let mut tgt = d3d.backend.create_target().unwrap();
        let _ = d3d.backend.ensure_target(&mut tgt, 32, 32, 0, 1).unwrap();

        let mut cmds = Vec::new();
        push_leaf(&mut cmds, 1, tex, 0, 0, 1.0, &[]);
        assert!(d3d.draw_canvas_scene(&mut tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &cmds));

        // If active host `gs_drop` was NOT cleared, triangles would have been dropped!
        let mut out = vec![0u8; 32 * 32 * 4];
        assert!(d3d.backend.read_target_pixels(&mut tgt, 32, 32, &mut out));
        let center = (16 * 32 + 16) * 4;
        assert_eq!(&out[center..center + 4], &[230, 30, 50, 255]);

        // Verify every single host context state was restored identically.
        let verify_host_state = |label: &str| {
            let mut got_rtvs = [ptr::null_mut(); 8];
            let mut got_dsv = ptr::null_mut();
            let om_get_rt: unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void, *mut *mut c_void) =
                std::mem::transmute(vtable_slot(context, 89));
            om_get_rt(context, 8, got_rtvs.as_mut_ptr(), &mut got_dsv);
            assert_eq!(got_rtvs[0], sentinel_rtv, "{label}: RTV0 mismatch");
            assert_eq!(got_dsv, sentinel_dsv, "{label}: DSV mismatch");
            for &r in &got_rtvs { com_release(r); }
            com_release(got_dsv);

            let mut got_bs = ptr::null_mut();
            let mut got_bf = [0.0f32; 4];
            let mut got_mask = 0u32;
            let om_get_bs: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut [f32; 4], *mut u32) =
                std::mem::transmute(vtable_slot(context, 91));
            om_get_bs(context, &mut got_bs, &mut got_bf, &mut got_mask);
            assert_eq!(got_bs, sentinel_bs, "{label}: blend state mismatch");
            assert_eq!(got_bf, sentinel_bf, "{label}: blend factor mismatch");
            assert_eq!(got_mask, sentinel_mask, "{label}: sample mask mismatch");
            com_release(got_bs);

            let mut got_ds = ptr::null_mut();
            let mut got_sref = 0u32;
            let om_get_ds: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut u32) =
                std::mem::transmute(vtable_slot(context, 92));
            om_get_ds(context, &mut got_ds, &mut got_sref);
            assert_eq!(got_ds, sentinel_ds, "{label}: depth-stencil state mismatch");
            assert_eq!(got_sref, sentinel_sref, "{label}: stencil ref mismatch");
            com_release(got_ds);

            let mut got_rs = ptr::null_mut();
            let rs_get_state: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) =
                std::mem::transmute(vtable_slot(context, 94));
            rs_get_state(context, &mut got_rs);
            assert_eq!(got_rs, sentinel_rs, "{label}: rasterizer state mismatch");
            com_release(got_rs);

            let mut num_vp = 16u32;
            let mut vps: [D3D11_VIEWPORT; 16] = std::mem::zeroed();
            let rs_get_vp: unsafe extern "system" fn(*mut c_void, *mut u32, *mut D3D11_VIEWPORT) =
                std::mem::transmute(vtable_slot(context, 95));
            rs_get_vp(context, &mut num_vp, vps.as_mut_ptr());
            assert_eq!(num_vp, 1, "{label}: viewport count mismatch");
            assert_eq!(vps[0].TopLeftX, sentinel_vp.TopLeftX);
            assert_eq!(vps[0].TopLeftY, sentinel_vp.TopLeftY);
            assert_eq!(vps[0].Width, sentinel_vp.Width);
            assert_eq!(vps[0].Height, sentinel_vp.Height);
            assert_eq!(vps[0].MinDepth, sentinel_vp.MinDepth);
            assert_eq!(vps[0].MaxDepth, sentinel_vp.MaxDepth);

            let mut num_sc = 16u32;
            let mut scs: [D3D11_RECT; 16] = std::mem::zeroed();
            let rs_get_sc: unsafe extern "system" fn(*mut c_void, *mut u32, *mut D3D11_RECT) =
                std::mem::transmute(vtable_slot(context, 96));
            rs_get_sc(context, &mut num_sc, scs.as_mut_ptr());
            assert_eq!(num_sc, 1, "{label}: scissor count mismatch");
            assert_eq!(scs[0].left, sentinel_sc.left);
            assert_eq!(scs[0].top, sentinel_sc.top);
            assert_eq!(scs[0].right, sentinel_sc.right);
            assert_eq!(scs[0].bottom, sentinel_sc.bottom);

            let mut got_il = ptr::null_mut();
            let ia_get_il: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) =
                std::mem::transmute(vtable_slot(context, 78));
            ia_get_il(context, &mut got_il);
            assert_eq!(got_il, sentinel_il, "{label}: input layout mismatch");
            com_release(got_il);

            let mut got_topo = 0u32;
            let ia_get_topo: unsafe extern "system" fn(*mut c_void, *mut u32) =
                std::mem::transmute(vtable_slot(context, 83));
            ia_get_topo(context, &mut got_topo);
            assert_eq!(got_topo, sentinel_topo, "{label}: topology mismatch");

            let mut got_vbs = [ptr::null_mut(); 2];
            let mut got_strides = [0u32; 2];
            let mut got_offsets = [0u32; 2];
            let ia_get_vb: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void, *mut u32, *mut u32) =
                std::mem::transmute(vtable_slot(context, 79));
            ia_get_vb(context, 0, 2, got_vbs.as_mut_ptr(), got_strides.as_mut_ptr(), got_offsets.as_mut_ptr());
            assert_eq!(got_vbs, sentinel_vbs, "{label}: VBs mismatch");
            assert_eq!(got_strides, sentinel_strides, "{label}: VB strides mismatch");
            assert_eq!(got_offsets, sentinel_offsets, "{label}: VB offsets mismatch");
            for &b in &got_vbs { com_release(b); }

            let mut got_ib = ptr::null_mut();
            let mut got_ib_fmt = 0u32;
            let mut got_ib_off = 0u32;
            let ia_get_ib: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut u32, *mut u32) =
                std::mem::transmute(vtable_slot(context, 80));
            ia_get_ib(context, &mut got_ib, &mut got_ib_fmt, &mut got_ib_off);
            assert_eq!(got_ib, sentinel_ib, "{label}: IB mismatch");
            assert_eq!(got_ib_fmt, DXGI_FORMAT_R32_UINT, "{label}: IB format mismatch");
            assert_eq!(got_ib_off, 4, "{label}: IB offset mismatch");
            com_release(got_ib);

            let mut got_vs = ptr::null_mut();
            let vs_get: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut *mut c_void, *mut u32) =
                std::mem::transmute(vtable_slot(context, 76));
            vs_get(context, &mut got_vs, ptr::null_mut(), ptr::null_mut());
            assert_eq!(got_vs, sentinel_vs, "{label}: VS mismatch");
            com_release(got_vs);

            let mut got_ps = ptr::null_mut();
            let ps_get: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut *mut c_void, *mut u32) =
                std::mem::transmute(vtable_slot(context, 74));
            ps_get(context, &mut got_ps, ptr::null_mut(), ptr::null_mut());
            assert_eq!(got_ps, sentinel_ps, "{label}: PS mismatch");
            com_release(got_ps);

            let mut got_gs = ptr::null_mut();
            let gs_get: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut *mut c_void, *mut u32) =
                std::mem::transmute(vtable_slot(context, 82));
            gs_get(context, &mut got_gs, ptr::null_mut(), ptr::null_mut());
            assert_eq!(got_gs, sentinel_gs, "{label}: GS mismatch");
            com_release(got_gs);

            let mut got_vcb = ptr::null_mut();
            let vs_get_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
                std::mem::transmute(vtable_slot(context, 72));
            vs_get_cb(context, 0, 1, &mut got_vcb);
            assert_eq!(got_vcb, sentinel_cb, "{label}: VS CB0 mismatch");
            com_release(got_vcb);

            let mut got_pcb = ptr::null_mut();
            let ps_get_cb: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
                std::mem::transmute(vtable_slot(context, 77));
            ps_get_cb(context, 0, 1, &mut got_pcb);
            assert_eq!(got_pcb, sentinel_cb, "{label}: PS CB0 mismatch");
            com_release(got_pcb);

            let mut got_srvs = [ptr::null_mut(); 3];
            let ps_get_srvs: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
                std::mem::transmute(vtable_slot(context, 73));
            ps_get_srvs(context, 0, 3, got_srvs.as_mut_ptr());
            assert_eq!(got_srvs, sentinel_srvs, "{label}: PS SRVs mismatch");
            for &s in &got_srvs { com_release(s); }

            let mut got_samps = [ptr::null_mut(); 2];
            let ps_get_samps: unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) =
                std::mem::transmute(vtable_slot(context, 75));
            ps_get_samps(context, 0, 2, got_samps.as_mut_ptr());
            assert_eq!(got_samps, sentinel_samps, "{label}: PS samplers mismatch");
            for &s in &got_samps { com_release(s); }

            let mut got_pred = ptr::null_mut();
            let mut got_pval: BOOL = 0;
            let get_pred: unsafe extern "system" fn(*mut c_void, *mut *mut c_void, *mut BOOL) =
                std::mem::transmute(vtable_slot(context, 86));
            get_pred(context, &mut got_pred, &mut got_pval);
            assert_eq!(got_pred, sentinel_pred, "{label}: predication mismatch");
            assert_eq!(got_pval, 1, "{label}: predicate value mismatch");
            com_release(got_pred);
        };

        verify_host_state("after execute_frame");

        // Resize target, destroy target, and drop backend: host state must still remain untouched.
        let _ = d3d.backend.ensure_target(&mut tgt, 96, 96, 0, 1).unwrap();
        verify_host_state("after ensure_target resize");

        d3d.backend.destroy_target(tgt);
        verify_host_state("after destroy_target");

        drop(d3d);
        verify_host_state("after backend Drop");

        // Clear host context state and release all sentinel COM objects.
        let clear_state: unsafe extern "system" fn(*mut c_void) =
            std::mem::transmute(vtable_slot(context, 110));
        clear_state(context);
        com_release(sentinel_pred);
        com_release(sentinel_samp);
        com_release(sentinel_rs);
        com_release(sentinel_ds);
        com_release(sentinel_bs);
        com_release(sentinel_cb);
        com_release(sentinel_ib);
        com_release(sentinel_vb1);
        com_release(sentinel_vb0);
        com_release(sentinel_srv);
        com_release(sentinel_srv_tex);
        com_release(sentinel_dsv);
        com_release(sentinel_ds_tex);
        com_release(sentinel_rtv);
        com_release(sentinel_rt_tex);
        com_release(sentinel_il);
        com_release(sentinel_gs);
        com_release(sentinel_ps);
        com_release(sentinel_vs);
        com_release(context);
        com_release(device);
    }
}

#[test]
fn d3d11_nested_isolated_groups_match_software() {
    let backend = D3d11Backend::new(0, 0).expect("D3d11Backend::new(0, 0)");
    let mut d3d = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    let base_px = [40u8, 60, 90, 255].repeat(16);
    let outer_px = [210u8, 80, 60, 200].repeat(16);
    let inner_px = [60u8, 180, 220, 190].repeat(16);

    let d3d_base = d3d.upload_texture(Some(&base_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let d3d_outer = d3d.upload_texture(Some(&outer_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let d3d_inner = d3d.upload_texture(Some(&inner_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

    let sw_base = sw.upload_texture(Some(&base_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let sw_outer = sw.upload_texture(Some(&outer_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let sw_inner = sw.upload_texture(Some(&inner_px), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

    let pos = [0.0f32, 0.0, 64.0, 0.0, 0.0, 64.0, 64.0, 64.0];
    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx = [0u32, 2, 1, 1, 2, 3];
    assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));
    assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx)));

    let mut d3d_tgt = d3d.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();
    let _ = d3d.backend.ensure_target(&mut d3d_tgt, 64, 64, 0, 1).unwrap();
    let _ = sw.backend.ensure_target(&mut sw_tgt, 64, 64, 0, 1).unwrap();

    // Nested isolated groups (`Layer(1)` -> `Layer(0)` -> `Root`)
    let build = |tb: u32, to: u32, ti: u32| {
        let mut cmds = Vec::new();
        push_leaf(&mut cmds, 1, tb, 0, 0, 1.0, &[]);
        // Outer isolated group (Layer 0, Screen blend)
        cmds.push(CMD_BEGIN_GROUP);
        cmds.push(10); // Screen
        cmds.push(0);
        cmds.push(0);
        cmds.push(0.9f32.to_bits());
        cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
        cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
        cmds.push(0);
        push_leaf(&mut cmds, 1, to, 0, 0, 1.0, &[]);
        // Inner isolated group (Layer 1, Overlay blend -> composites into Layer 0!)
        cmds.push(CMD_BEGIN_GROUP);
        cmds.push(12); // Overlay
        cmds.push(0);
        cmds.push(0);
        cmds.push(0.8f32.to_bits());
        cmds.extend_from_slice(&[1.0f32.to_bits(); 3]);
        cmds.extend_from_slice(&[0.0f32.to_bits(); 3]);
        cmds.push(0);
        push_leaf(&mut cmds, 1, ti, 0, 0, 1.0, &[]);
        cmds.push(CMD_END_GROUP);
        cmds.push(CMD_END_GROUP);
        cmds
    };

    let d_cmds = build(d3d_base, d3d_outer, d3d_inner);
    let s_cmds = build(sw_base, sw_outer, sw_inner);
    assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &d_cmds));
    assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 64, 64, [1.0, 0.0, 1.0, 0.0], &s_cmds));

    let mut d3d_px = vec![0u8; 64 * 64 * 4];
    let mut sw_px = vec![0u8; 64 * 64 * 4];
    assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 64, 64, &mut d3d_px));
    assert!(sw.backend.read_target_pixels(&mut sw_tgt, 64, 64, &mut sw_px));

    for &(px, py) in &[(4usize, 4usize), (32, 32), (12, 12), (22, 22)] {
        let off = (py * 64 + px) * 4;
        for c in 0..4 {
            let diff = (d3d_px[off + c] as i32 - sw_px[off + c] as i32).abs();
            assert!(
                diff <= 4,
                "nested group ({px},{py}) ch {c} mismatch: d3d11={} sw={}",
                d3d_px[off + c],
                sw_px[off + c]
            );
        }
    }

    // Verify `CompositeLayer` self-composite and Mask-destination guards do not fail or corrupt state.
    let scratch = FrameScratch::default();
    let guard_ops = vec![
        LowOp::BeginPass {
            pass: PassTarget::Root,
            clear_color: Some([0, 0, 64, 64]),
            clear_stencil: true,
        },
        LowOp::CompositeLayer {
            src_depth: 0,
            dst: PassTarget::Layer(0), // self-composite -> skipped safely
            scissor: [0, 0, 64, 64],
            color_mode: 0,
            alpha_mode: 0,
            opacity: 1.0,
            multiply: [1.0; 3],
            screen: [0.0; 3],
            mask: MaskSampling::None,
        },
        LowOp::CompositeLayer {
            src_depth: 0,
            dst: PassTarget::Mask, // invalid dst -> skipped safely
            scissor: [0, 0, 64, 64],
            color_mode: 0,
            alpha_mode: 0,
            opacity: 1.0,
            multiply: [1.0; 3],
            screen: [0.0; 3],
            mask: MaskSampling::None,
        },
    ];
    assert!(d3d.backend.execute_frame(&mut d3d_tgt, 64, 64, &scratch, &guard_ops));

    d3d.backend.destroy_target(d3d_tgt);
    sw.backend.destroy_target(sw_tgt);
}

#[test]
fn d3d11_cull_front_cw_front_and_edge_cases() {
    // Invalid new(0, non_null)
    assert!(D3d11Backend::new(0, 1).is_err());

    let backend = D3d11Backend::new(0, 0).expect("D3d11Backend::new(0, 0)");
    let mut d3d = GpuEngine::new(backend);
    let mut sw = GpuEngine::new(SoftwareBackend::new());

    let green = [30u8, 220, 60, 255].repeat(16);
    let red = [230u8, 40, 40, 255].repeat(16);
    let d3d_green = d3d.upload_texture(Some(&green), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let d3d_red = d3d.upload_texture(Some(&red), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let sw_green = sw.upload_texture(Some(&green), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();
    let sw_red = sw.upload_texture(Some(&red), 4, 4, PIXEL_RGBA8_STRAIGHT, false, FILTER_NEAREST).unwrap();

    // `update_texture` integer overflow must return false cleanly without panicking.
    let dummy_px = [0u8; 4];
    assert!(!d3d.backend.update_texture(d3d_green, u32::MAX, 0, 1, 1, &dummy_px));
    assert!(!d3d.backend.update_texture(d3d_green, 0, u32::MAX, 1, 1, &dummy_px));

    let pos = [0.0f32, 0.0, 32.0, 0.0, 0.0, 32.0, 32.0, 32.0];
    let uvs = [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    let idx_ccw = [0u32, 2, 1, 1, 2, 3];
    let idx_cw = [0u32, 1, 2, 1, 3, 2];
    assert!(d3d.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
    assert!(d3d.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));
    assert!(sw.sync_mesh(1, Some(&pos), Some(&uvs), Some(&idx_ccw)));
    assert!(sw.sync_mesh(2, Some(&pos), Some(&uvs), Some(&idx_cw)));

    let mut d3d_tgt = d3d.backend.create_target().unwrap();
    let mut sw_tgt = sw.backend.create_target().unwrap();
    let info = d3d.backend.ensure_target(&mut d3d_tgt, 32, 32, 0, 1).unwrap();
    let _ = sw.backend.ensure_target(&mut sw_tgt, 32, 32, 0, 1).unwrap();

    // Oversized `ensure_target` (> 16384) must fail without destroying the existing valid target!
    assert!(d3d.backend.ensure_target(&mut d3d_tgt, 20000, 32, 0, 1).is_none());
    assert_eq!(d3d_tgt.capacity_width, info.capacity_width);
    assert!(!d3d_tgt.resolve_tex.is_null());

    // `execute_frame` dimension validation and out-of-bounds scratch validation
    let empty_scratch = FrameScratch::default();
    assert!(!d3d.backend.execute_frame(&mut d3d_tgt, 0, 32, &empty_scratch, &[]));
    assert!(!d3d.backend.execute_frame(&mut d3d_tgt, 32, 0, &empty_scratch, &[]));
    assert!(!d3d.backend.execute_frame(
        &mut d3d_tgt,
        info.capacity_width + 1,
        32,
        &empty_scratch,
        &[],
    ));
    let bad_inline_ops = vec![
        LowOp::BeginPass {
            pass: PassTarget::Root,
            clear_color: Some([0, 0, 32, 32]),
            clear_stencil: false,
        },
        LowOp::DrawTriangles {
            source: TriSource::Inline {
                pos_offset: 100,
                pos_len: 6,
                uv_offset: 0,
                uv_len: 0,
                idx_offset: 0,
                idx_len: 3,
            },
            transform: [1.0, 0.0, 1.0, 0.0],
            texture_id: 0,
            shader: MeshShaderMode::SolidColor([1.0; 4]),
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
    ];
    assert!(!d3d.backend.execute_frame(&mut d3d_tgt, 32, 32, &empty_scratch, &bad_inline_ops));

    // Negative-scale transform triggers `CullMode::FrontCwFront` when `LEAF_FLAG_CULL_BACKFACES` is set!
    let neg_transform = [-1.0f32, 32.0, 1.0, 0.0];
    let build_cull = |tg: u32, tr: u32| {
        let mut cmds = Vec::new();
        // Mesh 1 (CCW in local space) flips winding under negative X scale -> visible!
        push_leaf(&mut cmds, 1, tg, 0, LEAF_FLAG_CULL_BACKFACES, 1.0, &[]);
        // Mesh 2 (CW in local space) flips to backfacing under negative X scale -> culled!
        push_leaf(&mut cmds, 2, tr, 0, LEAF_FLAG_CULL_BACKFACES, 1.0, &[]);
        cmds
    };
    let d_cmds = build_cull(d3d_green, d3d_red);
    let s_cmds = build_cull(sw_green, sw_red);
    assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 32, 32, neg_transform, &d_cmds));
    assert!(sw.draw_canvas_scene(&mut sw_tgt, 1, 32, 32, neg_transform, &s_cmds));

    let mut d3d_px = vec![0u8; 32 * 32 * 4];
    let mut sw_px = vec![0u8; 32 * 32 * 4];
    assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut d3d_px));
    assert!(sw.backend.read_target_pixels(&mut sw_tgt, 32, 32, &mut sw_px));
    let off = (16 * 32 + 16) * 4;
    assert_eq!(&d3d_px[off..off + 4], &sw_px[off..off + 4]);
    assert_eq!(&d3d_px[off..off + 4], &[30, 220, 60, 255]);

    // `sync_mesh` empty slice (`Some(&[])`) must clear byte counts so stale geometry is not drawn!
    assert!(d3d.sync_mesh(1, Some(&[]), None, None));
    let mut draw_m1 = Vec::new();
    push_leaf(&mut draw_m1, 1, d3d_green, 0, 0, 1.0, &[]);
    assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &draw_m1));
    assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut d3d_px));
    assert_eq!(
        &d3d_px[off..off + 4],
        &[0, 0, 0, 0],
        "mesh with empty positions must not draw stale geometry"
    );

    // Restore positions, then clear UVs to empty -> textured draw must be skipped!
    assert!(d3d.sync_mesh(1, Some(&pos), Some(&[]), None));
    assert!(d3d.draw_canvas_scene(&mut d3d_tgt, 1, 32, 32, [1.0, 0.0, 1.0, 0.0], &draw_m1));
    assert!(d3d.backend.read_target_pixels(&mut d3d_tgt, 32, 32, &mut d3d_px));
    assert_eq!(
        &d3d_px[off..off + 4],
        &[0, 0, 0, 0],
        "textured mesh with empty UVs must not draw stale geometry"
    );

    d3d.backend.destroy_target(d3d_tgt);
    sw.backend.destroy_target(sw_tgt);
}
