//! C ABI for model loading, handle lifecycle, version metadata, parameters, parameter panels,
//! meshes/drawables, parts, textures metadata, layout, and color overrides.

use super::{
    colors_from, create, lookup_id, open_unified, put, read_unified_bytes, read_unified_file,
    read_unified_model, string_at, write_all, write_colors, write_error, Handle, Model,
    ABI_MAJOR, ABI_MINOR, LOAD_VERIFY_CRC, MODEL_NONE, MODEL_P2LRT, OVERRIDE_COLORS,
    OVERRIDE_DRAW_ORDER, OVERRIDE_OPACITY, OVERRIDE_PARAMETERS, OVERRIDE_TOUCH,
    PARAMETER_BLEND_SHAPE, PARAMETER_REPEAT, PART_SKETCH, PART_VISIBLE,
};
#[cfg(feature = "cubism-host")]
use super::{panic_message, MODEL_CUBISM};
use crate::rig::{GuiLabel, TextureKind};
use std::ffi::{c_char, CStr, CString};
use std::panic::{self, AssertUnwindSafe};
use std::path::Path;
use std::ptr;
use std::sync::Arc;

/// Whether this runtime binary was compiled with the optional Cubism `.moc3` host layer (`--features cubism-host`; `false` by default).
#[no_mangle]
pub extern "C" fn p2l_cubism_host_enabled() -> bool {
    cfg!(feature = "cubism-host")
}

/// Configures the user-installed `Live2DCubismCore` shared library or SDK root directory.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_cubism_core(
    library_path: *const c_char,
    error: *mut c_char,
    error_capacity: usize,
) -> bool {
    #[cfg(feature = "cubism-host")]
    {
        let path_str = if library_path.is_null() {
            None
        } else {
            let s = CStr::from_ptr(library_path).to_string_lossy();
            (!s.trim().is_empty()).then(|| s.into_owned())
        };
        match panic::catch_unwind(AssertUnwindSafe(|| {
            crate::cubism::set_core_library(path_str.as_deref().map(Path::new))
        })) {
            Ok(Ok(_)) => true,
            Ok(Err(msg)) => {
                crate::host::log(crate::host::ERROR, &msg);
                write_error(&msg, error, error_capacity);
                false
            }
            Err(payload) => {
                let msg = format!("Failed to load Live2DCubismCore: {}", panic_message(payload.as_ref()));
                crate::host::log(crate::host::ERROR, &msg);
                write_error(&msg, error, error_capacity);
                false
            }
        }
    }
    #[cfg(not(feature = "cubism-host"))]
    {
        let _ = library_path;
        let msg = "Cubism host layer is not compiled into this p2lrt build (rebuild with --features cubism-host)";
        write_error(msg, error, error_capacity);
        false
    }
}

/// Returns `csmGetVersion()` of the active `Live2DCubismCore` library, or `0` when unavailable.
#[no_mangle]
pub extern "C" fn p2l_cubism_core_version() -> u32 {
    #[cfg(feature = "cubism-host")]
    {
        panic::catch_unwind(crate::cubism::core_version).unwrap_or(0)
    }
    #[cfg(not(feature = "cubism-host"))]
    {
        0
    }
}

/// Loads a rig from [len] bytes (`.p2lrt`, or `.moc3` / `.zip` when `cubism-host` is active);
/// on failure returns null and writes a message into [error].
#[no_mangle]
pub unsafe extern "C" fn p2l_rig_load(bytes: *const u8, len: usize, error: *mut c_char, error_capacity: usize) -> *mut Handle {
    p2l_rig_load_ex(bytes, len, 0, error, error_capacity)
}

/// [p2l_rig_load] with [flags], `LOAD_VERIFY_CRC` or 0.
#[no_mangle]
pub unsafe extern "C" fn p2l_rig_load_ex(bytes: *const u8, len: usize, flags: u32, error: *mut c_char, error_capacity: usize) -> *mut Handle {
    if bytes.is_null() {
        write_error("No rig bytes", error, error_capacity);
        return ptr::null_mut();
    }
    let data = std::slice::from_raw_parts(bytes, len);
    open_unified(|| read_unified_bytes(data, flags & LOAD_VERIFY_CRC != 0), error, error_capacity)
}

/// Loads a rig from [file_path] (`.p2lrt`, `.model3.json`, `.moc3`, `.zip`, or model directory).
#[no_mangle]
pub unsafe extern "C" fn p2l_rig_load_file(
    file_path: *const c_char,
    flags: u32,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut Handle {
    if file_path.is_null() {
        write_error("No file path", error, error_capacity);
        return ptr::null_mut();
    }
    let path_str = CStr::from_ptr(file_path).to_string_lossy().into_owned();
    open_unified(|| read_unified_file(Path::new(&path_str), flags & LOAD_VERIFY_CRC != 0), error, error_capacity)
}

/// Loads a model to create rigs from, with [flags] as [p2l_rig_load_ex]; on failure returns null and writes a
/// message into [error].
#[no_mangle]
pub unsafe extern "C" fn p2l_model_load(bytes: *const u8, len: usize, flags: u32, error: *mut c_char, error_capacity: usize) -> *const Model {
    if bytes.is_null() {
        write_error("No rig bytes", error, error_capacity);
        return ptr::null();
    }
    let data = std::slice::from_raw_parts(bytes, len);
    match read_unified_model(|| read_unified_bytes(data, flags & LOAD_VERIFY_CRC != 0)) {
        Ok(model) => Arc::into_raw(model),
        Err(message) => {
            write_error(&message, error, error_capacity);
            ptr::null()
        }
    }
}

/// Loads a model from [file_path] (`.p2lrt`, `.model3.json`, `.moc3`, `.zip`, or model directory).
#[no_mangle]
pub unsafe extern "C" fn p2l_model_load_file(
    file_path: *const c_char,
    flags: u32,
    error: *mut c_char,
    error_capacity: usize,
) -> *const Model {
    if file_path.is_null() {
        write_error("No file path", error, error_capacity);
        return ptr::null();
    }
    let path_str = CStr::from_ptr(file_path).to_string_lossy().into_owned();
    match read_unified_model(|| read_unified_file(Path::new(&path_str), flags & LOAD_VERIFY_CRC != 0)) {
        Ok(model) => Arc::into_raw(model),
        Err(message) => {
            write_error(&message, error, error_capacity);
            ptr::null()
        }
    }
}

/// Sends what goes wrong (loads that fail, rigs that fail, pages that do not decode) to [log] with [user]; null for
/// none. Any thread may call it.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_log(log: Option<crate::host::LogFunction>, user: *mut std::ffi::c_void) {
    crate::host::set_log(log, user)
}

/// Takes all the runtime's memory from [allocate] and [free] from now on; call it first, from one thread, before
/// anything else of the runtime. False, changing nothing, once the runtime has taken memory from the system, for a
/// missing function, or in a build without the host-allocator feature.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_allocator(
    allocate: Option<unsafe extern "C" fn(usize, usize, *mut std::ffi::c_void) -> *mut std::ffi::c_void>,
    free: Option<unsafe extern "C" fn(*mut std::ffi::c_void, usize, usize, *mut std::ffi::c_void)>,
    user: *mut std::ffi::c_void,
) -> bool {
    #[cfg(feature = "host-allocator")]
    return crate::host::set_allocator(allocate, free, user);
    #[cfg(not(feature = "host-allocator"))]
    {
        let _ = (allocate, free, user);
        false
    }
}

/// Lets go of [model]; rigs created from it keep it until they are freed.
#[no_mangle]
pub unsafe extern "C" fn p2l_model_free(model: *const Model) {
    if !model.is_null() {
        let model = Arc::from_raw(model);
        let _ = panic::catch_unwind(AssertUnwindSafe(|| drop(model)));
    }
}

/// A rig on [model] at its defaults, sharing the model with every other rig created from it; null with a
/// message in [error] when its first evaluation fails.
#[no_mangle]
pub unsafe extern "C" fn p2l_rig_create(model: *const Model, error: *mut c_char, error_capacity: usize) -> *mut Handle {
    if model.is_null() {
        write_error("No model", error, error_capacity);
        return ptr::null_mut();
    }
    Arc::increment_strong_count(model);
    create(Arc::from_raw(model), error, error_capacity)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_rig_free(handle: *mut Handle) {
    if !handle.is_null() {
        let handle = Box::from_raw(handle);
        let _ = panic::catch_unwind(AssertUnwindSafe(|| drop(handle)));
    }
}

/// Why a call on the handle panicked, after which it acts as a null handle; null while it works.
#[no_mangle]
pub unsafe extern "C" fn p2l_rig_failure(handle: *const Handle) -> *const c_char {
    match handle.as_ref().and_then(|h| h.failure.get()) {
        Some(message) => message.as_ptr(),
        None => ptr::null(),
    }
}

/// `MODEL_P2LRT` (1), `MODEL_CUBISM` (2), or `MODEL_NONE` (0) for a null or failed handle.
#[no_mangle]
pub unsafe extern "C" fn p2l_model_kind(handle: *const Handle) -> i32 {
    with!(handle, MODEL_NONE, |h| {
        #[cfg(feature = "cubism-host")]
        if h.model.cubism.is_some() {
            return MODEL_CUBISM;
        }
        let _ = h;
        MODEL_P2LRT
    })
}

/// The `.moc3` format version (1..6) for a Cubism model, or 0 for a `.p2lrt` rig.
#[no_mangle]
pub unsafe extern "C" fn p2l_moc_version(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| {
        #[cfg(feature = "cubism-host")]
        if let Some(c) = &h.model.cubism {
            return c.moc_version;
        }
        let _ = h;
        0
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_canvas(handle: *const Handle, width: *mut f32, height: *mut f32) {
    with!(handle, (), |h| {
        put(width, h.model.rig.canvas.width);
        put(height, h.model.rig.canvas.height);
    })
}

/// Where the canvas origin sits in canvas pixels and how many pixels make a model unit (0 when the file names none).
#[no_mangle]
pub unsafe extern "C" fn p2l_canvas_origin(handle: *const Handle, x: *mut f32, y: *mut f32, pixels_per_unit: *mut f32) {
    with!(handle, (), |h| {
        let canvas = &h.model.rig.canvas;
        put(x, canvas.origin_x);
        put(y, canvas.origin_y);
        put(pixels_per_unit, canvas.pixels_per_unit.unwrap_or(0.0));
    })
}

// --- parameters ---

#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.parameters.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.parameter_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.parameter_names, index))
}

/// The index of the parameter with [id] as [p2l_parameter_id] gives it, or -1.
#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.parameter_id_map, &h.model.parameter_ids, id))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_range(handle: *const Handle, index: u32, min: *mut f32, max: *mut f32, default: *mut f32) -> bool {
    with!(handle, false, |h| match h.model.rig.parameters.get(index as usize) {
        Some(p) => {
            put(min, p.min);
            put(max, p.max);
            put(default, p.default);
            true
        }
        None => false,
    })
}

/// PARAMETER_REPEAT when values beyond the range wrap, PARAMETER_BLEND_SHAPE for a blend shape's parameter.
#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_flags(handle: *const Handle, index: u32) -> u32 {
    with!(handle, 0, |h| h.model.rig.parameters.get(index as usize).map_or(0, |p| {
        (if p.repeat { PARAMETER_REPEAT } else { 0 }) | (if p.blend { PARAMETER_BLEND_SHAPE } else { 0 })
    }))
}

/// The values a parameter panel snaps the parameter to, ascending, into [out] up to [capacity]; returns how many.
#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_snaps(handle: *const Handle, index: u32, out: *mut f32, capacity: u32) -> u32 {
    with!(handle, 0, |h| {
        let snaps = h.model.rig.gui.as_ref().and_then(|g| g.snaps.iter().find(|(p, _)| *p == index as usize));
        snaps.map_or(0, |(_, values)| write_all(values, out, capacity))
    })
}

/// The pose the host sets, one value per parameter: what every update and evaluation starts from. Clips,
/// expressions, behaviors and physics apply over a copy of it, so additive layers never accumulate here.
#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_values(handle: *mut Handle) -> *mut f32 {
    with_mut!(handle, ptr::null_mut(), |h| h.values.as_mut_ptr())
}

/// The values the last evaluation used, after clips, expressions, behaviors and physics; read-only.
#[no_mangle]
pub unsafe extern "C" fn p2l_parameter_current(handle: *const Handle) -> *const f32 {
    with!(handle, ptr::null(), |h| h.current.as_ptr())
}

#[no_mangle]
pub unsafe extern "C" fn p2l_set_parameter(handle: *mut Handle, index: u32, value: f32) {
    with_mut!(handle, (), |h| if let Some(v) = h.values.get_mut(index as usize) {
        *v = value
    })
}

/// Sets the host's layer on parameter [index]: after clips, expressions and behaviors, before physics, the
/// value moves toward [value] by [weight] 0..1. Weight 0 takes the layer off the parameter.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_parameter_override(handle: *mut Handle, index: u32, value: f32, weight: f32) -> bool {
    with_mut!(handle, false, |h| match h.overrides.get_mut(index as usize) {
        Some(slot) if value.is_finite() => {
            *slot = (value, if weight.is_finite() { weight.clamp(0.0, 1.0) } else { 0.0 });
            true
        }
        _ => false,
    })
}

/// Takes the host's layer off every parameter.
#[no_mangle]
pub unsafe extern "C" fn p2l_clear_parameter_overrides(handle: *mut Handle) {
    with_mut!(handle, (), |h| h.overrides.iter_mut().for_each(|o| *o = (0.0, 0.0)))
}

/// Clears the selected host override layers (`P2L_OVERRIDE_*`) from the next evaluation.
#[no_mangle]
pub unsafe extern "C" fn p2l_clear_overrides(handle: *mut Handle, mask: u32) {
    with_mut!(handle, (), |h| {
        if mask & OVERRIDE_PARAMETERS != 0 {
            h.overrides.iter_mut().for_each(|o| *o = (0.0, 0.0));
        }
        if mask & OVERRIDE_OPACITY != 0 {
            h.opacity = 1.0;
            h.poses.clear_host_opacities();
            h.mesh_opacities.fill(1.0);
            h.mesh_opacity_override_count = 0;
        }
        if mask & OVERRIDE_COLORS != 0 {
            h.mesh_colors.fill(None);
            h.part_colors.fill(None);
            h.color_override_count = 0;
        }
        if mask & OVERRIDE_DRAW_ORDER != 0 {
            h.mesh_draw_orders.fill(f32::NAN);
            h.mesh_draw_order_override_count = 0;
        }
        if mask & OVERRIDE_TOUCH != 0 {
            h.touch_policies.clone_from(&h.model.default_touch_policies);
        }
    })
}

/// Resets every parameter in the host's base pose back to its default value.
#[no_mangle]
pub unsafe extern "C" fn p2l_reset_parameters(handle: *mut Handle) {
    with_mut!(handle, (), |h| {
        for (slot, p) in h.values.iter_mut().zip(h.model.rig.parameters.iter()) {
            *slot = p.default;
        }
    })
}

/// Indices of the parameters with [role] (such as EyeBlink or LipSync) into [out]; returns how many there are.
#[no_mangle]
pub unsafe extern "C" fn p2l_role_parameters(handle: *const Handle, role: *const c_char, out: *mut u32, capacity: u32) -> u32 {
    if role.is_null() {
        return 0;
    }
    let role = CStr::from_ptr(role).to_string_lossy();
    with!(handle, 0, |h| {
        let found: Vec<u32> = h.model.rig.roles.iter().filter(|r| r.role == role).flat_map(|r| r.parameters.iter().map(|p| *p as u32)).collect();
        write_all(&found, out, capacity)
    })
}

// --- parameter panel ---

/// Pairs of parameters a panel shows as one two-dimensional control, horizontal then vertical, two indices
/// each, into [out] up to [capacity] pairs; returns how many pairs there are.
#[no_mangle]
pub unsafe extern "C" fn p2l_gui_joysticks(handle: *const Handle, out: *mut u32, capacity: u32) -> u32 {
    with!(handle, 0, |h| {
        let pairs: Vec<u32> = h.model.rig.gui.as_ref().map_or(Vec::new(), |g| g.joysticks.iter().flat_map(|(x, y)| [*x as u32, *y as u32]).collect());
        if !out.is_null() {
            let n = (pairs.len() / 2).min(capacity as usize) * 2;
            ptr::copy_nonoverlapping(pairs.as_ptr(), out, n);
        }
        (pairs.len() / 2) as u32
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gui_node_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.gui_ids.len() as u32)
}

/// Panel node [index] in pre-order: the parameter a leaf shows (-1 for a group), how many nodes follow as its
/// children, and whether the group starts open; false when there is no such node.
#[no_mangle]
pub unsafe extern "C" fn p2l_gui_node(handle: *const Handle, index: u32, parameter: *mut i32, children: *mut u32, open: *mut bool) -> bool {
    with!(handle, false, |h| match h.model.rig.gui.as_ref().and_then(|g| g.nodes.get(index as usize)) {
        Some(node) => {
            put(parameter, node.parameter.map_or(-1, |p| p as i32));
            put(children, node.children as u32);
            put(open, node.open);
            true
        }
        None => false,
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gui_node_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.gui_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gui_node_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.gui_names, index))
}

/// Node [index]'s label: 0 none, 1 a preset named in [preset], 2 a custom color in [argb]; -1 for no such node.
#[no_mangle]
pub unsafe extern "C" fn p2l_gui_node_label(handle: *const Handle, index: u32, preset: *mut *const c_char, argb: *mut u32) -> i32 {
    with!(handle, -1, |h| match h.model.rig.gui.as_ref().and_then(|g| g.nodes.get(index as usize)) {
        Some(node) => {
            put(preset, h.model.gui_presets[index as usize].as_ptr());
            put(argb, if let GuiLabel::Custom(c) = node.label { c } else { 0 });
            match node.label {
                GuiLabel::None => 0,
                GuiLabel::Preset(_) => 1,
                GuiLabel::Custom(_) => 2,
            }
        }
        None => -1,
    })
}

// --- opacity & color overrides ---

/// The rig's opacity, 0..1, multiplying every mesh on top of what clips set (1 until set).
#[no_mangle]
pub unsafe extern "C" fn p2l_set_opacity(handle: *mut Handle, opacity: f32) {
    with_mut!(handle, (), |h| if opacity.is_finite() {
        h.opacity = opacity.clamp(0.0, 1.0)
    })
}

/// The rig's opacity at the last update: the host's times the one clips set.
#[no_mangle]
pub unsafe extern "C" fn p2l_opacity(handle: *const Handle) -> f32 {
    with!(handle, 0.0, |h| h.opacity * h.clip_opacity)
}

/// The opacity the host gave mesh [index] (1 unless set); NaN when there is no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_host_opacity(handle: *const Handle, index: u32) -> f32 {
    with!(handle, 0.0, |h| h.mesh_opacities.get(index as usize).copied().unwrap_or(f32::NAN))
}

/// Gives mesh [index] a host opacity multiplier, 0..1 (non-finite resets to 1), applied from the next evaluation
/// without deactivating the mesh as a clip mask; false when there is no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_mesh_opacity(handle: *mut Handle, index: u32, opacity: f32) -> bool {
    with_mut!(handle, false, |h| {
        let Some(slot) = h.mesh_opacities.get_mut(index as usize) else { return false };
        let was_overridden = *slot != 1.0;
        let next = if opacity.is_finite() { opacity.clamp(0.0, 1.0) } else { 1.0 };
        let is_overridden = next != 1.0;
        *slot = next;
        if !was_overridden && is_overridden {
            h.mesh_opacity_override_count += 1;
        } else if was_overridden && !is_overridden {
            h.mesh_opacity_override_count = h.mesh_opacity_override_count.saturating_sub(1);
        }
        true
    })
}

/// Puts [multiply] and [screen] (three floats each) in place of the mesh's evaluated colors from the next
/// evaluation; both null gives the mesh its own back. False for no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_mesh_colors(handle: *mut Handle, index: u32, multiply: *const f32, screen: *const f32) -> bool {
    with_mut!(handle, false, |h| {
        let Some(slot) = h.mesh_colors.get_mut(index as usize) else { return false };
        let was_some = slot.is_some();
        let next = colors_from(multiply, screen);
        let is_some = next.is_some();
        *slot = next;
        if !was_some && is_some {
            h.color_override_count += 1;
        } else if was_some && !is_some {
            h.color_override_count = h.color_override_count.saturating_sub(1);
        }
        true
    })
}

/// [p2l_set_mesh_colors] for every mesh under the part that has no colors of its own set.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_part_colors(handle: *mut Handle, index: u32, multiply: *const f32, screen: *const f32) -> bool {
    with_mut!(handle, false, |h| {
        let Some(slot) = h.part_colors.get_mut(index as usize) else { return false };
        let was_some = slot.is_some();
        let next = colors_from(multiply, screen);
        let is_some = next.is_some();
        *slot = next;
        if !was_some && is_some {
            h.color_override_count += 1;
        } else if was_some && !is_some {
            h.color_override_count = h.color_override_count.saturating_sub(1);
        }
        true
    })
}

/// Reads back the host color override currently set on mesh [index] into non-null [multiply] / [screen].
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_host_colors(handle: *const Handle, index: u32, multiply: *mut f32, screen: *mut f32) -> bool {
    with!(handle, false, |h| write_colors(h.mesh_colors.get(index as usize).copied().flatten(), multiply, screen))
}

/// Reads back the host color override currently set on part [index] into non-null [multiply] / [screen].
#[no_mangle]
pub unsafe extern "C" fn p2l_part_host_colors(handle: *const Handle, index: u32, multiply: *mut f32, screen: *mut f32) -> bool {
    with!(handle, false, |h| write_colors(h.part_colors.get(index as usize).copied().flatten(), multiply, screen))
}

// --- meshes ---

#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.meshes.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.mesh_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.mesh_names, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.mesh_id_map, &h.model.mesh_ids, id))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_vertex_count(handle: *const Handle, index: u32) -> u32 {
    with!(handle, 0, |h| {
        let i = index as usize;
        if i >= h.model.rig.meshes.len() {
            return 0;
        }
        let host = h.model.rig.host_mesh_index(i);
        h.model.rig.meshes.get(host).map_or(0, |m| m.vertex_count() as u32)
    })
}

/// Texture coordinates, two per vertex.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_uvs(handle: *const Handle, index: u32) -> *const f32 {
    with!(handle, ptr::null(), |h| h.model.rig.meshes.get(index as usize).and_then(|m| m.geometry.as_ref()).map_or(ptr::null(), |g| g.uvs.as_ptr()))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_indices(handle: *const Handle, index: u32, count: *mut u32) -> *const u32 {
    with!(handle, ptr::null(), |h| match h.model.rig.meshes.get(index as usize).and_then(|m| m.geometry.as_ref()) {
        Some(g) => {
            put(count, g.indices.len() as u32);
            g.indices.as_ptr()
        }
        None => {
            put(count, 0);
            ptr::null()
        }
    })
}

/// The mesh's texture page, or -1.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_texture(handle: *const Handle, index: u32) -> i32 {
    with!(handle, -1, |h| h.model.rig.meshes.get(index as usize).map_or(-1, |m| m.page))
}

/// Color blend mode (P2L_BLEND_*: 0 normal, 1 add, 2 multiply as Cubism draws them, then the extended modes
/// in the IR's order) and whether the mesh culls back faces; -1 for no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_blend(handle: *const Handle, index: u32, culling: *mut bool) -> i32 {
    with!(handle, 0, |h| h.model.rig.meshes.get(index as usize).map_or(-1, |m| {
        put(culling, m.culling);
        m.blend as i32
    }))
}

/// Alpha blend mode (P2L_ALPHA_*: 0 over, 1 atop, 2 out, 3 conjoint over, 4 disjoint over); -1 for no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_alpha_blend(handle: *const Handle, index: u32) -> i32 {
    with!(handle, 0, |h| h.model.rig.meshes.get(index as usize).map_or(-1, |m| m.alpha_blend as i32))
}

/// The part holding the mesh, or -1.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_part(handle: *const Handle, index: u32) -> i32 {
    with!(handle, -1, |h| h.model.mesh_part.get(index as usize).copied().unwrap_or(-1))
}

/// Meshes masking this one into [out]; returns how many there are. [inverted] reports an inverted mask.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_masks(handle: *const Handle, index: u32, out: *mut u32, capacity: u32, inverted: *mut bool) -> u32 {
    with!(handle, 0, |h| h.model.rig.meshes.get(index as usize).map_or(0, |m| {
        put(inverted, m.invert_mask);
        let masks: Vec<u32> = m.masked_by.iter().map(|m| *m as u32).collect();
        write_all(&masks, out, capacity)
    }))
}

/// Deformed vertices in canvas pixels (y down), two per vertex, from the last evaluation.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_vertices(handle: *const Handle, index: u32) -> *const f32 {
    with!(handle, ptr::null(), |h| {
        let i = index as usize;
        if i >= h.model.rig.meshes.len() {
            return ptr::null();
        }
        let host = h.model.rig.host_mesh_index(i);
        h.evaluator.pose.vertices.get(host).map_or(ptr::null(), |v| v.as_ptr())
    })
}

/// The mesh's opacity at the last evaluation; NaN for no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_opacity(handle: *const Handle, index: u32) -> f32 {
    with!(handle, 0.0, |h| h.evaluator.pose.opacity.get(index as usize).copied().unwrap_or(f32::NAN))
}

/// The mesh's draw order at the last evaluation; NaN for no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_draw_order(handle: *const Handle, index: u32) -> f32 {
    with!(handle, 0.0, |h| h.evaluator.pose.draw_order.get(index as usize).copied().unwrap_or(f32::NAN))
}

/// The host draw order override on mesh [index] (NaN when unset or out of range; 0 on a null handle).
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_host_draw_order(handle: *const Handle, index: u32) -> f32 {
    with!(handle, 0.0, |h| h.mesh_draw_orders.get(index as usize).copied().unwrap_or(f32::NAN))
}

/// Sets a per-mesh host draw order override (non-finite clears); false when there is no such mesh.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_mesh_draw_order(handle: *mut Handle, index: u32, draw_order: f32) -> bool {
    with_mut!(handle, false, |h| {
        let Some(slot) = h.mesh_draw_orders.get_mut(index as usize) else { return false };
        let was_overridden = slot.is_finite();
        let next = if draw_order.is_finite() { draw_order } else { f32::NAN };
        let is_overridden = next.is_finite();
        *slot = next;
        if !was_overridden && is_overridden {
            h.mesh_draw_order_override_count += 1;
        } else if was_overridden && !is_overridden {
            h.mesh_draw_order_override_count = h.mesh_draw_order_override_count.saturating_sub(1);
        }
        true
    })
}

/// Multiply and screen colors, three floats each.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_colors(handle: *const Handle, index: u32, multiply: *mut f32, screen: *mut f32) {
    with!(handle, (), |h| {
        let pose = &h.evaluator.pose;
        if let (Some(m), Some(s)) = (pose.multiply.get(index as usize), pose.screen.get(index as usize)) {
            if !multiply.is_null() {
                ptr::copy_nonoverlapping(m.as_ptr(), multiply, 3);
            }
            if !screen.is_null() {
                ptr::copy_nonoverlapping(s.as_ptr(), screen, 3);
            }
        }
    })
}

/// Mesh [index]'s MESH_* bits: whether it draws at the last evaluation, what changed from the one before, and whether
/// it is out of effect and masks nothing.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_changes(handle: *const Handle, index: u32) -> u32 {
    with!(handle, 0, |h| h.changes.get(index as usize).copied().unwrap_or(0))
}

/// Mesh [index]'s user data, empty when it has none.
#[no_mangle]
pub unsafe extern "C" fn p2l_mesh_user_data(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.user_data, index))
}

// --- parts ---

#[no_mangle]
pub unsafe extern "C" fn p2l_part_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.parts.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_part_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.part_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_part_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.part_names, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_part_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.part_id_map, &h.model.part_ids, id))
}

/// The part holding this one, or -1.
#[no_mangle]
pub unsafe extern "C" fn p2l_part_parent(handle: *const Handle, index: u32) -> i32 {
    with!(handle, -1, |h| h.model.part_parent.get(index as usize).copied().unwrap_or(-1))
}

/// PART_VISIBLE and PART_SKETCH.
#[no_mangle]
pub unsafe extern "C" fn p2l_part_flags(handle: *const Handle, index: u32) -> u32 {
    with!(handle, 0, |h| h.model.rig.parts.get(index as usize).map_or(0, |p| {
        (if p.visible { PART_VISIBLE } else { 0 }) | (if p.sketch { PART_SKETCH } else { 0 })
    }))
}

/// How the part groups its meshes: 0 passes them through, 1 sorts them as one slot, 2 isolates them into a
/// layer composited with [blend], [alpha_blend] and an inverted mask when [invert_mask]; -1 for no such part.
#[no_mangle]
pub unsafe extern "C" fn p2l_part_group(handle: *const Handle, index: u32, blend: *mut i32, alpha_blend: *mut i32, invert_mask: *mut bool) -> i32 {
    with!(handle, -1, |h| match (h.model.rig.parts.get(index as usize), h.model.groups.get(index as usize)) {
        (Some(part), Some(group)) => {
            put(blend, group.blend);
            put(alpha_blend, group.alpha_blend);
            put(invert_mask, group.invert_mask);
            part.group_mode as i32
        }
        _ => -1,
    })
}

/// The meshes masking the part's isolated group, the masking parts' meshes included, into [out]; returns how many.
#[no_mangle]
pub unsafe extern "C" fn p2l_part_masks(handle: *const Handle, index: u32, out: *mut u32, capacity: u32) -> u32 {
    with!(handle, 0, |h| h.model.groups.get(index as usize).map_or(0, |g| write_all(&g.masks, out, capacity)))
}

/// The opacity, multiply and screen colors (three floats each) the part's isolated group composites with at the
/// last evaluation; false when there is no such part.
#[no_mangle]
pub unsafe extern "C" fn p2l_part_composite(handle: *const Handle, index: u32, opacity: *mut f32, multiply: *mut f32, screen: *mut f32) -> bool {
    with!(handle, false, |h| {
        let pose = &h.evaluator.pose;
        let i = index as usize;
        let (Some(o), Some(m), Some(s)) = (pose.part_opacity.get(i), pose.part_multiply.get(i), pose.part_screen.get(i)) else { return false };
        put(opacity, *o);
        if !multiply.is_null() {
            ptr::copy_nonoverlapping(m.as_ptr(), multiply, 3);
        }
        if !screen.is_null() {
            ptr::copy_nonoverlapping(s.as_ptr(), screen, 3);
        }
        true
    })
}

/// The part's draw order at the last evaluation; NaN for no such part.
#[no_mangle]
pub unsafe extern "C" fn p2l_part_draw_order(handle: *const Handle, index: u32) -> f32 {
    with!(handle, 0.0, |h| h.evaluator.pose.part_draw_order.get(index as usize).copied().unwrap_or(f32::NAN))
}

/// The opacity the host gave the part (1 unless set); NaN for no such part.
#[no_mangle]
pub unsafe extern "C" fn p2l_part_opacity(handle: *const Handle, index: u32) -> f32 {
    with!(handle, 0.0, |h| if (index as usize) < h.model.rig.parts.len() { h.poses.host_opacity(index as usize) } else { f32::NAN })
}

/// Gives the part an opacity, 0..1, that multiplies every mesh under it from the next evaluation, on top of
/// part poses; false when there is no such part.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_part_opacity(handle: *mut Handle, index: u32, opacity: f32) -> bool {
    with_mut!(handle, false, |h| h.poses.set_host_opacity(index as usize, opacity))
}

// --- textures metadata ---

#[no_mangle]
pub unsafe extern "C" fn p2l_texture_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.textures.len() as u32)
}

/// The page's PNG bytes; [len] receives their length, [width] and [height] the page size. Null, with [len] 0, for
/// a page that is not an embedded PNG (see p2l_texture_info).
#[no_mangle]
pub unsafe extern "C" fn p2l_texture_png(handle: *const Handle, index: u32, len: *mut usize, width: *mut u32, height: *mut u32) -> *const u8 {
    with!(handle, ptr::null(), |h| match h.model.rig.textures.get(index as usize) {
        Some(t) => {
            put(width, t.width);
            put(height, t.height);
            if t.kind != TextureKind::Png {
                put(len, 0);
                return ptr::null();
            }
            put(len, t.data.len());
            t.data.as_ptr()
        }
        None => {
            put(len, 0);
            ptr::null()
        }
    })
}

/// The page's kind (0 PNG, 1 KTX2, 2 a file next to the rig, -1 no such page) and size. [data] and [len]
/// receive embedded bytes (null for a file); the return value is the file name, empty for an embedded page.
#[no_mangle]
pub unsafe extern "C" fn p2l_texture_info(
    handle: *const Handle, index: u32, kind: *mut i32, width: *mut u32, height: *mut u32, data: *mut *const u8, len: *mut usize,
) -> *const c_char {
    with!(handle, ptr::null(), |h| {
        let t = h.model.rig.textures.get(index as usize);
        put(kind, t.map_or(-1, |t| t.kind as i32));
        let Some(t) = t else { return ptr::null() };
        put(width, t.width);
        put(height, t.height);
        put(data, if t.kind == TextureKind::External { ptr::null() } else { t.data.as_ptr() });
        put(len, t.data.len());
        h.model.texture_uris[index as usize].as_ptr()
    })
}

/// [len] zeroed bytes for the host to fill, as WebAssembly hosts need to pass a rig in; free with p2l_dealloc
/// and the same length.
#[no_mangle]
pub extern "C" fn p2l_alloc(len: usize) -> *mut u8 {
    Box::into_raw(vec![0u8; len].into_boxed_slice()) as *mut u8
}

#[no_mangle]
pub unsafe extern "C" fn p2l_dealloc(pointer: *mut u8, len: usize) {
    if !pointer.is_null() {
        drop(Box::from_raw(ptr::slice_from_raw_parts_mut(pointer, len)));
    }
}

/// The `.p2lrt` versions and chunks this runtime reads: `"1,2 STRS/1 CANV/1 ..."`, the major versions, then
/// each chunk tag with the newest version understood.
#[no_mangle]
pub extern "C" fn p2l_format_support() -> *const c_char {
    static SUPPORT: std::sync::OnceLock<CString> = std::sync::OnceLock::new();
    SUPPORT
        .get_or_init(|| {
            let chunks: Vec<String> = crate::rig::CHUNKS.iter().map(|(tag, v)| format!("{}/{}", tag, v)).collect();
            CString::new(format!("1,{} {}", crate::rig::VERSION, chunks.join(" "))).unwrap()
        })
        .as_ptr()
}

// --- layout and file information ---

/// How many `.model3.json` `Layout` entries the model defines.
#[no_mangle]
pub unsafe extern "C" fn p2l_layout_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.layout.len() as u32)
}

/// Layout entry [index]: returns the key (e.g. `"Width"`, `"CenterY"`) and writes its value into [value].
#[no_mangle]
pub unsafe extern "C" fn p2l_layout(handle: *const Handle, index: u32, value: *mut f32) -> *const c_char {
    with!(handle, ptr::null(), |h| match h.model.layout.get(index as usize) {
        Some((k, v)) => {
            put(value, *v);
            k.as_ptr()
        }
        None => ptr::null(),
    })
}

/// How many key-value pairs the file's generator information holds.
#[no_mangle]
pub unsafe extern "C" fn p2l_meta_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.meta_keys.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_meta_key(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.meta_keys, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_meta_value(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.meta_values, index))
}

/// The library's build version, `major.minor.patch`; [p2l_abi_version] tells which functions it has.
#[no_mangle]
pub extern "C" fn p2l_version() -> *const c_char {
    concat!(env!("CARGO_PKG_VERSION"), "\0").as_ptr() as *const c_char
}

/// The ABI the library implements, `major << 16 | minor`.
#[no_mangle]
pub extern "C" fn p2l_abi_version() -> u32 {
    ABI_MAJOR << 16 | ABI_MINOR
}
