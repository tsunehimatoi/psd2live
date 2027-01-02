//! Shared Direct3D 11 and Direct3D 12 test helpers: command-stream builders,
//! sample texture/mesh setup, and software-parity pixel comparison assertions.

#![cfg(all(
    target_os = "windows",
    feature = "gpu-software",
    any(feature = "gpu-d3d11", feature = "gpu-d3d12")
))]

use crate::gpu::{
    GpuBackend, GpuEngine, CMD_BEGIN_GROUP, CMD_DRAW_LEAF, CMD_END_GROUP, FILTER_NEAREST,
    FILTER_TRILINEAR, PIXEL_RGBA8_STRAIGHT,
};

pub(crate) const UNIT_UVS: [f32; 8] = [0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
pub(crate) const QUAD_IDX_CCW: [u32; 6] = [0, 2, 1, 1, 2, 3];
pub(crate) const QUAD_IDX_CW: [u32; 6] = [0, 1, 2, 1, 3, 2];

pub(crate) fn quad_pos(x0: f32, y0: f32, x1: f32, y1: f32) -> [f32; 8] {
    [x0, y0, x1, y0, x0, y1, x1, y1]
}

pub(crate) fn solid_rgba(w: usize, h: usize, rgba: [u8; 4]) -> Vec<u8> {
    rgba.repeat(w * h)
}

pub(crate) fn parity_textures() -> (Vec<u8>, Vec<u8>, Vec<u8>) {
    let red = solid_rgba(16, 16, [220, 40, 60, 255]);
    let blue = solid_rgba(16, 16, [40, 120, 240, 255]);
    let mut mask = vec![0u8; 16 * 16 * 4];
    for i in 0..(16 * 16) {
        let a = if i % 16 < 8 { 255 } else { 0 };
        mask[i * 4..i * 4 + 4].copy_from_slice(&[255, 255, 255, a]);
    }
    (red, blue, mask)
}

pub(crate) fn upload_tex_pair<A: GpuBackend, B: GpuBackend>(
    a: &mut GpuEngine<A>,
    b: &mut GpuEngine<B>,
    pixels: &[u8],
    w: u32,
    h: u32,
    mipmaps: bool,
    filtering: i32,
) -> (u32, u32) {
    let ta = a
        .upload_texture(Some(pixels), w, h, PIXEL_RGBA8_STRAIGHT, mipmaps, filtering)
        .unwrap();
    let tb = b
        .upload_texture(Some(pixels), w, h, PIXEL_RGBA8_STRAIGHT, mipmaps, filtering)
        .unwrap();
    (ta, tb)
}

pub(crate) fn upload_parity_textures<A: GpuBackend, B: GpuBackend>(
    a: &mut GpuEngine<A>,
    b: &mut GpuEngine<B>,
) -> ((u32, u32, u32), (u32, u32, u32)) {
    let (red, blue, mask) = parity_textures();
    let (a_red, b_red) = upload_tex_pair(a, b, &red, 16, 16, true, FILTER_TRILINEAR);
    let (a_blue, b_blue) = upload_tex_pair(a, b, &blue, 16, 16, true, FILTER_TRILINEAR);
    let (a_mask, b_mask) = upload_tex_pair(a, b, &mask, 16, 16, false, FILTER_NEAREST);
    let patch = solid_rgba(4, 4, [220, 40, 60, 255]);
    assert!(a.update_texture(a_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
    assert!(b.update_texture(b_red, 0, 0, 4, 4, &patch, PIXEL_RGBA8_STRAIGHT));
    ((a_red, a_blue, a_mask), (b_red, b_blue, b_mask))
}

pub(crate) fn sync_quad_pair<A: GpuBackend, B: GpuBackend>(
    a: &mut GpuEngine<A>,
    b: &mut GpuEngine<B>,
    mesh_id: u32,
    pos: Option<&[f32]>,
    uvs: Option<&[f32]>,
    idx: Option<&[u32]>,
) {
    assert!(a.sync_mesh(mesh_id, pos, uvs, idx));
    assert!(b.sync_mesh(mesh_id, pos, uvs, idx));
}

pub(crate) fn push_leaf(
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

pub(crate) fn push_begin_group(
    words: &mut Vec<u32>,
    color_mode: u32,
    alpha_mode: u32,
    opacity: f32,
    masks: &[(u32, u32)],
) {
    words.push(CMD_BEGIN_GROUP);
    words.push(color_mode);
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

#[allow(clippy::too_many_arguments)]
pub(crate) fn group_scene_cmds(
    backdrop: (u32, u32),
    top: (u32, u32),
    blend_mode: u32,
    alpha_mode: u32,
    opacity: f32,
    group_masks: &[(u32, u32)],
    top_flags: u32,
    top_masks: &[(u32, u32)],
) -> Vec<u32> {
    let mut cmds = Vec::new();
    push_leaf(&mut cmds, backdrop.0, backdrop.1, 0, 0, 1.0, &[]);
    push_begin_group(&mut cmds, blend_mode, alpha_mode, opacity, group_masks);
    push_leaf(&mut cmds, top.0, top.1, 0, top_flags, 1.0, top_masks);
    cmds.push(CMD_END_GROUP);
    cmds
}

pub(crate) fn assert_pixels_near(
    got: &[u8],
    want: &[u8],
    width: usize,
    points: &[(usize, usize)],
    tol: i32,
    label: &str,
) {
    for &(px, py) in points {
        let off = (py * width + px) * 4;
        for c in 0..4 {
            let diff = (got[off + c] as i32 - want[off + c] as i32).abs();
            assert!(
                diff <= tol,
                "{label} pixel ({px},{py}) ch {c} mismatch: got={} sw={}",
                got[off + c],
                want[off + c]
            );
        }
    }
}
