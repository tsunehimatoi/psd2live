//! C ABI bindings for the native multi-platform GPU device, textures, meshes, render targets,
//! rig rendering, and canvas scene drawing (ABI 1.7 to 1.9).

use super::render_api::canvas_to_image;
use super::{panic_message, put, write_error, GlGetProcAddress, Handle, VulkanInit};
use std::ffi::{c_char, c_void};
use std::panic::{self, AssertUnwindSafe};
use std::ptr;

macro_rules! gpu_create {
    ($error:expr, $error_capacity:expr, $body:expr) => {
        match panic::catch_unwind(AssertUnwindSafe(|| $body)) {
            Ok(Ok(dev)) => Box::into_raw(Box::new(dev)),
            Ok(Err(msg)) => {
                write_error(&msg, $error, $error_capacity);
                ptr::null_mut()
            }
            Err(payload) => {
                write_error(&panic_message(payload.as_ref()), $error, $error_capacity);
                ptr::null_mut()
            }
        }
    };
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_create_metal(
    mtl_device: u64,
    mtl_command_queue: u64,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut crate::gpu::GpuDevice {
    gpu_create!(error, error_capacity, crate::gpu::GpuDevice::new_metal(mtl_device, mtl_command_queue))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_create_d3d12(
    d3d12_device: u64,
    d3d12_command_queue: u64,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut crate::gpu::GpuDevice {
    gpu_create!(error, error_capacity, crate::gpu::GpuDevice::new_d3d12(d3d12_device, d3d12_command_queue))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_create_opengl(
    loader: Option<GlGetProcAddress>,
    user: *mut c_void,
    is_gles: bool,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut crate::gpu::GpuDevice {
    gpu_create!(error, error_capacity, crate::gpu::GpuDevice::new_opengl(loader, user, is_gles))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_create_opengl_current(
    is_gles: bool,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut crate::gpu::GpuDevice {
    gpu_create!(error, error_capacity, crate::gpu::GpuDevice::new_opengl_current(is_gles))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_create_d3d11(
    d3d11_device: u64,
    d3d11_context: u64,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut crate::gpu::GpuDevice {
    gpu_create!(error, error_capacity, crate::gpu::GpuDevice::new_d3d11(d3d11_device, d3d11_context))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_create_vulkan(
    init: *const VulkanInit,
    error: *mut c_char,
    error_capacity: usize,
) -> *mut crate::gpu::GpuDevice {
    gpu_create!(error, error_capacity, {
        let init_ref = if init.is_null() {
            None
        } else {
            let expected = std::mem::size_of::<VulkanInit>();
            let struct_size = ptr::addr_of!((*init).struct_size).read_unaligned() as usize;
            if struct_size != 0 && struct_size < expected {
                return Err(format!(
                    "VulkanInit.struct_size ({struct_size}) is smaller than required size ({expected})"
                ));
            }
            if (init as usize) % std::mem::align_of::<VulkanInit>() != 0 {
                return Err(format!(
                    "VulkanInit pointer is misaligned (required {}-byte alignment)",
                    std::mem::align_of::<VulkanInit>()
                ));
            }
            Some(&*init)
        };
        crate::gpu::GpuDevice::new_vulkan(init_ref)
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_create_software() -> *mut crate::gpu::GpuDevice {
    match panic::catch_unwind(AssertUnwindSafe(crate::gpu::GpuDevice::new_software)) {
        Ok(Ok(dev)) => Box::into_raw(Box::new(dev)),
        Ok(Err(msg)) => {
            crate::host::log(crate::host::ERROR, &msg);
            ptr::null_mut()
        }
        Err(_) => ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_destroy(gpu: *mut crate::gpu::GpuDevice) {
    if !gpu.is_null() {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| {
            drop(Box::from_raw(gpu));
        }));
    }
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_backend(gpu: *const crate::gpu::GpuDevice) -> i32 {
    if gpu.is_null() {
        return crate::gpu::BACKEND_NONE;
    }
    catch_or!(crate::gpu::BACKEND_NONE, (*gpu).backend_kind())
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_adapter_name(gpu: *const crate::gpu::GpuDevice) -> *const c_char {
    if gpu.is_null() {
        return ptr::null();
    }
    catch_or!(ptr::null(), (*gpu).adapter_name_cstr().as_ptr())
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_upload_texture(
    gpu: *mut crate::gpu::GpuDevice,
    pixels: *const u8,
    width: u32,
    height: u32,
    format: i32,
    mipmaps: bool,
    filtering: i32,
) -> u32 {
    if gpu.is_null() || width == 0 || height == 0 {
        return 0;
    }
    catch_or!(None, {
        let byte_len = (width as usize).checked_mul(height as usize)?.checked_mul(4)?;
        let slice = if pixels.is_null() {
            None
        } else {
            Some(std::slice::from_raw_parts(pixels, byte_len))
        };
        (*gpu).upload_texture(slice, width, height, format, mipmaps, filtering)
    })
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_update_texture(
    gpu: *mut crate::gpu::GpuDevice,
    texture_id: u32,
    x: u32,
    y: u32,
    width: u32,
    height: u32,
    pixels: *const u8,
    format: i32,
) -> bool {
    if gpu.is_null() || pixels.is_null() || texture_id == 0 || width == 0 || height == 0 {
        return false;
    }
    catch_or!(false, {
        let Some(byte_len) = (width as usize).checked_mul(height as usize).and_then(|n| n.checked_mul(4)) else {
            return false;
        };
        let slice = std::slice::from_raw_parts(pixels, byte_len);
        (*gpu).update_texture(texture_id, x, y, width, height, slice, format)
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_set_texture_filtering(
    gpu: *mut crate::gpu::GpuDevice,
    texture_id: u32,
    filtering: i32,
) -> bool {
    if gpu.is_null() || texture_id == 0 {
        return false;
    }
    catch_or!(false, (*gpu).set_texture_filtering(texture_id, filtering))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_free_texture(gpu: *mut crate::gpu::GpuDevice, texture_id: u32) {
    if !gpu.is_null() && texture_id != 0 {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| {
            (*gpu).free_texture(texture_id);
        }));
    }
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_sync_mesh(
    gpu: *mut crate::gpu::GpuDevice,
    mesh_id: u32,
    positions: *const f32,
    position_floats: u32,
    uvs: *const f32,
    uv_floats: u32,
    indices: *const u32,
    index_count: u32,
) -> bool {
    if gpu.is_null() || mesh_id == 0 {
        return false;
    }
    catch_or!(false, {
        let pos_slice = if positions.is_null() {
            None
        } else {
            Some(std::slice::from_raw_parts(positions, position_floats as usize))
        };
        let uv_slice = if uvs.is_null() {
            None
        } else {
            Some(std::slice::from_raw_parts(uvs, uv_floats as usize))
        };
        let idx_slice = if indices.is_null() {
            None
        } else {
            Some(std::slice::from_raw_parts(indices, index_count as usize))
        };
        (*gpu).sync_mesh(mesh_id, pos_slice, uv_slice, idx_slice)
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_free_mesh(gpu: *mut crate::gpu::GpuDevice, mesh_id: u32) {
    if !gpu.is_null() && mesh_id != 0 {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| {
            (*gpu).free_mesh(mesh_id);
        }));
    }
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_target_create(
    gpu: *mut crate::gpu::GpuDevice,
) -> *mut crate::gpu::GpuRenderTarget {
    if gpu.is_null() {
        return ptr::null_mut();
    }
    catch_or!(ptr::null_mut(), {
        (*gpu)
            .create_target()
            .map_or(ptr::null_mut(), |t| Box::into_raw(Box::new(t)))
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_target_ensure(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
    width: u32,
    height: u32,
    samples: u32,
    scale: u32,
    out_native_texture: *mut u64,
    out_capacity_width: *mut u32,
    out_capacity_height: *mut u32,
    out_native_format: *mut i32,
) -> bool {
    if gpu.is_null() || target.is_null() {
        return false;
    }
    catch_or!(false, {
        let Some(info) = (*gpu).ensure_target(&mut *target, width, height, samples, scale) else {
            return false;
        };
        put(out_native_texture, info.native_texture);
        put(out_capacity_width, info.capacity_width);
        put(out_capacity_height, info.capacity_height);
        put(out_native_format, info.native_format);
        true
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_target_gl_framebuffer(
    target: *const crate::gpu::GpuRenderTarget,
) -> u32 {
    if target.is_null() {
        return 0;
    }
    catch_or!(0, crate::gpu::GpuDevice::target_gl_framebuffer(&*target))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_target_notify_state(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
    native_state: u32,
) {
    if gpu.is_null() || target.is_null() {
        return;
    }
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        (*gpu).notify_target_state(&mut *target, native_state);
    }));
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_target_read_pixels(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
    width: u32,
    height: u32,
    out_rgba_premul: *mut u8,
) -> bool {
    if gpu.is_null() || target.is_null() || out_rgba_premul.is_null() || width == 0 || height == 0 {
        return false;
    }
    catch_or!(false, {
        let Some(byte_len) = (width as usize).checked_mul(height as usize).and_then(|n| n.checked_mul(4)) else {
            return false;
        };
        let out = std::slice::from_raw_parts_mut(out_rgba_premul, byte_len);
        (*gpu).read_target_pixels(&mut *target, width, height, out)
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_target_destroy(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
) {
    if !target.is_null() {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| {
            let boxed = *Box::from_raw(target);
            if !gpu.is_null() {
                (*gpu).destroy_target(boxed);
            }
        }));
    }
}

/// Draws [rig] with [map] taking canvas pixels to image pixels.
#[allow(clippy::too_many_arguments)]
unsafe fn gpu_draw_rig(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
    rig: *const Handle,
    page_textures: *const u32,
    page_count: u32,
    width: u32,
    height: u32,
    map: crate::render::Affine,
) -> bool {
    if gpu.is_null() || target.is_null() || rig.is_null() || width == 0 || height == 0 {
        return false;
    }
    if (*rig).failure.get().is_some() {
        return false;
    }
    catch_or!(false, {
        let pages = if page_textures.is_null() || page_count == 0 {
            &[][..]
        } else {
            std::slice::from_raw_parts(page_textures, page_count as usize)
        };
        (*gpu).draw_rig(&mut *target, &*rig, pages, width, height, map)
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_draw_rig(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
    rig: *const Handle,
    page_textures: *const u32,
    page_count: u32,
    width: u32,
    height: u32,
    scale: f32,
    offset_x: f32,
    offset_y: f32,
) -> bool {
    let map = crate::render::Affine::scale_and_offset(scale, offset_x, offset_y);
    gpu_draw_rig(gpu, target, rig, page_textures, page_count, width, height, map)
}

/// p2l_gpu_draw_rig with the matrix p2l_render takes, so at any angle and size and mirrored too: [transform] maps
/// canvas pixels to image pixels as [a, b, c, d, tx, ty]; null fits the canvas into the image from its top left
/// corner. False, drawing nothing, for a matrix with a NaN or an infinity in it.
#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_draw_rig_transform(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
    rig: *const Handle,
    page_textures: *const u32,
    page_count: u32,
    width: u32,
    height: u32,
    transform: *const f32,
) -> bool {
    let Some(handle) = rig.as_ref() else { return false };
    let map = canvas_to_image(&handle.model.rig, width, height, transform);
    // Only a matrix of the host's is refused. A rig without a canvas to fit draws nothing, as in p2l_render.
    if !transform.is_null() && !map.is_finite() {
        return false;
    }
    gpu_draw_rig(gpu, target, rig, page_textures, page_count, width, height, map)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_gpu_draw_canvas_scene(
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
    width: u32,
    height: u32,
    pixel_transform: *const f32,
    commands: *const u32,
    command_words: usize,
) -> bool {
    if gpu.is_null() || target.is_null() || width == 0 || height == 0 {
        return false;
    }
    catch_or!(false, {
        let tr = if pixel_transform.is_null() {
            [1.0, 0.0, 1.0, 0.0]
        } else {
            [
                *pixel_transform,
                *pixel_transform.add(1),
                *pixel_transform.add(2),
                *pixel_transform.add(3),
            ]
        };
        let words = if commands.is_null() || command_words == 0 {
            &[][..]
        } else {
            std::slice::from_raw_parts(commands, command_words)
        };
        (*gpu).draw_canvas_scene(&mut *target, width, height, tr, words)
    })
}

#[cfg(test)]
mod vulkan_init_tests {
    use super::*;
    use std::ffi::CStr;

    #[test]
    fn vulkan_create_rejects_undersized_struct_size_without_ub() {
        // 4-byte allocation: only `struct_size` exists; dereferencing full `VulkanInit` would be UB.
        let small_4: u32 = 4;
        let mut err = [0 as c_char; 256];
        let dev = unsafe {
            p2l_gpu_create_vulkan(
                (&small_4 as *const u32).cast::<VulkanInit>(),
                err.as_mut_ptr(),
                err.len(),
            )
        };
        assert!(dev.is_null());
        let msg = unsafe { CStr::from_ptr(err.as_ptr()) }.to_string_lossy();
        assert!(
            msg.contains("struct_size") && msg.contains('4'),
            "unexpected error for 4-byte struct_size: {msg}"
        );

        // 16-byte allocation: larger than u32, still smaller than VulkanInit.
        #[repr(C)]
        struct SmallInit16 {
            struct_size: u32,
            _rest: [u32; 3],
        }
        let small_16 = SmallInit16 {
            struct_size: std::mem::size_of::<SmallInit16>() as u32,
            _rest: [0; 3],
        };
        err.fill(0);
        let dev = unsafe {
            p2l_gpu_create_vulkan(
                (&small_16 as *const SmallInit16).cast::<VulkanInit>(),
                err.as_mut_ptr(),
                err.len(),
            )
        };
        assert!(dev.is_null());
        let msg = unsafe { CStr::from_ptr(err.as_ptr()) }.to_string_lossy();
        assert!(
            msg.contains("struct_size") && msg.contains("16"),
            "unexpected error for 16-byte struct_size: {msg}"
        );

        // Boundary case: size_of::<VulkanInit>() - 1, plus null error buffer tolerance.
        let almost = (std::mem::size_of::<VulkanInit>() - 1) as u32;
        let dev = unsafe {
            p2l_gpu_create_vulkan(
                (&almost as *const u32).cast::<VulkanInit>(),
                ptr::null_mut(),
                0,
            )
        };
        assert!(dev.is_null());
    }

    #[test]
    fn vulkan_create_rejects_misaligned_init_pointer() {
        #[repr(align(16))]
        struct AlignedBuf([u8; std::mem::size_of::<VulkanInit>() + 16]);
        let buf = AlignedBuf([0u8; std::mem::size_of::<VulkanInit>() + 16]);
        let misaligned = unsafe { buf.0.as_ptr().add(1) }.cast::<VulkanInit>();
        let mut err = [0 as c_char; 256];
        let dev = unsafe { p2l_gpu_create_vulkan(misaligned, err.as_mut_ptr(), err.len()) };
        assert!(dev.is_null());
        let msg = unsafe { CStr::from_ptr(err.as_ptr()) }.to_string_lossy();
        assert!(
            msg.contains("misaligned"),
            "unexpected error for misaligned init pointer: {msg}"
        );
    }
}
