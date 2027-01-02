//! C ABI for hit areas, depth-ordered raycast/hit-testing, mesh touch policies, bounding rects,
//! simulation colliders, and embedded dynamic surfaces.

use super::{lookup_id, put, string_at, write_all, Handle};
use crate::hit::{TOUCH_INTERACTIVE, TOUCH_OCCLUDER, TOUCH_PASSTHROUGH};
use std::ffi::c_char;
use std::ptr;

// --- hit areas, hit-testing, touch policy & bounds ---

#[no_mangle]
pub unsafe extern "C" fn p2l_hit_area_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.hit_areas.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_hit_area_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.hit_area_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_hit_area_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.hit_area_names, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_hit_area_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.hit_area_id_map, &h.model.hit_area_ids, id))
}

/// The topmost interactive hit area (by live render depth order) covering canvas point ([x], [y]) at the
/// last evaluation, or -1. Meshes without a touch binding pass through to interactive meshes beneath them.
#[no_mangle]
pub unsafe extern "C" fn p2l_hit_test(handle: *const Handle, x: f32, y: f32) -> i32 {
    with!(handle, -1, |h| {
        crate::hit::hit_test_ex(
            &h.model.rig,
            &h.evaluator.pose,
            &h.render_order,
            &h.model.mesh_hit_area,
            &h.touch_policies,
            x,
            y,
            0,
            |_| None,
        )
        .map_or(-1, |r| r.hit_area)
    })
}

/// Depth-ordered extended hit test at canvas point ([x], [y]) with [flags] (`P2L_HIT_ALPHA_MASK`,
/// `P2L_HIT_OCCLUDERS`). Writes non-null output fields and returns true if any interactive or
/// occluding mesh intercepted the point.
#[no_mangle]
pub unsafe extern "C" fn p2l_hit_test_ex(
    handle: *const Handle,
    x: f32,
    y: f32,
    flags: u32,
    hit_area: *mut i32,
    mesh: *mut i32,
    u: *mut f32,
    v: *mut f32,
    occluded: *mut bool,
) -> bool {
    with!(handle, false, |h| {
        let res = crate::hit::hit_test_ex(
            &h.model.rig,
            &h.evaluator.pose,
            &h.render_order,
            &h.model.mesh_hit_area,
            &h.touch_policies,
            x,
            y,
            flags,
            |page| {
                h.host_alpha_masks
                    .get(page)
                    .and_then(|m| m.as_ref())
                    .or_else(|| h.model.alpha_mask_for_page(page))
            },
        );
        match res {
            Some(r) => {
                put(hit_area, r.hit_area);
                put(mesh, r.mesh);
                put(u, r.u);
                put(v, r.v);
                put(occluded, r.occluded);
                true
            }
            None => {
                put(hit_area, -1);
                put(mesh, -1);
                put(u, 0.0);
                put(v, 0.0);
                put(occluded, false);
                false
            }
        }
    })
}

/// Sets mesh [index]'s touch policy (`P2L_TOUCH_PASSTHROUGH`, `P2L_TOUCH_INTERACTIVE`, `P2L_TOUCH_OCCLUDER`).
/// Returns false for an out-of-range mesh or invalid policy.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_mesh_touch_policy(handle: *mut Handle, index: u32, policy: i32) -> bool {
    with_mut!(handle, false, |h| {
        let p = match policy {
            0 => TOUCH_PASSTHROUGH,
            1 => TOUCH_INTERACTIVE,
            2 => TOUCH_OCCLUDER,
            _ => return false,
        };
        let Some(slot) = h.touch_policies.get_mut(index as usize) else { return false };
        *slot = p;
        true
    })
}

/// Returns mesh [index]'s touch policy (`P2L_TOUCH_*`), or -1 if out of range.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_touch_policy(handle: *const Handle, index: u32) -> i32 {
    with!(handle, -1, |h| h.touch_policies.get(index as usize).map_or(-1, |&p| p as i32))
}

/// Computes a compact cluster of canvas-space bounding rectangles (`[min_x, min_y, max_x, max_y]`, 4 floats
/// each) covering all visible opaque meshes without GPU readback. Writes up to [capacity] rectangles into
/// [out] and returns the total number of rectangles in the cluster (at most [max_rects], or 16 when 0).
#[no_mangle]
pub unsafe extern "C" fn p2l_occupied_rects(
    handle: *mut Handle,
    out: *mut f32,
    capacity: u32,
    max_rects: u32,
) -> u32 {
    with_mut!(handle, 0, |h| {
        let limit = if max_rects == 0 { 16 } else { max_rects as usize };
        let model = &h.model;
        let host_masks = &h.host_alpha_masks;
        crate::hit::compute_occupied_rects(
            &model.rig,
            &h.evaluator.pose,
            &h.render_order,
            limit,
            &mut h.rect_scratch,
            |page| {
                host_masks
                    .get(page)
                    .and_then(|m| m.as_ref())
                    .or_else(|| model.alpha_mask_for_page(page))
            },
        );
        let total = h.rect_scratch.len() as u32;
        if !out.is_null() {
            let count = (capacity as usize).min(h.rect_scratch.len());
            for (i, r) in h.rect_scratch.iter().take(count).enumerate() {
                for (k, &v) in r.iter().enumerate() {
                    *out.add(i * 4 + k) = v;
                }
            }
        }
        total
    })
}

/// Writes mesh [index]'s deformed canvas-space bounding box into [min_x], [min_y], [max_x], [max_y].
/// Returns false when the mesh is out of range or has no vertices.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_bounds(
    handle: *const Handle,
    index: u32,
    min_x: *mut f32,
    min_y: *mut f32,
    max_x: *mut f32,
    max_y: *mut f32,
) -> bool {
    with!(handle, false, |h| {
        let Some([x0, y0, x1, y1]) = crate::hit::mesh_bounds_for(&h.model.rig, &h.evaluator.pose, index as usize) else {
            return false;
        };
        put(min_x, x0);
        put(min_y, y0);
        put(max_x, x1);
        put(max_y, y1);
        true
    })
}

/// The meshes hit area [index] covers, written into [out] up to [capacity]; returns how many there are.
#[no_mangle]
pub unsafe extern "C" fn p2l_hit_area_meshes(handle: *const Handle, index: u32, out: *mut u32, capacity: u32) -> u32 {
    with!(handle, 0, |h| {
        let Some((_, _, meshes)) = h.model.rig.hit_areas.get(index as usize) else { return 0 };
        let meshes: Vec<u32> = meshes.iter().map(|m| *m as u32).collect();
        write_all(&meshes, out, capacity)
    })
}

// --- simulation colliders ---

/// The colliders as the last update placed them, six floats each (ax, ay, bx, by, radius a, radius b, canvas
/// pixels), written into [out] up to [capacity] colliders; returns how many there are.
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_colliders(handle: *const Handle, out: *mut f32, capacity: u32) -> u32 {
    with!(handle, 0, |h| {
        let mut n = 0u32;
        for c in h.advanced.placed_colliders() {
            if !out.is_null() && n < capacity {
                for (k, v) in c.iter().enumerate() {
                    *out.add(n as usize * 6 + k) = *v;
                }
            }
            n += 1;
        }
        n
    })
}

/// Registers an ArtMesh as a zero-tunneling 2D CCD collider for live XPBD cloth simulations (`P2L_COLLISION`).
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_add_mesh_collider(
    handle: *mut Handle,
    mesh: u32,
    friction: f32,
    margin: f32,
) -> bool {
    with_mut!(handle, false, |h| h.advanced.add_mesh_collider(&h.model.rig, mesh as usize, friction, margin))
}

/// Clears all runtime-added ArtMesh colliders.
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_clear_mesh_colliders(handle: *mut Handle) {
    with_mut!(handle, (), |h| h.advanced.clear_mesh_colliders())
}

// --- embedded dynamic surfaces ---

#[no_mangle]
pub unsafe extern "C" fn p2l_surface_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.extensions.surfaces.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_surface_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.surface_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_surface_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.surface_id_map, &h.model.surface_ids, id))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_surface_mesh(handle: *const Handle, index: u32) -> i32 {
    with!(handle, -1, |h| h.model.rig.extensions.surfaces.get(index as usize).map_or(-1, |s| s.mesh as i32))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_surface(handle: *const Handle, mesh: u32) -> i32 {
    with!(handle, -1, |h| h.model.mesh_surface.get(mesh as usize).copied().unwrap_or(-1))
}

/// Zero-copy binds an external GPU texture handle (e.g. OpenGL `GLuint` for live video/screen capture/offscreen UI)
/// to dynamic surface [index]. Pass `native_handle == 0` to unbind.
#[no_mangle]
pub unsafe extern "C" fn p2l_surface_bind_texture(
    handle: *mut Handle,
    index: u32,
    native_handle: u64,
    width: u32,
    height: u32,
    flip_y: bool,
) -> bool {
    with_mut!(handle, false, |h| {
        let Some(slot) = h.surface_bindings.get_mut(index as usize) else { return false };
        *slot = crate::surface::SurfaceBinding { native_handle, width, height, flip_y };
        true
    })
}

/// Reads back the external GPU texture binding for dynamic surface [index]. Returns false if unbound or out of range.
#[no_mangle]
pub unsafe extern "C" fn p2l_surface_texture(
    handle: *const Handle,
    index: u32,
    native_handle: *mut u64,
    width: *mut u32,
    height: *mut u32,
    flip_y: *mut bool,
) -> bool {
    with!(handle, false, |h| {
        let Some(b) = h.surface_bindings.get(index as usize) else { return false };
        if b.native_handle == 0 {
            return false;
        }
        put(native_handle, b.native_handle);
        put(width, b.width);
        put(height, b.height);
        put(flip_y, b.flip_y);
        true
    })
}

/// Writes the 3x3 row-major homography (`[9]` floats) mapping surface UV `(0..1)` to canvas pixels (or its
/// inverse when [inverse] is true, ready for the perspective fragment shader `u_homography_inv`).
#[no_mangle]
pub unsafe extern "C" fn p2l_surface_homography(
    handle: *const Handle,
    index: u32,
    inverse: bool,
    out_mat3: *mut f32,
) -> bool {
    with!(handle, false, |h| {
        let Some(surf) = h.model.rig.extensions.surfaces.get(index as usize) else { return false };
        let Some(corners) = crate::surface::surface_canvas_corners(&h.model.rig, &h.evaluator.pose, surf) else {
            return false;
        };
        let Some(mat) = crate::surface::unit_square_to_quad_homography(corners) else { return false };
        let final_mat = if inverse {
            let Some(inv) = crate::surface::invert_mat3(mat) else { return false };
            inv
        } else {
            mat
        };
        if !out_mat3.is_null() {
            for (i, &v) in final_mat.iter().enumerate() {
                *out_mat3.add(i) = v;
            }
        }
        true
    })
}

/// Maps canvas point ([x], [y]) to surface local UV `(0..1)` via inverse homography, short-circuiting to false
/// when a higher-depth opaque mesh (e.g. a finger or hair strand) occludes the surface at `(x, y)`.
#[no_mangle]
pub unsafe extern "C" fn p2l_surface_screen_to_uv(
    handle: *const Handle,
    index: u32,
    x: f32,
    y: f32,
    hit_flags: u32,
    u: *mut f32,
    v: *mut f32,
) -> bool {
    with!(handle, false, |h| {
        let Some(surf) = h.model.rig.extensions.surfaces.get(index as usize) else { return false };
        // Occlusion short-circuit: verify no opaque interactive/occluding mesh sits above `surf.mesh`.
        if hit_flags != 0 {
            if let Some(hit) = crate::hit::hit_test_ex(
                &h.model.rig,
                &h.evaluator.pose,
                &h.render_order,
                &h.model.mesh_hit_area,
                &h.touch_policies,
                x,
                y,
                hit_flags,
                |page| {
                    h.host_alpha_masks
                        .get(page)
                        .and_then(|m| m.as_ref())
                        .or_else(|| h.model.alpha_mask_for_page(page))
                },
            ) {
                if hit.mesh >= 0 && (hit.mesh as usize) != surf.mesh {
                    // Check if `hit.mesh` is drawn above `surf.mesh` in `render_order`.
                    let hit_pos = h.render_order.iter().position(|&m| m as usize == hit.mesh as usize);
                    let surf_pos = h.render_order.iter().position(|&m| m as usize == surf.mesh);
                    if let (Some(hp), Some(sp)) = (hit_pos, surf_pos) {
                        if hp > sp {
                            return false;
                        }
                    }
                }
            }
        }
        let Some(corners) = crate::surface::surface_canvas_corners(&h.model.rig, &h.evaluator.pose, surf) else {
            return false;
        };
        let Some(mat) = crate::surface::unit_square_to_quad_homography(corners) else { return false };
        let Some(inv) = crate::surface::invert_mat3(mat) else { return false };
        let Some((su, sv)) = crate::surface::project_mat3(inv, x, y) else { return false };
        if !(0.0..=1.0).contains(&su) || !(0.0..=1.0).contains(&sv) {
            return false;
        }
        put(u, su);
        put(v, sv);
        true
    })
}

/// Forward-projects surface local UV ([u], [v]) to canvas pixels ([x], [y]) via planar homography
/// (used by hosts to anchor native IME candidate popups precisely under a virtual screen's text caret).
#[no_mangle]
pub unsafe extern "C" fn p2l_surface_uv_to_screen(
    handle: *const Handle,
    index: u32,
    u: f32,
    v: f32,
    x: *mut f32,
    y: *mut f32,
) -> bool {
    with!(handle, false, |h| {
        let Some(surf) = h.model.rig.extensions.surfaces.get(index as usize) else { return false };
        let Some(corners) = crate::surface::surface_canvas_corners(&h.model.rig, &h.evaluator.pose, surf) else {
            return false;
        };
        let Some(mat) = crate::surface::unit_square_to_quad_homography(corners) else { return false };
        let Some((sx, sy)) = crate::surface::project_mat3(mat, u, v) else { return false };
        put(x, sx);
        put(y, sy);
        true
    })
}
