//! C ABI for evaluated render lists, software rendering, host-supplied render textures,
//! and portable GLSL shader sources.

use super::{write_all, Handle, RENDER_KEEP, RENDER_STRAIGHT};
use crate::hit::{AlphaMask, DEFAULT_ALPHA_THRESHOLD};
use crate::rig::{Rig, TextureKind};
use std::ffi::c_char;
use std::ptr;

/// Meshes back to front from the last evaluation; returns the count.
#[no_mangle]
pub unsafe extern "C" fn p2l_render_order(handle: *const Handle, out: *mut u32, capacity: u32) -> u32 {
    with!(handle, 0, |h| write_all(&h.render_order, out, capacity))
}

/// [p2l_render_order] with the isolated parts' groups kept: a mesh index, `-2 - part` opening the group of an
/// isolated part and -1 closing it; returns the count.
#[no_mangle]
pub unsafe extern "C" fn p2l_render_commands(handle: *const Handle, out: *mut i32, capacity: u32) -> u32 {
    with!(handle, 0, |h| write_all(&h.render_commands, out, capacity))
}

// --- software rendering ---

/// The matrix a render function got as [transform], `[a, b, c, d, tx, ty]`; null fits [rig]'s canvas into
/// [width] x [height] pixels from the top left corner.
pub(super) unsafe fn canvas_to_image(rig: &Rig, width: u32, height: u32, transform: *const f32) -> crate::render::Affine {
    if transform.is_null() {
        let scale = (width as f32 / rig.canvas.width).min(height as f32 / rig.canvas.height);
        return crate::render::Affine::scale_and_offset(scale, 0.0, 0.0);
    }
    let t = std::slice::from_raw_parts(transform, 6);
    crate::render::Affine { a: t[0], b: t[1], c: t[2], d: t[3], tx: t[4], ty: t[5] }
}

/// Draws the last evaluation into [rgba], [width] x [height] RGBA8 pixels, rows top first, by the drawing rules
/// the header states. [transform] maps canvas pixels to image pixels as [a, b, c, d, tx, ty] (x' = a x + b y + tx,
/// y' = c x + d y + ty); null fits the canvas into the image from its top left corner. [flags]: RENDER_STRAIGHT for
/// straight alpha (premultiplied otherwise), RENDER_KEEP to draw over what [rgba] holds instead of transparency.
/// Embedded PNG pages decode themselves; other pages draw only once p2l_render_texture gives them pixels.
#[no_mangle]
pub unsafe extern "C" fn p2l_render(handle: *mut Handle, rgba: *mut u8, width: u32, height: u32, transform: *const f32, flags: u32) -> bool {
    if rgba.is_null() || width == 0 || height == 0 || (width as u64) * (height as u64) > (1 << 28) {
        return false;
    }
    let (w, h) = (width as usize, height as usize);
    with_mut!(handle, false, |h_| {
        let model = &h_.model;
        let rig = &model.rig;
        let transform = canvas_to_image(rig, width, height, transform);
        let textures: Vec<Option<&crate::png::Image>> = (0..rig.textures.len())
            .map(|p| {
                h_.textures[p].as_ref().or_else(|| {
                    let page = &rig.textures[p];
                    if page.kind != TextureKind::Png {
                        return None;
                    }
                    model.decoded[p]
                        .get_or_init(|| {
                            let image = crate::png::decode(&page.data);
                            if image.is_none() {
                                crate::host::log(crate::host::WARNING, &format!("Texture page {} is not a PNG the renderer reads", p));
                            }
                            image
                        })
                        .as_ref()
                })
            })
            .collect();
        let groups: Vec<crate::render::GroupStyle> = model.groups.iter()
            .map(|g| crate::render::GroupStyle { blend: g.blend as u8, alpha_blend: g.alpha_blend as u8, invert_mask: g.invert_mask, masks: &g.masks })
            .collect();
        let scene = crate::render::Scene { rig, pose: &h_.evaluator.pose, commands: &h_.render_commands, textures: &textures, groups: &groups };
        let image = std::slice::from_raw_parts_mut(rgba, w * h * 4);
        let straight = flags & RENDER_STRAIGHT != 0;
        let mut pixels = vec![0.0f32; w * h * 4];
        let keep = flags & RENDER_KEEP != 0;
        if keep {
            crate::render::from_rgba8(image, straight, &mut pixels);
        }
        crate::render::render(&scene, transform, w, h, &mut pixels, keep);
        crate::render::to_rgba8(&pixels, straight, image);
        true
    })
}

/// Gives page [page] [width] x [height] straight RGBA8 pixels for p2l_render, in place of the file's (a KTX2 page
/// or a file next to the rig, which the runtime does not decode); null takes them back. False for no such page.
#[no_mangle]
pub unsafe extern "C" fn p2l_render_texture(handle: *mut Handle, page: u32, rgba: *const u8, width: u32, height: u32) -> bool {
    with_mut!(handle, false, |h| {
        let Some(slot) = h.textures.get_mut(page as usize) else { return false };
        if rgba.is_null() {
            *slot = None;
            if let Some(m) = h.host_alpha_masks.get_mut(page as usize) {
                *m = None;
            }
            return true;
        }
        if width == 0 || height == 0 || (width as u64) * (height as u64) > (1 << 28) {
            return false;
        }
        let n = width as usize * height as usize * 4;
        let img = crate::png::Image { width, height, rgba: std::slice::from_raw_parts(rgba, n).to_vec() };
        if let Some(m) = h.host_alpha_masks.get_mut(page as usize) {
            *m = AlphaMask::from_image(&img, DEFAULT_ALPHA_THRESHOLD);
        }
        *slot = Some(img);
        true
    })
}

/// Returns a portable static GLSL shader source for OpenGL 3.3 Core (`P2L_GL_CORE_330`) or OpenGL ES 3.0 /
/// ANGLE (`P2L_GL_ES_300`), or NULL for an unknown profile/kind.
#[no_mangle]
pub extern "C" fn p2l_gl_shader_source(profile: i32, kind: i32) -> *const c_char {
    crate::gl_shader::shader_source(profile, kind).map_or(ptr::null(), |s| s.as_ptr() as *const c_char)
}
